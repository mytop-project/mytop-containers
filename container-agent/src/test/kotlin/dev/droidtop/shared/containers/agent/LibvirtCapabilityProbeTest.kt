package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.GuestExecution
import dev.droidtop.shared.containers.engine.LibvirtCapabilityReply
import dev.droidtop.shared.containers.engine.LibvirtConnection
import java.io.IOException
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LibvirtCapabilityProbeTest {
    private val capabilities = """
        <capabilities>
          <host><cpu><arch>x86_64</arch></cpu></host>
          <guest>
            <os_type>hvm</os_type>
            <arch name='x86_64'>
              <wordsize>64</wordsize>
              <emulator>/usr/bin/qemu-system-x86_64</emulator>
              <machine maxCpus='4096'>pc-i440fx-9.0</machine>
              <machine canonical='pc-i440fx-9.0' maxCpus='4096'>pc</machine>
              <machine maxCpus='4096'>pc-q35-9.0</machine>
              <machine canonical='pc-q35-9.0' maxCpus='4096'>q35</machine>
              <domain type='qemu'/>
              <domain type='kvm'/>
            </arch>
          </guest>
          <guest>
            <os_type>hvm</os_type>
            <arch name='aarch64'>
              <wordsize>64</wordsize>
              <emulator>/usr/bin/qemu-system-aarch64</emulator>
              <machine maxCpus='512'>virt-9.0</machine>
              <machine canonical='virt-9.0' maxCpus='512'>virt</machine>
              <domain type='qemu'/>
            </arch>
          </guest>
          <guest>
            <os_type>hvm</os_type>
            <arch name='s390x'>
              <emulator>/usr/bin/qemu-system-s390x</emulator>
              <machine>s390-ccw-virtio</machine>
            </arch>
          </guest>
          <guest>
            <os_type>exe</os_type>
            <arch name='i686'><emulator>/usr/bin/qemu-i386</emulator><machine>none</machine><domain type='qemu'/></arch>
          </guest>
        </capabilities>
    """.trimIndent()

    private fun domcaps(loader: String, graphics: List<String>, tpm: Boolean, virtiofs: Boolean) = """
        <domainCapabilities>
          <path>/usr/bin/qemu-system-x86_64</path>
          <os supported='yes'>
            <enum name='firmware'><value>efi</value></enum>
            <loader supported='yes'><value>$loader</value><enum name='type'><value>rom</value><value>pflash</value></enum></loader>
          </os>
          <devices>
            <disk supported='yes'><enum name='bus'><value>virtio</value><value>sata</value></enum></disk>
            <graphics supported='yes'><enum name='type'>${graphics.joinToString("") { "<value>$it</value>" }}</enum></graphics>
            <video supported='yes'><enum name='modelType'><value>virtio</value><value>qxl</value></enum></video>
            <hostdev supported='yes'><enum name='subsysType'><value>usb</value><value>pci</value></enum></hostdev>
            <tpm supported='${if (tpm) "yes" else "no"}'><enum name='model'><value>tpm-crb</value></enum></tpm>
            <filesystem supported='yes'><enum name='driverType'><value>path</value>${if (virtiofs) "<value>virtiofs</value>" else ""}</enum></filesystem>
          </devices>
        </domainCapabilities>
    """.trimIndent()

    private val output = LibvirtProbeOutput(
        libvirtVersion = 10_007_000,
        capabilities = capabilities,
        domainCapabilities = listOf(
            DomainCapabilitiesInput("x86_64", "q35", "qemu", domcaps("/tcg/OVMF.fd", listOf("vnc"), false, false)),
            DomainCapabilitiesInput("x86_64", "q35", "kvm", domcaps("/usr/share/edk2/ovmf/OVMF_CODE.fd", listOf("vnc", "spice"), true, true)),
            DomainCapabilitiesInput("aarch64", "virt", "qemu", domcaps("/usr/share/AAVMF/AAVMF_CODE.fd", listOf("vnc"), false, false)),
        ),
    )

    private val report = parseLibvirtCapabilities(output, LibvirtConnection.SESSION)

    @Test
    fun hostArchAndVersionAreCarriedThrough() {
        assertEquals("x86_64", report.hostArch)
        assertEquals(10_007_000L, report.libvirtVersion)
        assertEquals(LibvirtConnection.SESSION, report.connection)
        assertEquals("qemu:///session", report.connection.uri)
    }

    @Test
    fun nativeAndEmulatedArchesAreSeparated() {
        assertEquals(listOf("x86_64"), report.nativeArches)
        assertEquals(listOf("aarch64"), report.emulatedArches)
        assertEquals(GuestExecution.NATIVE_KVM, report.guest("x86_64")!!.execution)
        assertEquals(GuestExecution.EMULATED_TCG, report.guest("aarch64")!!.execution)
    }

    @Test
    fun anArchWithNoAcceleratorIsUnavailableNotEmulated() {
        val s390 = report.guest("s390x")!!
        assertEquals(GuestExecution.UNAVAILABLE, s390.execution)
        assertFalse("s390x" in report.emulatedArches)
    }

    @Test
    fun userModeGuestsAreNotListedAsVmArchitectures() {
        assertNull(report.guest("i686"))
    }

    @Test
    fun machinesAndDefaultComeFromTheCapabilities() {
        val x86 = report.guest("x86_64")!!
        assertEquals("/usr/bin/qemu-system-x86_64", x86.emulator)
        assertTrue("q35" in x86.machines && "pc" in x86.machines)
        assertEquals("q35", x86.defaultMachine)
        assertEquals("virt-9.0", report.guest("aarch64")!!.defaultMachine)
        assertEquals("s390-ccw-virtio", report.guest("s390x")!!.defaultMachine)
    }

    @Test
    fun deviceFactsPreferTheKvmAnswerWhenThereIsOne() {
        val x86 = report.guest("x86_64")!!
        assertEquals(listOf("/usr/share/edk2/ovmf/OVMF_CODE.fd"), x86.firmwareLoaders)
        assertTrue(x86.firmwareAutoselect)
        assertEquals(listOf("vnc", "spice"), x86.graphics)
        assertEquals(listOf("virtio", "qxl"), x86.video)
        assertEquals(listOf("virtio", "sata"), x86.diskBuses)
        assertEquals(listOf("usb", "pci"), x86.hostdevSubsystems)
        assertEquals(listOf("tpm-crb"), x86.tpmModels)
        assertTrue("virtiofs" in x86.filesystemDrivers)
    }

    @Test
    fun emulatedGuestUsesItsOwnTcgAnswer() {
        val arm = report.guest("aarch64")!!
        assertEquals(listOf("/usr/share/AAVMF/AAVMF_CODE.fd"), arm.firmwareLoaders)
        assertEquals(listOf("vnc"), arm.graphics)
        // The unsupported TPM element reports no models, so nothing is promised.
        assertTrue(arm.tpmModels.isEmpty())
        assertFalse("virtiofs" in arm.filesystemDrivers)
    }

    @Test
    fun missingDomainCapabilitiesLeaveDeviceFactsEmptyNotGuessed() {
        val bare = parseLibvirtCapabilities(output.copy(domainCapabilities = emptyList()), LibvirtConnection.SESSION)
        val x86 = bare.guest("x86_64")!!
        assertTrue(x86.firmwareLoaders.isEmpty() && x86.graphics.isEmpty() && x86.tpmModels.isEmpty())
        assertFalse(x86.firmwareAutoselect)
        assertEquals(GuestExecution.NATIVE_KVM, x86.execution)
    }

    @Test
    fun malformedDomainCapabilitiesAreIgnoredForThatArchOnly() {
        val broken = output.copy(
            domainCapabilities = output.domainCapabilities + DomainCapabilitiesInput("s390x", "s390-ccw-virtio", "qemu", "<not xml"),
        )
        val parsed = parseLibvirtCapabilities(broken, LibvirtConnection.SESSION)
        assertTrue(parsed.guest("s390x")!!.graphics.isEmpty())
        assertEquals(listOf("vnc", "spice"), parsed.guest("x86_64")!!.graphics)
    }

    @Test
    fun doctypeDeclarationsAreRefused() {
        val hostile = output.copy(capabilities = "<!DOCTYPE c [<!ENTITY x SYSTEM \"file:///etc/passwd\">]><capabilities>&x;</capabilities>")
        val reply = probeLibvirtSession { Json.encodeToString(LibvirtProbeOutput.serializer(), hostile) }
        assertTrue(reply is LibvirtCapabilityReply.Unavailable)
    }

    @Test
    fun providerFailuresBecomeUnavailableReplies() {
        val failed = probeLibvirtSession { throw IOException("libvirt could not report capabilities.") }
        assertEquals("libvirt could not report capabilities.", (failed as LibvirtCapabilityReply.Unavailable).reason)
        val junk = probeLibvirtSession { "not json" }
        assertTrue(junk is LibvirtCapabilityReply.Unavailable)
        val truncated = probeLibvirtSession { """{"capabilities":"<capabilities>"}""" }
        assertTrue(truncated is LibvirtCapabilityReply.Unavailable)
    }

    @Test
    fun scriptOutputAndReplyRoundTrip() {
        val text = Json.encodeToString(LibvirtProbeOutput.serializer(), output)
        val reply = probeLibvirtSession { text }
        assertTrue(reply is LibvirtCapabilityReply.Report)
        val json = Json { encodeDefaults = true }
        val wire = json.encodeToString(LibvirtCapabilityReply.serializer(), reply)
        assertEquals(reply, json.decodeFromString(LibvirtCapabilityReply.serializer(), wire))
    }
}
