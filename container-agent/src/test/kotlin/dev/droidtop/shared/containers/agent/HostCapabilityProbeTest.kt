package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.CapabilityStatus
import dev.droidtop.shared.containers.engine.EvidenceBasis
import dev.droidtop.shared.containers.engine.HostCapability
import dev.droidtop.shared.containers.engine.HostCapabilityReply
import dev.droidtop.shared.containers.engine.HostCapabilityReport
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeHost(
    val files: MutableMap<String, String?> = mutableMapOf(),
    val denied: Set<String> = emptySet(),
    val environment: Map<String, String> = mapOf("XDG_RUNTIME_DIR" to "/run/user/1000"),
    val modules: Map<String, Boolean>? = null,
) : HostView {
    override fun exists(path: String) = path in files
    override fun readText(path: String) = files[path]
    override fun accessible(path: String, write: Boolean) = path in files && path !in denied
    override fun list(dir: String) = files.keys.filter { it.startsWith("$dir/") && '/' !in it.removePrefix("$dir/") }.sorted()
    override fun env(name: String) = environment[name]
    override fun pythonModules() = modules
}

private fun descriptor(vararg features: String, uefi: Boolean = true, arch: String = "x86_64") = """
    {"description":"x","interface-types":[${if (uefi) "\"uefi\"" else "\"bios\""}],
     "mapping":{"device":"flash"},
     "targets":[{"architecture":"$arch","machines":["pc-q35-*"]}],
     "features":[${features.joinToString(",") { "\"$it\"" }}]}
""".trimIndent()

class HostCapabilityProbeTest {
    private fun report(host: HostView) = probeHostCapabilities(host)
    private fun HostCapabilityReport.of(c: HostCapability) = evidence.single { it.capability == c }

    @Test
    fun stackToolsAndDistributionAreObservedWithoutAssumingImports() {
        val host = FakeHost(mutableMapOf(
            "/etc/os-release" to "NAME=Fedora\nID=\"fedora\"\n",
            "/run/ostree-booted" to "",
            "/usr/bin/python3" to "",
            "/usr/bin/qemu-img" to "",
            "/usr/bin/pasta" to "",
        ), modules = mapOf("libvirt" to true, "spice" to false, "vnc" to true))
        val report = report(host)
        assertEquals("fedora", report.distribution?.id)
        assertEquals(true, report.distribution?.imageBased)
        assertEquals(CapabilityStatus.AVAILABLE, report.tools.single { it.id == "QEMU_IMG" }.status)
        assertEquals(CapabilityStatus.AVAILABLE, report.tools.single { it.id == "LIBVIRT_PYTHON" }.status)
        assertEquals(CapabilityStatus.UNAVAILABLE, report.tools.single { it.id == "SPICE_VIEWER" }.status)
        assertEquals(CapabilityStatus.AVAILABLE, report.tools.single { it.id == "VNC_VIEWER" }.status)
        assertEquals(CapabilityStatus.AVAILABLE, report.tools.single { it.id == "ROOTLESS_NETWORK" }.status)
        val wayland = FakeHost(mutableMapOf("/run/user/1000/wayland-0" to ""),
            environment = mapOf("XDG_RUNTIME_DIR" to "/run/user/1000", "WAYLAND_DISPLAY" to "wayland-0"))
        assertEquals(CapabilityStatus.AVAILABLE, report(wayland).tools.single { it.id == "WAYLAND_SOCKET" }.status)
        val unknown = report(FakeHost(mutableMapOf("/usr/bin/python3" to "", "/etc/os-release" to "ID=bad;command")))
        assertNull(unknown.distribution)
        assertEquals(CapabilityStatus.UNKNOWN, unknown.tools.single { it.id == "LIBVIRT_PYTHON" }.status)
    }

    @Test
    fun everyCapabilityIsReportedExactlyOnce() {
        val report = report(FakeHost())
        assertEquals(HostCapability.entries.toSet(), report.evidence.map { it.capability }.toSet())
        assertEquals(HostCapability.entries.size, report.evidence.size)
    }

    @Test
    fun emptyHostReportsNothingUsable() {
        val report = report(FakeHost())
        assertTrue(HostCapability.entries.none(report::usable))
        assertEquals(CapabilityStatus.UNAVAILABLE, report.status(HostCapability.KVM_DEVICE))
    }

