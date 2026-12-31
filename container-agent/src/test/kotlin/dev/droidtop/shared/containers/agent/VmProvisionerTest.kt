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

    private val desktopUser = ShareIdentity(uid = 1000, gid = 1001)

    private fun defineSystem(requested: VmSpec, manager: FakeManager, identity: () -> ShareIdentity?): VmDefineReply =
        VmProvisioner(
            FakeFiles(dirs = setOf("/v", "/srv", "/srv/ro", "/home/u")), manager, runCommand = { true }, homeDir = { "/home/u" },
            shareIdentity = identity,
        ).define(requested, host, systemLibvirt)

    @Test
    fun aSystemVmSharesFoldersByMappingOnlyGuestRootToTheDesktopUser() {
        val system = spec.copy(connection = LibvirtConnection.SYSTEM)
        val requests = listOf(
            system.copy(home = VmHomeAccess.READ_WRITE),
            system.copy(shares = listOf(VirtiofsShare("/srv", "srv"))),
        )
        for (request in requests) {
            val manager = FakeManager(connection = LibvirtConnection.SYSTEM)
            val reply = defineSystem(request, manager) { desktopUser }
            assertTrue(reply.toString(), reply is VmDefineReply.Defined)
            val xml = manager.defined.single()
            // Exactly one uid and one gid entry per share: guest 0 onto the desktop user, count 1, nothing else.
            assertEquals(1, Regex("<uid ").findAll(xml).count())
            assertEquals(1, Regex("<gid ").findAll(xml).count())
            assertTrue(xml, xml.contains("<uid start=\"0\" target=\"1000\" count=\"1\"/>"))
            assertTrue(xml, xml.contains("<gid start=\"0\" target=\"1001\" count=\"1\"/>"))
            assertTrue(xml.contains("accessmode=\"passthrough\"") && !xml.contains("<readonly"))
            val notes = (reply as VmDefineReply.Defined).notes.joinToString(" ")
            assertTrue(notes, notes.contains("guest's root user") && notes.contains("uid 1000") && notes.contains("gid 1001"))
            assertTrue(notes, notes.contains("Other guest users are not mapped") && notes.contains("not tested"))
        }
    }

    @Test
    fun aSystemShareFailsClosedWithoutAUsableIdentity() {
        val system = spec.copy(connection = LibvirtConnection.SYSTEM)
        for (request in listOf(system.copy(home = VmHomeAccess.READ_WRITE), system.copy(shares = listOf(VirtiofsShare("/srv", "srv"))))) {
            val manager = FakeManager(connection = LibvirtConnection.SYSTEM)
            val reply = defineSystem(request, manager) { null }
            assertTrue(reply.toString(), reply is VmDefineReply.Refused)
            assertEquals(listOf(SYSTEM_SHARE_IDENTITY_REFUSAL), (reply as VmDefineReply.Refused).reasons)
            assertTrue(manager.defined.isEmpty())
        }
    }

    @Test
    fun aSystemReadOnlyShareIsRefusedBecauseTheVersionsAreNotVerified() {
        val system = spec.copy(connection = LibvirtConnection.SYSTEM)
        val requests = listOf(
            system.copy(home = VmHomeAccess.READ_ONLY),
            system.copy(shares = listOf(VirtiofsShare("/srv", "srv", readOnly = true))),
            // One read-only share among writable ones refuses the whole request; nothing is silently made writable.
            system.copy(shares = listOf(VirtiofsShare("/srv", "srv"), VirtiofsShare("/srv/ro", "ro", readOnly = true))),
        )
        for (request in requests) {
            val manager = FakeManager(connection = LibvirtConnection.SYSTEM)
            // Even a known identity and a new-looking libvirt version do not make read-only claimable here.
            val reply = defineSystem(request, manager) { desktopUser }
            assertTrue(reply.toString(), reply is VmDefineReply.Refused)
            assertEquals(listOf(SYSTEM_READONLY_REFUSAL), (reply as VmDefineReply.Refused).reasons)
            assertTrue(manager.defined.isEmpty())
        }
        // The refusal names the documented requirement and the gap, and promises nothing.
        assertTrue(SYSTEM_READONLY_REFUSAL.contains("libvirt 11") && SYSTEM_READONLY_REFUSAL.contains("virtiofsd 1.13"))
        assertTrue(SYSTEM_READONLY_REFUSAL.contains("does not verify"))
    }

    @Test
    fun theIdentityIsOnlyAskedForWhenASystemShareIsAndSessionSharesAreUnchanged() {
        val system = spec.copy(connection = LibvirtConnection.SYSTEM)
        val asked = mutableListOf<String>()
        val none = defineSystem(system, FakeManager(connection = LibvirtConnection.SYSTEM)) { asked += "asked"; null }
        assertTrue(none.toString(), none is VmDefineReply.Defined)
        assertTrue((none as VmDefineReply.Defined).notes.isEmpty())
        val manager = FakeManager()
        val session = VmProvisioner(
            FakeFiles(dirs = setOf("/v", "/srv")), manager, runCommand = { true }, homeDir = { "/home/u" },
            shareIdentity = { asked += "asked"; null },
        ).define(spec.copy(shares = listOf(VirtiofsShare("/srv", "srv", readOnly = true))), host, libvirt)
        assertTrue(session.toString(), session is VmDefineReply.Defined)
        // A session share keeps its read-only flag and gets no ID mapping.
        assertTrue(manager.defined.single().contains("<readonly/>") && !manager.defined.single().contains("idmap"))
        assertTrue(asked.isEmpty())
    }

    @Test
    fun theRendererItselfRefusesASystemShareWithoutAMappingOrWithReadOnly() {
        val system = spec.copy(connection = LibvirtConnection.SYSTEM, shares = listOf(VirtiofsShare("/srv", "srv")))
        assertThrows(IllegalArgumentException::class.java) { renderDomainXml(system) }
        assertTrue(renderDomainXml(system, shareIdentity = desktopUser).contains("<idmap>"))
        val readOnly = system.copy(shares = listOf(VirtiofsShare("/srv", "srv", readOnly = true)))
        assertThrows(IllegalArgumentException::class.java) { renderDomainXml(readOnly, shareIdentity = desktopUser) }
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
