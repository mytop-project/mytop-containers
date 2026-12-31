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
import dev.droidtop.shared.containers.engine.VirtiofsShare
import dev.droidtop.shared.containers.engine.VmFirmware
import dev.droidtop.shared.containers.engine.VmHomeAccess
import dev.droidtop.shared.containers.engine.VmSpec
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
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

private class FakeManager(
    var result: DomainResult = DomainResult.Done("11111111-2222-3333-4444-555555555555"),
    override val connection: LibvirtConnection = LibvirtConnection.SESSION,
) : DomainManager {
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

    private val systemLibvirt = LibvirtCapabilityReply.Report(
        LibvirtCapabilityReport(
            LibvirtConnection.SYSTEM, "x86_64", null,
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
    fun aSystemSpecIsRefusedByASessionManagerNeverDefinedInTheUserSession() {
        val files = FakeFiles()
        val manager = FakeManager()
        val ran = mutableListOf<List<String>>()
        val reply = provisioner(files, manager, ran).define(spec.copy(connection = LibvirtConnection.SYSTEM), host, systemLibvirt)
        assertTrue(reply is VmDefineReply.Refused)
        assertTrue((reply as VmDefineReply.Refused).reasons.single().contains("qemu:///system"))
        assertTrue(manager.defined.isEmpty())
        assertTrue(ran.isEmpty())
    }

    @Test
    fun aSessionSpecIsRefusedBySystemManager() {
        val manager = FakeManager(connection = LibvirtConnection.SYSTEM)
        val ran = mutableListOf<List<String>>()
        val reply = provisioner(FakeFiles(), manager, ran).define(spec, host, libvirt)
        assertTrue(reply is VmDefineReply.Refused)
        assertTrue(manager.defined.isEmpty() && ran.isEmpty())
    }

    @Test
    fun aSystemSpecIsDefinedOnTheSystemManagerAndOnlyThere() {
        val files = FakeFiles()
        val manager = FakeManager(connection = LibvirtConnection.SYSTEM)
        val ran = mutableListOf<List<String>>()
        val reply = provisioner(files, manager, ran).define(spec.copy(connection = LibvirtConnection.SYSTEM), host, systemLibvirt)
        assertEquals(VmDefineReply.Defined("11111111-2222-3333-4444-555555555555", listOf("/v/box.qcow2")), reply)
        assertEquals(1, manager.defined.size)
    }

    @Test
    fun aSystemSpecIsNotJudgedByTheSessionCapabilityReport() {
        val manager = FakeManager(connection = LibvirtConnection.SYSTEM)
        val ran = mutableListOf<List<String>>()
        val reply = provisioner(FakeFiles(), manager, ran).define(spec.copy(connection = LibvirtConnection.SYSTEM), host, libvirt)
        assertTrue((reply as VmDefineReply.Refused).reasons.single().contains("not qemu:///system"))
        assertTrue(manager.defined.isEmpty() && ran.isEmpty())
    }

    @Test
    fun aDeniedSystemConnectionRefusesWithLibvirtsReasonAndCreatesNothing() {
        val manager = FakeManager(connection = LibvirtConnection.SYSTEM)
        val ran = mutableListOf<List<String>>()
        val denied = LibvirtCapabilityReply.Unavailable("authentication failed: access denied by polkit")
        val reply = provisioner(FakeFiles(), manager, ran).define(spec.copy(connection = LibvirtConnection.SYSTEM), host, denied)
        assertEquals(listOf("libvirt: authentication failed: access denied by polkit"), (reply as VmDefineReply.Refused).reasons)
        assertTrue(manager.defined.isEmpty() && ran.isEmpty())
    }

    @Test
    fun systemHostRequirementIsTheSystemSocketNotTheSessionOne() {
        val system = spec.copy(connection = LibvirtConnection.SYSTEM)
        assertTrue(HostCapability.LIBVIRT_SYSTEM in requiredHostCapabilities(system))
        assertTrue(HostCapability.LIBVIRT_SESSION !in requiredHostCapabilities(system))
        assertTrue(HostCapability.LIBVIRT_SESSION in requiredHostCapabilities(spec))
        val noSocket = HostCapabilityReport(host.evidence.map {
            if (it.capability == HostCapability.LIBVIRT_SYSTEM) it.copy(status = CapabilityStatus.UNAVAILABLE, detail = "socket not reachable by this user") else it
        })
        assertEquals(listOf("LIBVIRT_SYSTEM: socket not reachable by this user"), unmetHostRequirements(system, noSocket))
        // The session socket being absent says nothing about a system request.
        val noSession = HostCapabilityReport(host.evidence.map {
            if (it.capability == HostCapability.LIBVIRT_SESSION) it.copy(status = CapabilityStatus.UNAVAILABLE, detail = "none") else it
        })
        assertTrue(unmetHostRequirements(system, noSession).isEmpty())
    }

    @Test
    fun aSystemVmMapsEveryGuestIdentityToTheDesktopAccountAndNeverHostRoot() {
        val system = spec.copy(connection = LibvirtConnection.SYSTEM)
        val capable = host.copy(virtiofsd = dev.droidtop.shared.containers.engine.VirtiofsdFacts("/usr/libexec/virtiofsd", true, true))
        val libvirt = LibvirtCapabilityReply.Report(systemLibvirt.report.copy(libvirtVersion = 11_000_000))
        val user = ServiceIdentity(1000, 1001)
        fun define(request: VmSpec, manager: FakeManager, identity: ServiceIdentity? = user): VmDefineReply =
            VmProvisioner(FakeFiles(dirs = setOf("/v", "/srv", "/home/u")), manager, runCommand = { true },
                homeDir = { "/home/u" }, serviceIdentity = { identity }).define(request, capable, libvirt)
        for (request in listOf(system.copy(home = VmHomeAccess.READ_ONLY), system.copy(home = VmHomeAccess.READ_WRITE),
            system.copy(shares = listOf(VirtiofsShare("/srv", "srv", readOnly = true))), system.copy(shares = listOf(VirtiofsShare("/srv", "srv"))))) {
            val manager = FakeManager(connection = LibvirtConnection.SYSTEM)
            val reply = define(request, manager)
            assertTrue(reply.toString(), reply is VmDefineReply.Defined)
            val xml = manager.defined.single()
            assertTrue(xml.contains("<qemu:commandline>"))
            assertTrue(xml.contains("squash-guest:0:1000:4294967295"))
            assertTrue(xml.contains("squash-guest:0:1001:4294967295"))
            assertTrue(xml.contains("host:1000:1000:1") && xml.contains("host:1001:1001:1"))
            assertTrue(xml.contains("/usr/libexec/virtiofsd"))
            val notes = (reply as VmDefineReply.Defined).notes.joinToString(" ")
            assertTrue(notes.contains("guest users are not separated") || notes.contains("guest cannot tell its own users apart"))
        }
        val denied = FakeManager(connection = LibvirtConnection.SYSTEM)
        val reply = define(system.copy(home = VmHomeAccess.READ_WRITE), denied, null)
        assertTrue(reply is VmDefineReply.Refused)
        assertTrue((reply as VmDefineReply.Refused).reasons.contains(SYSTEM_SHARE_IDENTITY_REFUSAL))
        assertTrue(denied.defined.isEmpty())
        assertTrue(define(system, FakeManager(connection = LibvirtConnection.SYSTEM), null) is VmDefineReply.Defined)
        val old = VmProvisioner(FakeFiles(dirs = setOf("/v", "/home/u")), FakeManager(connection = LibvirtConnection.SYSTEM),
            runCommand = { true }, homeDir = { "/home/u" }, serviceIdentity = { user })
            .define(system.copy(home = VmHomeAccess.READ_ONLY), capable, LibvirtCapabilityReply.Report(libvirt.report.copy(libvirtVersion = 10_000_000)))
        assertTrue(old is VmDefineReply.Refused)
        assertTrue((old as VmDefineReply.Refused).reasons.any { it.contains("libvirt 11") })
        val session = VmProvisioner(FakeFiles(dirs = setOf("/v", "/srv")), FakeManager(), runCommand = { true }, homeDir = { "/home/u" })
            .define(spec.copy(shares = listOf(VirtiofsShare("/srv", "srv"))), host, libvirt = this.libvirt)
        assertTrue(session.toString(), session is VmDefineReply.Defined)
    }

    @Test
    fun aSystemVmCannotBeGivenThePipewireSoundOfTheUserAndSaysWhy() {
        // Libvirt's QEMU account cannot reach /run/user/UID, so the spec is refused in words rather than defined without sound.
        val error = assertThrows(IllegalArgumentException::class.java) {
            spec.copy(connection = LibvirtConnection.SYSTEM, pipewireRuntimeDir = "/run/user/1000")
        }
        assertTrue(error.message, error.message!!.contains("PipeWire"))
    }

    @Test
    fun aSystemVmWithAnImageInHomeIsToldWhatItNeedsAndNothingIsChanged() {
        val manager = FakeManager(connection = LibvirtConnection.SYSTEM)
        val inHome = spec.copy(connection = LibvirtConnection.SYSTEM, disks = listOf(VmDisk("/home/u/vms/box.qcow2", createSizeGiB = 5)))
        val reply = VmProvisioner(FakeFiles(dirs = setOf("/home/u/vms")), manager, runCommand = { true }, homeDir = { "/home/u" })
            .define(inHome, host, systemLibvirt)
        val notes = (reply as VmDefineReply.Defined).notes
        assertTrue(notes.single().contains("/home/u/vms/box.qcow2") && notes.single().contains("changes no permissions"))
        val elsewhere = VmProvisioner(FakeFiles(), FakeManager(connection = LibvirtConnection.SYSTEM), runCommand = { true }, homeDir = { "/home/u" })
            .define(spec.copy(connection = LibvirtConnection.SYSTEM), host, systemLibvirt)
        assertTrue((elsewhere as VmDefineReply.Defined).notes.isEmpty())
    }

    @Test
    fun systemManagerRunsTheScriptBoundToTheSystemUriAndNoSudo() {
        val uuid = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"
        val seen = mutableListOf<List<String>>()
        val manager = LibvirtDomainManager(LibvirtConnection.SYSTEM) { command, _ ->
            seen += command
            ProviderOutput(0, uuid)
        }
        assertEquals(DomainResult.Done(uuid), manager.start(uuid))
        val command = seen.single()
        assertEquals("/usr/bin/python3", command.first())
        assertTrue(command.none { it.contains("sudo") || it.contains("pkexec") })
        val script = command[3]
        assertTrue(script.contains("libvirt.open(\"qemu:///system\")") && script.contains("connection.getURI() != \"qemu:///system\""))
        assertTrue(!script.contains("qemu:///session"))
        // The session manager's script is untouched.
        val session = mutableListOf<List<String>>()
        LibvirtSessionDomainManager { command, _ -> session += command; ProviderOutput(0, uuid) }.start(uuid)
        assertTrue(session.single()[3].contains("libvirt.open(\"qemu:///session\")") && !session.single()[3].contains("qemu:///system"))
    }

    @Test
    fun aFailedStartPassesOnWhatLibvirtSaidAndNeverHidesAPermissionDenial() {
        val manager = LibvirtDomainManager(LibvirtConnection.SYSTEM) { _, _ ->
            ProviderOutput(1, "libvirt: internal error: virtiofsd failed: /home/u: Permission denied\u0007\n")
        }
        val failed = manager.start("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee") as DomainResult.Failed
        assertTrue(failed.reason, failed.reason.contains("libvirt said: internal error: virtiofsd failed: /home/u: Permission denied."))
        assertTrue(failed.reason, !failed.reason.contains('\u0007'))
        assertTrue(failed.reason, failed.reason.contains("qemu:///system"))
    }

    @Test
    fun aDeniedSystemOperationSaysItWasTheSystemConnectionAndHowAccessIsGranted() {
        val manager = LibvirtDomainManager(LibvirtConnection.SYSTEM) { _, _ -> ProviderOutput(1, "") }
        val failed = manager.define("<domain/>") as DomainResult.Failed
        assertTrue(failed.reason.contains("qemu:///system") && failed.reason.contains("polkit"))
        assertTrue(!failed.reason.contains("user session daemon"))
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