    @Test
    fun kvmNeedsReadWriteAccess() {
        val ok = FakeHost(mutableMapOf("/dev/kvm" to ""))
        assertTrue(report(ok).usable(HostCapability.KVM_DEVICE))
        val denied = FakeHost(mutableMapOf("/dev/kvm" to ""), denied = setOf("/dev/kvm"))
        val evidence = report(denied).of(HostCapability.KVM_DEVICE)
        assertEquals(CapabilityStatus.UNAVAILABLE, evidence.status)
        assertTrue(evidence.detail.contains("kvm group"))
    }

    @Test
    fun missingKvmExplainsWhetherTheCpuCanVirtualize() {
        val withFlag = FakeHost(mutableMapOf("/proc/cpuinfo" to "flags\t\t: fpu vmx sse"))
        assertTrue(report(withFlag).of(HostCapability.KVM_DEVICE).detail.contains("firmware"))
        val without = FakeHost(mutableMapOf("/proc/cpuinfo" to "flags\t\t: fpu sse"))
        assertTrue(report(without).of(HostCapability.KVM_DEVICE).detail.contains("no vmx or svm"))
        assertNull(cpuVirtualizationFlag(null))
        assertEquals(true, cpuVirtualizationFlag("processor : 0\nflags : svm"))
    }

    @Test
    fun nestedParameterAcceptsBothKernelSpellings() {
        assertEquals(true, parseNestedParameter("Y\n"))
        assertEquals(true, parseNestedParameter("1"))
        assertEquals(false, parseNestedParameter("N"))
        assertEquals(false, parseNestedParameter("0\n"))
        assertNull(parseNestedParameter("maybe"))
        assertNull(parseNestedParameter(null))
        val amd = FakeHost(mutableMapOf("/sys/module/kvm_amd/parameters/nested" to "1\n"))
        assertTrue(report(amd).usable(HostCapability.NESTED_VIRTUALIZATION))
        val off = FakeHost(mutableMapOf("/sys/module/kvm_intel/parameters/nested" to "N\n"))
        assertEquals(CapabilityStatus.UNAVAILABLE, report(off).status(HostCapability.NESTED_VIRTUALIZATION))
        assertEquals(CapabilityStatus.UNKNOWN, report(FakeHost()).status(HostCapability.NESTED_VIRTUALIZATION))
    }

    @Test
    fun sessionSocketIsAvailableButAMissingOneIsNotFinalWhenLibvirtIsInstalled() {
        val socket = FakeHost(mutableMapOf("/run/user/1000/libvirt/virtqemud-sock" to ""))
        assertTrue(report(socket).usable(HostCapability.LIBVIRT_SESSION))
        val installed = FakeHost(mutableMapOf("/usr/bin/virsh" to ""))
        val evidence = report(installed).of(HostCapability.LIBVIRT_SESSION)
        assertEquals(CapabilityStatus.UNKNOWN, evidence.status)
        assertEquals(EvidenceBasis.INFERRED, evidence.basis)
        assertEquals(CapabilityStatus.UNAVAILABLE, report(FakeHost()).status(HostCapability.LIBVIRT_SESSION))
    }

    @Test
    fun relativeRuntimeDirectoryIsNeverTrusted() {
        val host = FakeHost(mutableMapOf("tmp/libvirt/libvirt-sock" to ""), environment = mapOf("XDG_RUNTIME_DIR" to "tmp"))
        assertEquals(CapabilityStatus.UNKNOWN, report(host).status(HostCapability.LIBVIRT_SESSION))
    }

