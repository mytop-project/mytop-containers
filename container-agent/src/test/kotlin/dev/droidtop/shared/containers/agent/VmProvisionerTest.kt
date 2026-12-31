package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.CapabilityEvidence
import dev.droidtop.shared.containers.engine.CapabilityStatus
import dev.droidtop.shared.containers.engine.EvidenceBasis
import dev.droidtop.shared.containers.engine.GuestArch
import dev.droidtop.shared.containers.engine.GuestArchCapability
import dev.droidtop.shared.containers.engine.HostCapability
import dev.droidtop.shared.containers.engine.HostCapabilityReport
import dev.droidtop.shared.containers.engine.LibvirtCapabilityReply
import dev.droidtop.shared.containers.engine.LibvirtCapabilityReport
import dev.droidtop.shared.containers.engine.LibvirtConnection
import dev.droidtop.shared.containers.engine.VmAcceleration
import dev.droidtop.shared.containers.engine.VmDefineReply
import dev.droidtop.shared.containers.engine.VmDisk
import dev.droidtop.shared.containers.engine.VmFirmware
import dev.droidtop.shared.containers.engine.VmSpec
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeFiles(val present: MutableSet<String> = mutableSetOf(), val dirs: Set<String> = setOf("/v")) : DiskFiles {
    val deleted = mutableListOf<String>()
    override fun exists(path: String) = path in present
    override fun isDirectory(path: String) = path in dirs
    override fun delete(path: String) {
        present -= path
        deleted += path
    }
}

private class FakeManager(var result: DomainResult = DomainResult.Done("11111111-2222-3333-4444-555555555555")) : DomainManager {
    val defined = mutableListOf<String>()
    val calls = mutableListOf<String>()
    override fun define(xml: String): DomainResult {
        defined += xml
        return result
    }
    override fun start(uuid: String): DomainResult = DomainResult.Done(uuid).also { calls += "start $uuid" }
    override fun shutdown(uuid: String): DomainResult = DomainResult.Done(uuid).also { calls += "shutdown $uuid" }
    override fun destroy(uuid: String): DomainResult = DomainResult.Done(uuid).also { calls += "destroy $uuid" }
}

class VmProvisionerTest {
    private val spec = VmSpec(
        name = "box", cpus = 2, memoryMiB = 2048, acceleration = VmAcceleration.KVM, firmware = VmFirmware.UEFI,
        disks = listOf(VmDisk("/v/box.qcow2", createSizeGiB = 20)),
    )

    private val host = HostCapabilityReport(
        HostCapability.entries.map { CapabilityEvidence(it, CapabilityStatus.AVAILABLE, EvidenceBasis.OBSERVED, "ok") },
    )

    private val libvirt = LibvirtCapabilityReply.Report(
        LibvirtCapabilityReport(
            LibvirtConnection.SESSION, "x86_64", null,
            listOf(GuestArchCapability("x86_64", "/usr/bin/qemu-system-x86_64", listOf("q35", "pc"), "q35", true, true, firmwareAutoselect = true)),
        ),
    )

    private fun provisioner(files: FakeFiles, manager: FakeManager, ran: MutableList<List<String>>, ok: Boolean = true) =
        VmProvisioner(files, manager, runCommand = { ran += it; ok })

    @Test
    fun definesAfterCreatingTheNewDisk() {
        val files = FakeFiles()
        val manager = FakeManager()
        val ran = mutableListOf<List<String>>()
        val reply = provisioner(files, manager, ran).define(spec, host, libvirt)
        assertEquals(VmDefineReply.Defined("11111111-2222-3333-4444-555555555555", listOf("/v/box.qcow2")), reply)
        assertEquals(listOf(listOf("/usr/bin/qemu-img", "create", "-f", "qcow2", "--", "/v/box.qcow2", "20G")), ran)
        assertEquals(1, manager.defined.size)
        assertTrue(manager.defined.single().contains("<name>box</name>"))
        assertTrue(manager.calls.isEmpty())
    }

    @Test
    fun aSystemConnectionSpecIsRefusedNeverDefinedInTheUserSession() {
        val files = FakeFiles()
        val manager = FakeManager()
        val ran = mutableListOf<List<String>>()
        val reply = provisioner(files, manager, ran).define(spec.copy(connection = LibvirtConnection.SYSTEM), host, libvirt)
        assertTrue(reply is VmDefineReply.Refused)
        assertTrue((reply as VmDefineReply.Refused).reasons.single().contains("qemu:///system"))
        assertTrue(manager.defined.isEmpty())
        assertTrue(ran.isEmpty())
    }

    @Test
    fun neverOverwritesAnExistingImage() {
        val files = FakeFiles(mutableSetOf("/v/box.qcow2"))
        val ran = mutableListOf<List<String>>()
        val reply = provisioner(files, FakeManager(), ran).define(spec, host, libvirt)
        assertTrue(reply is VmDefineReply.Refused)
        assertTrue((reply as VmDefineReply.Refused).reasons.single().contains("refusing to overwrite"))
        assertTrue(ran.isEmpty() && files.deleted.isEmpty())
    }

