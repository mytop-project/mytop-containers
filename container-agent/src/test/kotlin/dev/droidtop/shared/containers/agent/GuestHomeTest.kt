package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.CapabilityEvidence
import dev.droidtop.shared.containers.engine.CapabilityStatus
import dev.droidtop.shared.containers.engine.EvidenceBasis
import dev.droidtop.shared.containers.engine.GuestArchCapability
import dev.droidtop.shared.containers.engine.HostCapability
import dev.droidtop.shared.containers.engine.HostCapabilityReport
import dev.droidtop.shared.containers.engine.LibvirtCapabilityReply
import dev.droidtop.shared.containers.engine.LibvirtCapabilityReport
import dev.droidtop.shared.containers.engine.LibvirtConnection
import dev.droidtop.shared.containers.engine.VirtiofsShare
import dev.droidtop.shared.containers.engine.VmDefineReply
import dev.droidtop.shared.containers.engine.VmDisk
import dev.droidtop.shared.containers.engine.VmGuest
import dev.droidtop.shared.containers.engine.VmHomeAccess
import dev.droidtop.shared.containers.engine.VmNetwork
import dev.droidtop.shared.containers.engine.VmProvisioning
import dev.droidtop.shared.containers.engine.VmSpec
import dev.droidtop.shared.containers.engine.VmVideo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

private class HomeFiles(val present: MutableSet<String> = mutableSetOf(), val dirs: Set<String> = setOf("/v", FAKE_HOME)) : DiskFiles {
    val deleted = mutableListOf<String>()
    override fun exists(path: String) = path in present
    override fun isDirectory(path: String) = path in dirs
    override fun delete(path: String) {
        present -= path
        deleted += path
    }
}

private class HomeManager : DomainManager {
    val defined = mutableListOf<String>()
    override fun define(xml: String): DomainResult = DomainResult.Done("11111111-2222-3333-4444-555555555555").also { defined += xml }
    override fun start(uuid: String): DomainResult = DomainResult.Done(uuid)
    override fun shutdown(uuid: String): DomainResult = DomainResult.Done(uuid)
    override fun destroy(uuid: String): DomainResult = DomainResult.Done(uuid)
}

/** A made-up home directory: the tests prove the agent uses the directory it is given, not any path of the machine running them. */
private const val FAKE_HOME = "/srv/people/tester"

class GuestHomeTest {
    private fun linux(
        home: VmHomeAccess = VmHomeAccess.READ_WRITE,
        provisioning: VmProvisioning? = null,
        shares: List<VirtiofsShare> = emptyList(),
        network: VmNetwork = VmNetwork.USER,
        bridge: String? = null,
    ) = VmSpec(
        name = "box", cpus = 2, memoryMiB = 2048, disks = listOf(VmDisk("/v/box.qcow2", createSizeGiB = 20)),
        home = home, provisioning = provisioning, shares = shares, network = network, bridge = bridge,
    )

    private val host = HostCapabilityReport(
        HostCapability.entries.map { CapabilityEvidence(it, CapabilityStatus.AVAILABLE, EvidenceBasis.OBSERVED, "ok") },
        bridges = listOf("virbr0"),
    )

    private val libvirt = LibvirtCapabilityReply.Report(
        LibvirtCapabilityReport(
            LibvirtConnection.SESSION, "x86_64", null,
            listOf(GuestArchCapability("x86_64", "/usr/bin/qemu-system-x86_64", listOf("q35", "pc"), "q35", true, true, firmwareAutoselect = true)),
        ),
    )

    private fun provisioner(files: HomeFiles, manager: HomeManager, home: String? = FAKE_HOME, seed: (VmSpec, String) -> String? = { _, _ -> null }) =
        VmProvisioner(files, manager, runCommand = { true }, homeDir = { home }, writeSeed = seed)