    @Test
    fun systemConnectionIsSeparateFromTheSession() {
        val reachable = FakeHost(mutableMapOf("/run/libvirt/libvirt-sock" to ""))
        val r = report(reachable)
        assertTrue(r.usable(HostCapability.LIBVIRT_SYSTEM))
        assertFalse(r.usable(HostCapability.LIBVIRT_SESSION))
        // The file check only proves the socket can be opened; libvirt's own authorization is decided by really opening
        // qemu:///system, and the detail says so. It names the system URI and never the session one.
        val detail = r.of(HostCapability.LIBVIRT_SYSTEM).detail
        assertEquals(CapabilityStatus.AVAILABLE, r.status(HostCapability.LIBVIRT_SYSTEM))
        assertTrue(detail, detail.startsWith("/run/libvirt/libvirt-sock is reachable by file permission"))
        assertTrue(detail, detail.contains("qemu:///system") && detail.contains("not by this check"))
        assertFalse(detail, detail.contains("qemu:///session"))
        // A session socket does not make the system connection usable, and the reverse.
        val sessionOnly = FakeHost(mutableMapOf("/run/user/1000/libvirt/libvirt-sock" to ""))
        assertTrue(report(sessionOnly).usable(HostCapability.LIBVIRT_SESSION))
        assertEquals(CapabilityStatus.UNAVAILABLE, report(sessionOnly).status(HostCapability.LIBVIRT_SYSTEM))
        assertTrue(report(sessionOnly).of(HostCapability.LIBVIRT_SYSTEM).detail.startsWith("No qemu:///system socket"))
        val denied = FakeHost(mutableMapOf("/run/libvirt/libvirt-sock" to ""), denied = setOf("/run/libvirt/libvirt-sock"))
        assertEquals(CapabilityStatus.UNAVAILABLE, report(denied).status(HostCapability.LIBVIRT_SYSTEM))
        assertTrue(report(denied).of(HostCapability.LIBVIRT_SYSTEM).detail.contains("cannot open it"))
    }

    @Test
    fun swtpmNeedsItsSetupTool() {
        assertTrue(report(FakeHost(mutableMapOf("/usr/bin/swtpm" to "", "/usr/bin/swtpm_setup" to ""))).usable(HostCapability.SWTPM))
        assertFalse(report(FakeHost(mutableMapOf("/usr/bin/swtpm" to ""))).usable(HostCapability.SWTPM))
    }

    @Test
    fun firmwareDescriptorsSeparateUefiFromSecureBoot() {
        assertEquals(true to true, parseFirmwareDescriptor(descriptor("secure-boot", "enrolled-keys")))
        assertEquals(true to false, parseFirmwareDescriptor(descriptor("secure-boot")))
        assertEquals(false to false, parseFirmwareDescriptor(descriptor("secure-boot", "enrolled-keys", uefi = false)))
        assertEquals(false to false, parseFirmwareDescriptor(descriptor(arch = "aarch64")))
        assertNull(parseFirmwareDescriptor("not json"))
        assertNull(parseFirmwareDescriptor("[1,2]"))
    }

    @Test
    fun firmwareProbeReportsSecureBootOnlyWhenKeysAreEnrolled() {
        val plain = FakeHost(mutableMapOf("/usr/share/qemu/firmware/50-edk2-ovmf-x64.json" to descriptor()))
        val r = report(plain)
        assertTrue(r.usable(HostCapability.OVMF_UEFI))
        assertFalse(r.usable(HostCapability.OVMF_SECURE_BOOT))
        val sb = FakeHost(mutableMapOf("/usr/share/qemu/firmware/40-edk2-ovmf-x64-sb-enrolled.json" to descriptor("secure-boot", "enrolled-keys")))
        assertTrue(report(sb).usable(HostCapability.OVMF_SECURE_BOOT))
    }

    @Test
    fun etcDescriptorOverridesTheSameNameUnderUsrShare() {
        val host = FakeHost(
            mutableMapOf(
                "/etc/qemu/firmware/40-edk2.json" to "{}",
                "/usr/share/qemu/firmware/40-edk2.json" to descriptor("secure-boot", "enrolled-keys"),
            ),
        )
        val r = report(host)
        assertFalse(r.usable(HostCapability.OVMF_UEFI))
        assertTrue(r.of(HostCapability.OVMF_UEFI).detail.contains("No x86_64 UEFI"))
    }

    @Test
    fun displayAndUsbModulesComeFromTheQemuModuleDirectory() {
        val host = FakeHost(
            mutableMapOf(
                "/usr/bin/qemu-system-x86_64" to "",
                "/usr/lib64/qemu-kvm/ui-spice-core.so" to "",
            ),
        )
        val r = report(host)
        assertTrue(r.usable(HostCapability.SPICE))
        assertEquals(CapabilityStatus.UNAVAILABLE, r.status(HostCapability.USB_REDIRECT))
        assertEquals(EvidenceBasis.INFERRED, r.of(HostCapability.VNC).basis)
        assertTrue(r.usable(HostCapability.VNC))
    }