    @Test
    fun refusesWhenTheImageFolderOrAnExistingImageIsMissing() {
        val noDir = spec.copy(disks = listOf(VmDisk("/nowhere/box.qcow2", createSizeGiB = 5)))
        assertTrue(provisioner(FakeFiles(), FakeManager(), mutableListOf()).define(noDir, host, libvirt) is VmDefineReply.Refused)
        val missing = spec.copy(disks = listOf(VmDisk("/v/old.qcow2")))
        val reply = provisioner(FakeFiles(), FakeManager(), mutableListOf()).define(missing, host, libvirt)
        assertTrue((reply as VmDefineReply.Refused).reasons.single().contains("no such image"))
    }

    @Test
    fun refusesWithTheHostFactThatIsMissing() {
        val noKvm = HostCapabilityReport(host.evidence.map {
            if (it.capability == HostCapability.KVM_DEVICE) it.copy(status = CapabilityStatus.UNAVAILABLE, detail = "no /dev/kvm") else it
        })
        val ran = mutableListOf<List<String>>()
        val reply = provisioner(FakeFiles(), FakeManager(), ran).define(spec, noKvm, libvirt)
        assertEquals(listOf("KVM_DEVICE: no /dev/kvm"), (reply as VmDefineReply.Refused).reasons)
        assertTrue(ran.isEmpty())
    }

    @Test
    fun refusesWhenLibvirtCannotBeQueried() {
        val reply = provisioner(FakeFiles(), FakeManager(), mutableListOf())
            .define(spec, host, LibvirtCapabilityReply.Unavailable("no session daemon"))
        assertEquals(listOf("libvirt: no session daemon"), (reply as VmDefineReply.Refused).reasons)
    }

    @Test
    fun aForeignArchitectureNeedsEmulationToBeAskedFor() {
        val arm = spec.copy(arch = GuestArch.AARCH64, machine = null)
        val armCaps = LibvirtCapabilityReply.Report(
            LibvirtCapabilityReport(
                LibvirtConnection.SESSION, "x86_64", null,
                listOf(GuestArchCapability("aarch64", "/usr/bin/qemu-system-aarch64", listOf("virt"), "virt", false, true, firmwareAutoselect = true)),
            ),
        )
        val refused = provisioner(FakeFiles(), FakeManager(), mutableListOf()).define(arm, host, armCaps)
        assertTrue((refused as VmDefineReply.Refused).reasons.single().contains("ask for TCG"))
        val ok = provisioner(FakeFiles(), FakeManager(), mutableListOf()).define(arm.copy(acceleration = VmAcceleration.TCG), host, armCaps)
        assertTrue(ok is VmDefineReply.Defined)
    }

    @Test
    fun aFailedImageCreationRemovesWhatItMadeAndDefinesNothing() {
        val files = FakeFiles()
        val manager = FakeManager()
        val reply = provisioner(files, manager, mutableListOf(), ok = false).define(spec, host, libvirt)
        assertEquals(VmDefineReply.Failed("Could not create the disk image /v/box.qcow2"), reply)
        assertEquals(listOf("/v/box.qcow2"), files.deleted)
        assertTrue(manager.defined.isEmpty())
    }

    @Test
    fun aFailedDefinitionRemovesTheImagesThisAttemptCreated() {
        val files = FakeFiles()
        val manager = FakeManager(DomainResult.Failed("name already used"))
        val reply = provisioner(files, manager, mutableListOf()).define(spec, host, libvirt)
        assertEquals(VmDefineReply.Failed("name already used"), reply)
        assertEquals(listOf("/v/box.qcow2"), files.deleted)
    }

    @Test
    fun aThrowingToolIsAFailureNotACrash() {
        val reply = VmProvisioner(FakeFiles(), FakeManager(), runCommand = { throw IOException("no qemu-img") }).define(spec, host, libvirt)
        assertTrue(reply is VmDefineReply.Failed)
    }

    @Test
    fun sessionManagerChecksWhatTheProviderPrints() {
        val uuid = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"
        val seen = mutableListOf<Pair<List<String>, String?>>()
        fun manager(exit: Int, out: String) = LibvirtSessionDomainManager { command, stdin ->
            seen += command to stdin
            ProviderOutput(exit, out)
        }
        assertEquals(DomainResult.Done(uuid), manager(0, "$uuid\n").define("<domain/>"))
        assertEquals("<domain/>", seen.single().second)
        assertEquals("define", seen.single().first[4])
        assertEquals(DomainResult.Done(uuid), manager(0, uuid).start(uuid))
        assertTrue(manager(1, "").start(uuid) is DomainResult.Failed)
        // A provider that names another domain is not believed.
        assertTrue(manager(0, "11111111-2222-3333-4444-555555555555").shutdown(uuid) is DomainResult.Failed)
        assertTrue(manager(0, "garbage").define("<domain/>") is DomainResult.Failed)
        assertTrue(manager(0, uuid).destroy("not-a-uuid") is DomainResult.Failed)
    }

    @Test
    fun sessionManagerReportsLaunchFailures() {
        val m = LibvirtSessionDomainManager { _, _ -> throw IOException("Could not launch python3") }
        assertEquals(DomainResult.Failed("Could not launch python3"), m.define("<domain/>"))
    }
}
