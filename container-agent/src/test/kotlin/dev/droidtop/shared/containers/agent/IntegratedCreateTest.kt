package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.CapabilityEvidence
import dev.droidtop.shared.containers.engine.CapabilityStatus
import dev.droidtop.shared.containers.engine.CompartmentBackend
import dev.droidtop.shared.containers.engine.CompartmentResidualAuthority.*
import dev.droidtop.shared.containers.engine.EvidenceBasis
import dev.droidtop.shared.containers.engine.HomeSharing
import dev.droidtop.shared.containers.engine.HostCapability
import dev.droidtop.shared.containers.engine.HostCapabilityReport
import dev.droidtop.shared.containers.engine.ImagePull
import dev.droidtop.shared.containers.engine.IntegratedGpu
import dev.droidtop.shared.containers.engine.IntegratedNetwork
import dev.droidtop.shared.containers.engine.IntegratedSpec
import dev.droidtop.shared.containers.engine.ResourceLimits
import dev.droidtop.shared.containers.engine.SharedFolder
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class IntegratedCreateTest {
    private val session = SessionFacts(1000, "/home/u", "/run/user/1000", "wayland-0")
    private val newId = "f".repeat(64)

    private fun spec(
        home: HomeSharing = HomeSharing.NONE,
        display: Boolean = false,
        audio: Boolean = false,
        gpu: IntegratedGpu = IntegratedGpu.NONE,
        network: IntegratedNetwork = IntegratedNetwork.DEFAULT,
        folders: List<SharedFolder> = emptyList(),
        devices: List<String> = emptyList(),
        limits: ResourceLimits = ResourceLimits(),
        pull: ImagePull = ImagePull.NEVER,
    ) = IntegratedSpec("dev-box", "registry.fedoraproject.org/fedora-toolbox:45", pull, home, folders, display, audio, gpu, devices, network, limits)

    private fun args(spec: IntegratedSpec) = integratedCreateArguments(spec, session).first

    @Test
    fun aBareSpecSharesNothingAndNeverPulls() {
        val a = args(spec())
        assertEquals(listOf("create", "--name", "dev-box", "--pull=never"), a.take(4))
        assertTrue("--userns=keep-id" in a && "no-new-privileges" in a)
        assertEquals(listOf("--", "registry.fedoraproject.org/fedora-toolbox:45", "sleep", "infinity"), a.takeLast(4))
        assertFalse("-v" in a || "--device" in a)
        assertEquals(listOf("SHARED_HOST_KERNEL"), declaredShares(spec()))
    }

    @Test
    fun theWholeStoryIsOnlyWhatWasAskedFor() {
        val s = spec(
            home = HomeSharing.READ_WRITE, display = true, audio = true, gpu = IntegratedGpu.DRI_AND_NVIDIA_CDI,
            folders = listOf(SharedFolder("/data/src", "/src")), devices = listOf("/dev/fuse"),
        )
        val a = args(s)
        assertTrue(listOf("-v", "/home/u:/home/u") in a.windowed(2))
        assertTrue(listOf("-v", "/run/user/1000/wayland-0:/run/user/1000/wayland-0") in a.windowed(2))
        assertTrue(listOf("-v", "/run/user/1000/pipewire-0:/run/user/1000/pipewire-0") in a.windowed(2))
        assertTrue(listOf("-v", "/data/src:/src:ro") in a.windowed(2))
        assertTrue(listOf("--device", "/dev/dri") in a.windowed(2) && listOf("--device", "nvidia.com/gpu=all") in a.windowed(2))
        assertTrue(listOf("--device", "/dev/fuse") in a.windowed(2))
    }

    @Test
    fun theRuntimeDirectoryEngineSocketAndPrivilegeAreNeverRequested() {
        val a = args(spec(home = HomeSharing.READ_WRITE, display = true, audio = true))
        assertFalse(a.any { it == "--privileged" || it == "--pid=host" || it.contains("podman.sock") || it.contains("docker.sock") })
        assertFalse(listOf("-v", "/run/user/1000:/run/user/1000") in a.windowed(2))
        assertFalse(a.any { it.startsWith("--security-opt=") && it.contains("disable") })
    }

    @Test
    fun readOnlyHomeAndNetworkChoicesShowInTheArguments() {
        assertTrue(listOf("-v", "/home/u:/home/u:ro") in args(spec(home = HomeSharing.READ_ONLY)).windowed(2))
        assertTrue(listOf("--network", "host") in args(spec(network = IntegratedNetwork.HOST)).windowed(2))
        assertTrue(listOf("--network", "none") in args(spec(network = IntegratedNetwork.NONE)).windowed(2))
        assertTrue(args(spec(pull = ImagePull.MISSING)).contains("--pull=missing"))
    }

    @Test
    fun limitsBecomeEngineFlags() {
        val a = args(spec(limits = ResourceLimits(memoryMiB = 2048, cpus = 1.5, pidsLimit = 512)))
        assertTrue(listOf("--memory", "2048m") in a.windowed(2) && listOf("--cpus", "1.5") in a.windowed(2) && listOf("--pids-limit", "512") in a.windowed(2))
    }

    @Test
    fun displayWithoutAWaylandSocketIsRefusedNotGuessed() {
        val (_, problems) = integratedCreateArguments(spec(display = true), session.copy(waylandDisplay = null))
        assertTrue(problems.single().contains("WAYLAND_DISPLAY"))
        val (_, bad) = integratedCreateArguments(spec(display = true), session.copy(waylandDisplay = "../x"))
        assertEquals(1, bad.size)
    }

    @Test
    fun specsRejectInjectionAndUnsafeRequests() {
        assertThrows(IllegalArgumentException::class.java) { SharedFolder("/a:/etc", "/x") }
        assertThrows(IllegalArgumentException::class.java) { SharedFolder("/a,b", "/x") }
        assertThrows(IllegalArgumentException::class.java) { SharedFolder("/a/../etc", "/x") }
        assertThrows(IllegalArgumentException::class.java) { SharedFolder("rel", "/x") }
        assertThrows(IllegalArgumentException::class.java) { spec(devices = listOf("/etc/passwd")) }
        assertThrows(IllegalArgumentException::class.java) { spec(devices = listOf("/dev/../etc")) }
        assertThrows(IllegalArgumentException::class.java) { IntegratedSpec("bad name", "img", ) }
        assertThrows(IllegalArgumentException::class.java) { IntegratedSpec("ok", "--privileged") }
        assertThrows(IllegalArgumentException::class.java) { IntegratedSpec("ok", "img x") }
        assertThrows(IllegalArgumentException::class.java) { ResourceLimits(cpus = 0.0) }
        assertThrows(IllegalArgumentException::class.java) { ResourceLimits(memoryMiB = 1) }
    }

    /** Builds the inspect JSON Podman would show for these arguments, to compare reported evidence with the plan. */
    private fun inspectFor(a: List<String>): String {
        val mounts = a.windowed(2).filter { it[0] == "-v" }.map { it[1].substringBefore(':') }
        val devices = a.windowed(2).filter { it[0] == "--device" }.map { it[1] }
        val host = a.windowed(2).any { it == listOf("--network", "host") }
        val m = mounts.joinToString(",") { """{"Type":"bind","Source":"$it"}""" }
        val d = devices.filter { it.startsWith("/") }.joinToString(",") { """{"PathOnHost":"$it"}""" }
        val create = (listOf("podman", "create") + a.windowed(2).filter { it[0] == "--device" }.flatMap { it }).joinToString(",") { "\"$it\"" }
        val network = if (host) ",\"NetworkMode\":\"host\"" else ""
        return "[{\"Mounts\":[$m],\"HostConfig\":{\"Devices\":[$d]$network},\"Config\":{\"CreateCommand\":[$create]}}]"
    }

    @Test
    fun theEvidenceReadFromAnAcceptedPlanMatchesWhatTheReplyDeclares() {
        val s = spec(
            home = HomeSharing.READ_WRITE, display = true, audio = true, gpu = IntegratedGpu.DRI_AND_NVIDIA_CDI,
            folders = listOf(SharedFolder("/data/src", "/src")), network = IntegratedNetwork.HOST,
        )
        val found = integratedResidualAuthority(inspectFor(args(s)), "/home/u", "/run/user/1000").map { it.name }.toSet()
        assertEquals(declaredShares(s).toSet(), found)
    }

    @Test
    fun aBareSpecReadsBackAsOnlyTheSharedKernel() {
        val found = integratedResidualAuthority(inspectFor(args(spec())), "/home/u", "/run/user/1000")
        assertEquals(setOf(SHARED_HOST_KERNEL), found)
    }

    private fun ready() = HostCapabilityReport(
        HostCapability.entries.map { CapabilityEvidence(it, CapabilityStatus.AVAILABLE, EvidenceBasis.OBSERVED, "ok") },
    )

    private fun provisioner(
        ran: MutableList<List<String>>,
        out: ProviderOutput = ProviderOutput(0, "$newId\n"),
        enrolled: MutableList<dev.droidtop.shared.containers.engine.Compartment> = mutableListOf(),
        enrollFailure: String? = null,
    ) = IntegratedProvisioner(
        run = { ran += it; if (it.contains("rm")) ProviderOutput(0, "") else out },
        enroll = { enrolled += it; enrollFailure },
    )

    @Test
    fun creationEnrollsTheNewContainerAsTheIntegratedKind() {
        val ran = mutableListOf<List<String>>()
        val enrolled = mutableListOf<dev.droidtop.shared.containers.engine.Compartment>()
        val s = spec(home = HomeSharing.READ_ONLY, display = true)
        val reply = provisioner(ran, enrolled = enrolled).create(s, "dev-box", session, integratedHostRequirements(ready()))
        reply as IntegratedCreateReply.Created
        assertEquals(newId, reply.containerId)
        assertEquals(CompartmentBackend.INTEGRATED_CONTAINER, enrolled.single().runtime.backend)
        assertTrue(enrolled.single().requiredGuarantees.isEmpty())
        assertEquals(declaredShares(s), reply.shares)
        assertEquals("/usr/bin/podman", ran.single()[0])
        assertTrue(ran.single().containsAll(listOf("--remote=false", "container", "create")))
        assertTrue(reply.notes.any { it.contains("no guarantee is claimed") })
    }

    @Test
    fun aMissingHostFacilityRefusesBeforeAnythingRuns() {
        val ran = mutableListOf<List<String>>()
        val noCdi = HostCapabilityReport(ready().evidence.map {
            if (it.capability == HostCapability.NVIDIA_CDI) it.copy(status = CapabilityStatus.UNAVAILABLE, detail = "No CDI spec") else it
        })
        val reply = provisioner(ran).create(spec(gpu = IntegratedGpu.NVIDIA_CDI), "dev-box", session, integratedHostRequirements(noCdi))
        assertEquals(listOf("NVIDIA_CDI: No CDI spec"), (reply as IntegratedCreateReply.Refused).reasons)
        assertTrue(ran.isEmpty())
    }

    @Test
    fun anEnrollmentFailureRemovesTheContainerJustMade() {
        val ran = mutableListOf<List<String>>()
        val reply = provisioner(ran, enrollFailure = "This container is already enrolled.").create(spec(), "dev-box", session) { emptyList() }
        assertTrue(reply is IntegratedCreateReply.Failed)
        assertTrue((reply as IntegratedCreateReply.Failed).reason.contains("removed"))
        val removal = ran.last()
        assertTrue(removal.containsAll(listOf("rm", "--force")) && removal.last() == newId)
    }

    @Test
    fun podmanFailuresAndBadOutputCreateNothingEnrolled() {
        val enrolled = mutableListOf<dev.droidtop.shared.containers.engine.Compartment>()
        assertTrue(provisioner(mutableListOf(), ProviderOutput(125, ""), enrolled).create(spec(), "dev-box", session) { emptyList() } is IntegratedCreateReply.Failed)
        assertTrue(provisioner(mutableListOf(), ProviderOutput(0, "not an id"), enrolled).create(spec(), "dev-box", session) { emptyList() } is IntegratedCreateReply.Failed)
        val throwing = IntegratedProvisioner({ throw IOException("no podman") }, { null })
        assertTrue(throwing.create(spec(), "dev-box", session) { emptyList() } is IntegratedCreateReply.Failed)
        assertTrue(enrolled.isEmpty())
    }

    @Test
    fun aBadCompartmentIdRemovesTheContainerAndRefuses() {
        val ran = mutableListOf<List<String>>()
        val reply = provisioner(ran).create(spec(), "Bad ID", session) { emptyList() }
        assertTrue(reply is IntegratedCreateReply.Refused)
        assertTrue(ran.last().contains("rm"))
    }

    @Test
    fun limitsAddAnHonestNoteAboutDelegation() {
        val reply = provisioner(mutableListOf()).create(spec(limits = ResourceLimits(memoryMiB = 512)), "dev-box", session) { emptyList() }
        assertTrue((reply as IntegratedCreateReply.Created).notes.any { it.contains("delegated") })
    }
}