    @Test
    fun withoutQemuModuleCapabilitiesAreUnknownNotUnavailable() {
        val r = report(FakeHost())
        assertEquals(CapabilityStatus.UNKNOWN, r.status(HostCapability.SPICE))
        assertEquals(CapabilityStatus.UNKNOWN, r.status(HostCapability.VNC))
    }

    @Test
    fun virtiofsdIsFoundInAnyKnownLocation() {
        assertTrue(report(FakeHost(mutableMapOf("/usr/libexec/virtiofsd" to ""))).usable(HostCapability.VIRTIOFS))
        assertFalse(report(FakeHost()).usable(HostCapability.VIRTIOFS))
    }

    @Test
    fun nvidiaCdiNeedsASpecAndOtherwiseExplainsHowItWouldBeMade() {
        assertTrue(report(FakeHost(mutableMapOf("/etc/cdi/nvidia.yaml" to ""))).usable(HostCapability.NVIDIA_CDI))
        assertTrue(report(FakeHost(mutableMapOf("/var/run/cdi/nvidia.yaml" to ""))).usable(HostCapability.NVIDIA_CDI))
        val tool = report(FakeHost(mutableMapOf("/usr/bin/nvidia-ctk" to ""))).of(HostCapability.NVIDIA_CDI)
        assertEquals(CapabilityStatus.UNAVAILABLE, tool.status)
        assertTrue(tool.detail.contains("nvidia-ctk") && tool.detail.contains("not made here"))
        assertTrue(report(FakeHost()).of(HostCapability.NVIDIA_CDI).detail.contains("no nvidia-ctk"))
    }

    @Test
    fun nvidiaNodesNeedTheControlNodeAndAGpuNodeBothOpenable() {
        val ok = FakeHost(mutableMapOf("/dev/nvidiactl" to "", "/dev/nvidia0" to "", "/dev/nvidia-uvm" to ""))
        assertTrue(report(ok).usable(HostCapability.NVIDIA_DEVICE_NODES))
        assertEquals(CapabilityStatus.UNAVAILABLE, report(FakeHost()).status(HostCapability.NVIDIA_DEVICE_NODES))
        val noGpu = report(FakeHost(mutableMapOf("/dev/nvidiactl" to "", "/dev/nvidia-uvm" to ""))).of(HostCapability.NVIDIA_DEVICE_NODES)
        assertTrue(noGpu.detail.contains("no /dev/nvidiaN"))
        val locked = FakeHost(mutableMapOf("/dev/nvidiactl" to "", "/dev/nvidia0" to ""), denied = setOf("/dev/nvidia0"))
        assertFalse(report(locked).usable(HostCapability.NVIDIA_DEVICE_NODES))
        val noControl = FakeHost(mutableMapOf("/dev/nvidiactl" to "", "/dev/nvidia0" to ""), denied = setOf("/dev/nvidiactl"))
        assertTrue(report(noControl).of(HostCapability.NVIDIA_DEVICE_NODES).detail.contains("cannot open"))
    }

    @Test
    fun renderNodesAreFoundByNameAndMustOpen() {
        assertTrue(report(FakeHost(mutableMapOf("/dev/dri/renderD128" to "", "/dev/dri/card0" to ""))).usable(HostCapability.DRI_RENDER_NODE))
        assertEquals(CapabilityStatus.UNAVAILABLE, report(FakeHost(mutableMapOf("/dev/dri/card0" to ""))).status(HostCapability.DRI_RENDER_NODE))
        val locked = FakeHost(mutableMapOf("/dev/dri/renderD128" to ""), denied = setOf("/dev/dri/renderD128"))
        assertTrue(report(locked).of(HostCapability.DRI_RENDER_NODE).detail.contains("render group"))
    }

    @Test
    fun replyRoundTripsThroughTheWireFormat() {
        val reply: HostCapabilityReply = HostCapabilityReply.Report(report(FakeHost(mutableMapOf("/dev/kvm" to ""))))
        val json = Json { encodeDefaults = true }
        val text = json.encodeToString(HostCapabilityReply.serializer(), reply)
        assertEquals(reply, json.decodeFromString(HostCapabilityReply.serializer(), text))
    }
}
