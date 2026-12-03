package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.Compartment
import dev.droidtop.shared.containers.engine.CompartmentBackend
import dev.droidtop.shared.containers.engine.CompartmentResidualAuthority.*
import dev.droidtop.shared.containers.engine.HomeSharing
import dev.droidtop.shared.containers.engine.ImagePull
import dev.droidtop.shared.containers.engine.IntegratedGpu
import dev.droidtop.shared.containers.engine.IntegratedNetwork
import dev.droidtop.shared.containers.engine.IntegratedSpec
import dev.droidtop.shared.containers.engine.ResourceLimits
import dev.droidtop.shared.containers.engine.SharedFolder
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private class UnitStore(val files: MutableMap<Path, String> = mutableMapOf(), val failWith: IOException? = null) : ContextStore {
    override fun read(path: Path): String? = files[path]
    override fun createNew(path: Path, content: String) {
        failWith?.let { throw it }
        if (path in files) throw FileAlreadyExistsException(path.toString())
        files[path] = content
    }
}

class QuadletUnitTest {
    private val session = SessionFacts(1000, "/home/u", "/run/user/1000", "wayland-0")
    private val config = Path.of("/home/u/.config")
    private val id = "9".repeat(64)

    private fun spec(
        home: HomeSharing = HomeSharing.NONE,
        display: Boolean = false,
        audio: Boolean = false,
        gpu: IntegratedGpu = IntegratedGpu.NONE,
        network: IntegratedNetwork = IntegratedNetwork.DEFAULT,
        folders: List<SharedFolder> = emptyList(),
        limits: ResourceLimits = ResourceLimits(),
        command: List<String> = listOf("sleep", "infinity"),
    ) = IntegratedSpec("dev-box", "registry.example/fedora-toolbox:45", ImagePull.NEVER, home, folders, display, audio, gpu, emptyList(), network, limits, command)

    private fun lines(spec: IntegratedSpec) = renderQuadletContainer(spec, session).first.lines()

    @Test
    fun aBareSpecIsAMinimalUnitThatNeverPullsAndKeepsPrivilegesDown() {
        val l = lines(spec())
        assertTrue("[Container]" in l && "[Service]" in l && "[Install]" in l)
        assertTrue("ContainerName=dev-box" in l && "Pull=never" in l && "UserNS=keep-id" in l && "NoNewPrivileges=true" in l)
        assertTrue("Label=io.mytop.kind=integrated" in l)
        assertTrue("Exec=sleep infinity" in l)
        assertTrue("WantedBy=default.target" in l && "Restart=on-failure" in l)
        assertTrue(l.none { it.startsWith("Volume=") || it.startsWith("AddDevice=") })
    }

    @Test
    fun sharingBecomesVolumesDevicesAndEnvironment() {
        val l = lines(spec(home = HomeSharing.READ_ONLY, display = true, audio = true, gpu = IntegratedGpu.DRI_AND_NVIDIA_CDI, folders = listOf(SharedFolder("/data", "/d", readOnly = false))))
        assertTrue("Volume=/home/u:/home/u:ro" in l)
        assertTrue("Volume=/run/user/1000/wayland-0:/run/user/1000/wayland-0" in l)
        assertTrue("Volume=/run/user/1000/pipewire-0:/run/user/1000/pipewire-0" in l)
        assertTrue("Volume=/data:/d" in l)
        assertTrue("AddDevice=/dev/dri" in l && "AddDevice=nvidia.com/gpu=all" in l)
        assertTrue("Environment=WAYLAND_DISPLAY=wayland-0" in l)
        assertEquals(1, l.count { it == "Environment=XDG_RUNTIME_DIR=/run/user/1000" })
    }

    @Test
    fun noPrivilegedModeEngineSocketOrRuntimeDirectoryCanAppear() {
        val text = renderQuadletContainer(spec(home = HomeSharing.READ_WRITE, display = true, audio = true), session).first
        assertFalse(text.contains("Privileged") || text.contains("PidsLimit=host") || text.contains("podman.sock") || text.contains("docker.sock"))
        assertFalse(text.lines().contains("Volume=/run/user/1000:/run/user/1000"))
    }