    @Test
    fun theHomeShareIsTheAgentsOwnHomeDirectoryNeverOneFromTheSpec() {
        val resolved = resolveHomeShare(linux(VmHomeAccess.READ_WRITE), FAKE_HOME + "/")
        assertEquals(listOf(VirtiofsShare(FAKE_HOME, "home", readOnly = false)), resolved.shares)
        assertEquals(VmHomeAccess.READ_WRITE, resolved.home)
        assertEquals(true, resolveHomeShare(linux(VmHomeAccess.READ_ONLY), FAKE_HOME).shares.single().readOnly)
        // No access means no share and no lookup.
        assertEquals(emptyList<VirtiofsShare>(), resolveHomeShare(linux(VmHomeAccess.NONE), null).shares)
    }

    @Test
    fun anUnusableHomeOrAReservedTagIsRefusedInWords() {
        for (bad in listOf(null, "", "/", "relative/home")) {
            val error = assertThrows(IllegalArgumentException::class.java) { resolveHomeShare(linux(), bad) }
            assertTrue(error.message!!.contains("home folder"))
        }
        val taken = linux(shares = listOf(VirtiofsShare("/srv/other", "home")))
        assertTrue(assertThrows(IllegalArgumentException::class.java) { resolveHomeShare(taken, FAKE_HOME) }.message!!.contains("reserved"))
    }

    @Test
    fun theDomainSharesTheHomeWithSharedMemoryBackingAndTheRightAccess() {
        val rw = renderDomainXml(resolveHomeShare(linux(VmHomeAccess.READ_WRITE), FAKE_HOME))
        assertTrue(rw, rw.contains("<filesystem type=\"mount\" accessmode=\"passthrough\">"))
        assertTrue(rw, rw.contains("<driver type=\"virtiofs\"/>"))
        assertTrue(rw, rw.contains("<source dir=\"$FAKE_HOME\"/>"))
        assertTrue(rw, rw.contains("<target dir=\"home\"/>"))
        assertFalse(rw, rw.contains("<readonly/>"))
        // virtiofs needs the guest's memory to be shared with the host.
        assertTrue(rw, rw.contains("<memoryBacking>"))
        assertTrue(rw, rw.contains("<source type=\"memfd\"/>"))
        assertTrue(rw, rw.contains("<access mode=\"shared\"/>"))
        val ro = renderDomainXml(resolveHomeShare(linux(VmHomeAccess.READ_ONLY), FAKE_HOME))
        assertTrue(ro, ro.contains("<readonly/>"))
        // Without home access nothing is shared and memory is not forced to be shared.
        val none = renderDomainXml(linux(VmHomeAccess.NONE))
        assertFalse(none, none.contains("virtiofs") || none.contains("memoryBacking"))
    }

    @Test
    fun aDomainIsNeverRenderedWithoutTheHomeShareItWasAskedFor() {
        assertThrows(IllegalArgumentException::class.java) { renderDomainXml(linux(VmHomeAccess.READ_WRITE)) }
    }

    @Test
    fun hostServicesNetworkingIsABridgeAndTheHomeShareNeedsVirtiofs() {
        val spec = resolveHomeShare(linux(network = VmNetwork.BRIDGE, bridge = "virbr0"), FAKE_HOME)
        val xml = renderDomainXml(spec)
        assertTrue(xml, xml.contains("<interface type=\"bridge\">"))
        assertTrue(xml, xml.contains("<source bridge=\"virbr0\"/>"))
        assertTrue(HostCapability.VIRTIOFS in requiredHostCapabilities(spec))
        assertTrue(HostCapability.VIRTIOFS in requiredHostCapabilities(linux()))
        assertTrue(HostCapability.QEMU_BRIDGE_HELPER in requiredHostCapabilities(spec))
        val noVirtiofs = HostCapabilityReport(host.evidence.map {
            if (it.capability == HostCapability.VIRTIOFS) it.copy(status = CapabilityStatus.UNAVAILABLE, detail = "virtiofsd not installed") else it
        }, bridges = listOf("virbr0"))
        assertEquals(listOf("VIRTIOFS: virtiofsd not installed"), unmetHostRequirements(spec, noVirtiofs))
        val wrongBridge = linux(network = VmNetwork.BRIDGE, bridge = "br9")
        assertTrue(unmetHostRequirements(wrongBridge.copy(home = VmHomeAccess.NONE), host).single().contains("Bridge br9 is not allowed"))
    }