    @Test
    fun limitsAndNetworkAreRendered() {
        val l = lines(spec(network = IntegratedNetwork.HOST, limits = ResourceLimits(memoryMiB = 1024, cpus = 2.0, pidsLimit = 100)))
        assertTrue("Network=host" in l && "PidsLimit=100" in l && "PodmanArgs=--memory 1024m" in l && "PodmanArgs=--cpus 2.0" in l)
    }

    @Test
    fun execQuotesArgumentsAndNeutralisesSystemdSyntax() {
        val l = lines(spec(command = listOf("sh", "-c", "echo \"a b\" \$HOME 100%")))
        val exec = l.single { it.startsWith("Exec=") }
        assertEquals("Exec=sh -c \"echo \\\"a b\\\" \$\$HOME 100%%\"", exec)
    }

    @Test
    fun aMissingWaylandSocketIsRefused() {
        val (_, problems) = renderQuadletContainer(spec(display = true), session.copy(waylandDisplay = null))
        assertTrue(problems.single().contains("WAYLAND_DISPLAY"))
    }

    /** Reads the unit back as the inspect JSON Podman would show for it, to compare evidence with the declaration. */
    private fun inspectFor(unit: List<String>): String {
        val mounts = unit.filter { it.startsWith("Volume=") }.map { it.removePrefix("Volume=").substringBefore(':') }
        val devices = unit.filter { it.startsWith("AddDevice=") }.map { it.removePrefix("AddDevice=") }
        val m = mounts.joinToString(",") { "{\"Type\":\"bind\",\"Source\":\"$it\"}" }
        val d = devices.filter { it.startsWith("/") }.joinToString(",") { "{\"PathOnHost\":\"$it\"}" }
        val create = (listOf("podman", "create") + devices.flatMap { listOf("--device", it) }).joinToString(",") { "\"$it\"" }
        val net = if ("Network=host" in unit) ",\"NetworkMode\":\"host\"" else ""
        return "[{\"Mounts\":[$m],\"HostConfig\":{\"Devices\":[$d]$net},\"Config\":{\"CreateCommand\":[$create]}}]"
    }

    @Test
    fun theUnitDeclaresExactlyWhatCreateDeclares() {
        val s = spec(
            home = HomeSharing.READ_WRITE, display = true, audio = true, gpu = IntegratedGpu.DRI_AND_NVIDIA_CDI,
            folders = listOf(SharedFolder("/data/src", "/src")), network = IntegratedNetwork.HOST,
        )
        val found = integratedResidualAuthority(inspectFor(lines(s)), "/home/u", "/run/user/1000").map { it.name }.toSet()
        assertEquals(declaredShares(s).toSet(), found)
        assertEquals(setOf(SHARED_HOST_KERNEL), integratedResidualAuthority(inspectFor(lines(spec())), "/home/u", "/run/user/1000"))
    }

    @Test
    fun renderingWithoutInstallChangesNothing() {
        val store = UnitStore()
        val ran = mutableListOf<List<String>>()
        val reply = quadletForSpec(spec(), session, config, install = false, store = store, run = { ran += it; ProviderOutput(0, "") })
        assertTrue(reply is QuadletReply.Rendered && store.files.isEmpty() && ran.isEmpty())
    }