    @Test
    fun definingResolvesTheHomeOnTheAgentAndSaysWhatTheGuestStillHasToDo() {
        val manager = HomeManager()
        val reply = provisioner(HomeFiles(), manager).define(linux(), host, libvirt) as VmDefineReply.Defined
        assertTrue(manager.defined.single().contains("<source dir=\"$FAKE_HOME\"/>"))
        val note = reply.notes.single()
        assertTrue(note, note.contains("virtiofs share \"home\""))
        assertTrue(note, note.contains("sudo mount -t virtiofs home /mnt/host-home"))
        // Honest: it never says the folder is mounted, only that it is attached.
        assertFalse(note, note.contains("is mounted"))
    }

    @Test
    fun aMissingHomeFolderIsRefusedBeforeAnythingIsCreated() {
        val files = HomeFiles(dirs = setOf("/v"))
        val manager = HomeManager()
        val reply = provisioner(files, manager).define(linux(), host, libvirt)
        assertTrue((reply as VmDefineReply.Refused).reasons.single().contains("no such folder to share"))
        assertTrue(manager.defined.isEmpty())
        val none = provisioner(HomeFiles(), manager, home = null).define(linux(), host, libvirt)
        assertTrue((none as VmDefineReply.Refused).reasons.single().contains("could not find the home folder"))
    }

    @Test
    fun missingVirtiofsRefusesTheWholeHomeRequestInsteadOfDroppingIt() {
        val noVirtiofs = HostCapabilityReport(host.evidence.map {
            if (it.capability == HostCapability.VIRTIOFS) it.copy(status = CapabilityStatus.UNAVAILABLE, detail = "virtiofsd not installed") else it
        })
        val manager = HomeManager()
        val reply = provisioner(HomeFiles(), manager).define(linux(), noVirtiofs, libvirt)
        assertEquals(listOf("VIRTIOFS: virtiofsd not installed"), (reply as VmDefineReply.Refused).reasons)
        assertTrue(manager.defined.isEmpty())
    }

    @Test
    fun aCloudInitSeedMountsTheHomeAtBootAndItsFailureFailsTheCreation() {
        val spec = linux(provisioning = VmProvisioning.CloudInit("/v/seed.iso", mountHome = true))
        val written = mutableListOf<String>()
        val files = HomeFiles()
        val manager = HomeManager()
        val ok = provisioner(files, manager, seed = { _, path -> written += path; null }).define(spec, host, libvirt) as VmDefineReply.Defined
        assertEquals(listOf("/v/seed.iso"), written)
        assertEquals(listOf("/v/box.qcow2", "/v/seed.iso"), ok.createdDisks)
        assertTrue(ok.notes.single().contains("cloud-init"))
        assertTrue(manager.defined.single().contains("/v/seed.iso"))

        val failedFiles = HomeFiles()
        val failedManager = HomeManager()
        val failed = provisioner(failedFiles, failedManager, seed = { _, _ -> "none of the ISO tools is installed" }).define(spec, host, libvirt)
        assertEquals(VmDefineReply.Failed("none of the ISO tools is installed"), failed)
        assertEquals(listOf("/v/box.qcow2"), failedFiles.deleted)
        assertTrue(failedManager.defined.isEmpty())

        // Never over an existing file.
        val taken = provisioner(HomeFiles(present = mutableSetOf("/v/seed.iso")), HomeManager()).define(spec, host, libvirt)
        assertTrue((taken as VmDefineReply.Refused).reasons.single().contains("refusing to overwrite"))
    }