    @Test
    fun installWritesTheUnitOnceAndReloadsTheUserManagerWithoutStartingIt() {
        val store = UnitStore()
        val ran = mutableListOf<List<String>>()
        val reply = quadletForSpec(spec(), session, config, install = true, store = store, run = { ran += it; ProviderOutput(0, "") }) as QuadletReply.Installed
        assertEquals("/home/u/.config/containers/systemd/dev-box.container", reply.unitPath)
        assertEquals(listOf(listOf("/usr/bin/systemctl", "--user", "daemon-reload")), ran)
        assertEquals("systemctl --user start dev-box.service", reply.startCommand)
        assertTrue(ran.none { it.contains("start") || it.contains("enable") })
        // The same spec again is a no-op write.
        assertTrue(quadletForSpec(spec(), session, config, install = true, store = store, run = { ProviderOutput(0, "") }) is QuadletReply.Installed)
        assertEquals(1, store.files.size)
    }

    @Test
    fun aDifferentExistingUnitIsNeverOverwritten() {
        val store = UnitStore(mutableMapOf(Path.of("/home/u/.config/containers/systemd/dev-box.container") to "[Container]\nImage=mine\n"))
        val ran = mutableListOf<List<String>>()
        val reply = quadletForSpec(spec(), session, config, install = true, store = store, run = { ran += it; ProviderOutput(0, "") })
        assertTrue(reply is QuadletReply.Refused && ran.isEmpty())
        assertEquals("[Container]\nImage=mine\n", store.files.values.single())
    }

    @Test
    fun writeAndReloadFailuresAreRefusedNotThrown() {
        assertTrue(quadletForSpec(spec(), session, config, true, UnitStore(failWith = IOException("read-only")), { ProviderOutput(0, "") }) is QuadletReply.Refused)
        assertTrue(quadletForSpec(spec(), session, config, true, UnitStore(), { ProviderOutput(1, "") }) is QuadletReply.Refused)
        assertTrue(quadletForSpec(spec(), session, config, true, UnitStore(), { throw IOException("no systemctl") }) is QuadletReply.Refused)
    }

    @Test
    fun hostFacilitiesAreCheckedBeforeAnythingIsWritten() {
        val store = UnitStore()
        val reply = quadletForSpec(spec(gpu = IntegratedGpu.NVIDIA_CDI), session, config, true, store, { ProviderOutput(0, "") }) { listOf("NVIDIA_CDI: No CDI spec") }
        assertEquals(listOf("NVIDIA_CDI: No CDI spec"), (reply as QuadletReply.Refused).reasons)
        assertTrue(store.files.isEmpty())
    }

    @Test
    fun adoptEnrollsOnlyAContainerCarryingTheIntegratedLabel() {
        val enrolled = mutableListOf<Compartment>()
        val ok = adoptIntegratedContainer("dev-box", "box", { ProviderOutput(0, "$id integrated\n") }) { enrolled += it; null }
        assertTrue(ok is IntegratedCreateReply.Created)
        assertEquals(CompartmentBackend.INTEGRATED_CONTAINER, enrolled.single().runtime.backend)
        assertEquals(id, enrolled.single().runtime.instanceId)

        val foreign = adoptIntegratedContainer("db", "db", { ProviderOutput(0, "$id \n") }) { enrolled += it; null }
        assertTrue(foreign is IntegratedCreateReply.Refused)
        assertEquals(1, enrolled.size)
    }

    @Test
    fun adoptReportsMissingContainersBadOutputAndEnrollmentFailure() {
        assertTrue(adoptIntegratedContainer("dev-box", "box", { ProviderOutput(125, "") }) { null } is IntegratedCreateReply.Failed)
        assertTrue(adoptIntegratedContainer("dev-box", "box", { ProviderOutput(0, "garbage") }) { null } is IntegratedCreateReply.Failed)
        assertTrue(adoptIntegratedContainer("dev-box", "box", { throw IOException("no podman") }) { null } is IntegratedCreateReply.Failed)
        assertTrue(adoptIntegratedContainer("dev-box", "box", { ProviderOutput(0, "$id integrated") }) { "already enrolled" } is IntegratedCreateReply.Failed)
        assertTrue(adoptIntegratedContainer("dev-box", "Bad ID", { ProviderOutput(0, "$id integrated") }) { null } is IntegratedCreateReply.Refused)
    }
}