    @Test
    fun theSeedMountsByTagAtTheGuestPathAndReportsFailureOnTheConsole() {
        val seed = VmProvisioning.CloudInit("/v/seed.iso", mountHome = true, mountFolders = true, installGuestAgent = true)
        val spec = linux(VmHomeAccess.READ_WRITE, seed, shares = listOf(VirtiofsShare("/private", "host1", true)))
        val rw = guestSeedData(resolveHomeShare(spec, FAKE_HOME))
        assertTrue(rw.startsWith("#cloud-config\n"))
        assertTrue(rw.contains("'home', '/mnt/host-home', virtiofs, 'rw,nofail,nodev,nosuid'"))
        assertTrue(rw.contains("'host1', '/mnt/host-folder-1', virtiofs, 'ro,nofail,nodev,nosuid'"))
        assertTrue(rw.contains("qemu-guest-agent"))
        assertTrue(rw.contains("> /dev/console"))
        assertFalse(rw.contains(FAKE_HOME) || rw.contains("/private"))
        val decoded = kotlinx.serialization.json.Json.decodeFromString(VmProvisioning.serializer(),
            """{"type":"dev.droidtop.shared.containers.engine.VmProvisioning.CloudInit","seedIsoPath":"/v/seed.iso","mountHome":true}""")
        assertFalse(guestSeedData(linux(provisioning = decoded)).contains("packages:"))
        assertTrue(homeMountMetaData("box").contains("instance-id: box-home"))
    }

    @Test
    fun theSeedIsWrittenWithTheFirstIsoToolThatExistsAndAFailureCleansUp() {
        assertEquals(
            listOf("/usr/bin/genisoimage", "-output", "/v/seed.iso", "-volid", "cidata", "-joliet", "-rock", "/w"),
            seedIsoCommand("/v/seed.iso", "/w", exists = { it == "/usr/bin/genisoimage" }),
        )
        assertEquals("/usr/bin/xorriso", seedIsoCommand("/v/seed.iso", "/w", exists = { true })!!.first())
        assertNull(seedIsoCommand("/v/seed.iso", "/w", exists = { false }))
        val spec = linux(provisioning = VmProvisioning.CloudInit("/v/seed.iso", mountHome = true))
        val missingTool = buildHomeSeed(spec, "/v/seed.iso", run = { true }, exists = { false })
        assertTrue(missingTool!!.contains("none of"))
        val failedRun = buildHomeSeed(spec, "/v/seed.iso", run = { false }, exists = { it.startsWith("/usr/bin/") })
        assertTrue(failedRun!!.contains("Could not write the cloud-init seed"))
        assertTrue(buildHomeSeed(spec, "/v/seed.iso", run = { true }, exists = { it == "/v/seed.iso" })!!.contains("refusing to overwrite"))
    }

    @Test
    fun aSeedNeedsALinuxGuestAndHomeAccess() {
        assertThrows(IllegalArgumentException::class.java) { linux(VmHomeAccess.NONE, VmProvisioning.CloudInit("/v/seed.iso", mountHome = true)) }
        assertThrows(IllegalArgumentException::class.java) {
            VmSpec(
                name = "win", guest = VmGuest.WINDOWS_11, tpm = true, video = VmVideo.QXL, cpus = 2, memoryMiB = 4096,
                disks = listOf(VmDisk("/v/w.qcow2", createSizeGiB = 60)), home = VmHomeAccess.READ_WRITE,
                provisioning = VmProvisioning.CloudInit("/v/seed.iso", mountHome = true),
            )
        }
    }

    @Test
    fun windowsGetsTheShareAndAnExactStatementOfWhatItStillNeeds() {
        val windows = VmSpec(
            name = "win", guest = VmGuest.WINDOWS_11, tpm = true, video = VmVideo.QXL, cpus = 2, memoryMiB = 4096,
            disks = listOf(VmDisk("/v/w.qcow2", createSizeGiB = 60)), home = VmHomeAccess.READ_WRITE,
        )
        val note = homeGuestNotes(resolveHomeShare(windows, FAKE_HOME)).single()
        assertTrue(note, note.contains("virtio-win") && note.contains("WinFsp"))
        assertTrue(note, note.contains("does not mount it by itself"))
    }
}
