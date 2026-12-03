package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.CompartmentGuarantee
import dev.droidtop.shared.containers.engine.CompartmentResidualAuthority
import dev.droidtop.shared.containers.engine.CompartmentResidualAuthority.*
import dev.droidtop.shared.containers.engine.ContainerLifecycleReply
import dev.droidtop.shared.containers.engine.EngineRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class IntegratedContainerTest {
    private val home = "/home/u"
    private val runtime = "/run/user/1000"
    private val id = "e".repeat(64)

    private fun inspect(
        mounts: List<Pair<String, String>> = emptyList(),
        devices: List<String> = emptyList(),
        host: String = "",
        create: List<String> = emptyList(),
    ): String {
        val m = mounts.joinToString(",") { """{"Type":"${it.first}","Source":"${it.second}","Destination":"/x"}""" }
        val d = devices.joinToString(",") { """{"PathOnHost":"$it","PathInContainer":"$it"}""" }
        val c = create.joinToString(",") { "\"$it\"" }
        return """[{"Mounts":[$m],"HostConfig":{"Devices":[$d]${if (host.isEmpty()) "" else ",$host"}},"Config":{"CreateCommand":[$c]}}]"""
    }

    private fun residual(json: String) = integratedResidualAuthority(json, home, runtime)

    @Test
    fun aPlainContainerSharesOnlyTheKernel() {
        assertEquals(setOf(SHARED_HOST_KERNEL), residual(inspect()))
    }

    @Test
    fun homeBindIsReportedAsSharedHome() {
        val found = residual(inspect(mounts = listOf("bind" to "/home/u")))
        assertTrue(SHARED_HOME_DIRECTORY in found && HOST_FILESYSTEM_PASSTHROUGH in found)
        // A parent of the home directory hands over the same thing.
        assertTrue(SHARED_HOME_DIRECTORY in residual(inspect(mounts = listOf("bind" to "/home"))))
        assertTrue(SHARED_HOME_DIRECTORY in residual(inspect(mounts = listOf("bind" to "/"))))
    }

    @Test
    fun aSubfolderIsPassthroughButNotTheWholeHome() {
        val found = residual(inspect(mounts = listOf("bind" to "/home/u/src")))
        assertTrue(HOST_FILESYSTEM_PASSTHROUGH in found)
        assertFalse(SHARED_HOME_DIRECTORY in found)
    }

    @Test
    fun displayAndAudioSocketsAreNamedIndividually() {
        val found = residual(inspect(mounts = listOf("bind" to "$runtime/wayland-0", "bind" to "$runtime/pipewire-0", "bind" to "/tmp/.X11-unix")))
        assertTrue(SHARED_DISPLAY_SOCKET in found && SHARED_AUDIO_SOCKET in found)
        assertFalse(SHARED_USER_RUNTIME_DIR in found)
        assertTrue(SHARED_AUDIO_SOCKET in residual(inspect(mounts = listOf("bind" to "$runtime/pulse/native"))))
    }

    @Test
    fun bindingTheWholeRuntimeDirectoryExposesSessionAndEngineSockets() {
        val found = residual(inspect(mounts = listOf("bind" to runtime)))
        assertTrue(setOf(SHARED_USER_RUNTIME_DIR, SHARED_DISPLAY_SOCKET, SHARED_AUDIO_SOCKET, CONTAINER_ENGINE_SOCKET).all { it in found })
    }

    @Test
    fun anEngineSocketIsFlaggedWhereverItComesFrom() {
        assertTrue(CONTAINER_ENGINE_SOCKET in residual(inspect(mounts = listOf("bind" to "$runtime/podman/podman.sock"))))
        assertTrue(CONTAINER_ENGINE_SOCKET in residual(inspect(mounts = listOf("bind" to "/var/run/docker.sock"))))
    }

    @Test
    fun volumesAreNotHostPassthrough() {
        assertEquals(setOf(SHARED_HOST_KERNEL), residual(inspect(mounts = listOf("volume" to "/var/lib/containers/vol"))))
    }

    @Test
    fun gpuDevicesAreNamedByKind() {
        val dri = residual(inspect(devices = listOf("/dev/dri/renderD128")))
        assertTrue(HOST_GPU_DRI in dri && HOST_DEVICE_NODES in dri && HOST_GPU_NVIDIA !in dri)
        val nvidia = residual(inspect(devices = listOf("/dev/nvidia0", "/dev/nvidiactl")))
        assertTrue(HOST_GPU_NVIDIA in nvidia)
        assertEquals(setOf(SHARED_HOST_KERNEL, HOST_DEVICE_NODES), residual(inspect(devices = listOf("/dev/fuse"))))
    }

    @Test
    fun nvidiaCdiSurvivesInTheCreateCommand() {
        val found = residual(inspect(create = listOf("podman", "create", "--device", "nvidia.com/gpu=all", "img")))
        assertTrue(HOST_GPU_NVIDIA in found && HOST_DEVICE_NODES in found)
        assertTrue(HOST_GPU_NVIDIA in residual(inspect(create = listOf("podman", "create", "--device=nvidia.com/gpu=0", "img"))))
        assertTrue(HOST_GPU_NVIDIA in residual(inspect(create = listOf("podman", "run", "--gpus", "all", "img"))))
        assertTrue(HOST_GPU_DRI in residual(inspect(create = listOf("podman", "create", "--device=/dev/dri:/dev/dri", "img"))))
    }

    @Test
    fun privilegedHostNamespacesAndRelaxedConfinementAreReported() {
        val priv = residual(inspect(host = """"Privileged":true"""))
        assertTrue(PRIVILEGED_CONTAINER in priv)
        val ns = residual(inspect(host = """"NetworkMode":"host","PidMode":"host""""))
        assertTrue(HOST_NAMESPACES in ns)
        val sec = residual(inspect(host = """"SecurityOpt":["label=disable"]"""))
        assertTrue(RELAXED_CONFINEMENT in sec)
        assertTrue(RELAXED_CONFINEMENT in residual(inspect(host = """"SecurityOpt":["seccomp=unconfined"]""")))
        assertTrue(RELAXED_CONFINEMENT in residual(inspect(host = """"CapAdd":["CAP_SYS_ADMIN"]""")))
        assertEquals(setOf(SHARED_HOST_KERNEL), residual(inspect(host = """"NetworkMode":"pasta","Privileged":false""")))
    }

    @Test
    fun aDistroboxStyleSetupAddsUpToTheWholeStory() {
        val found = residual(
            inspect(
                mounts = listOf("bind" to "/home/u", "bind" to runtime, "bind" to "/tmp/.X11-unix"),
                devices = listOf("/dev/dri"),
                host = """"NetworkMode":"host","PidMode":"host","Privileged":true,"SecurityOpt":["label=disable"]""",
                create = listOf("podman", "create", "--device", "nvidia.com/gpu=all", "img"),
            ),
        )
        val expected = setOf(
            SHARED_HOST_KERNEL, SHARED_HOME_DIRECTORY, HOST_FILESYSTEM_PASSTHROUGH, SHARED_USER_RUNTIME_DIR, SHARED_DISPLAY_SOCKET,
            SHARED_AUDIO_SOCKET, CONTAINER_ENGINE_SOCKET, HOST_DEVICE_NODES, HOST_GPU_DRI, HOST_GPU_NVIDIA, HOST_NAMESPACES,
            PRIVILEGED_CONTAINER, RELAXED_CONFINEMENT,
        )
        assertEquals(expected, found)
    }

    @Test
    fun unexpectedShapesAreRejectedNotGuessed() {
        assertThrows(RuntimeException::class.java) { residual("12") }
        assertThrows(RuntimeException::class.java) { residual("not json") }
    }

    private class FakeInner(private val observation: RuntimeObservation?) : ManagedContainerBackend {
        override val allowedId = "e".repeat(64)
        val resumed = mutableListOf<Set<CompartmentGuarantee>>()
        override fun execute(request: EngineRequest.Lifecycle): ContainerLifecycleReply = ContainerLifecycleReply.Completed(request.operation, allowedId, "running")
        override fun pause() = ContainerLifecycleReply.Completed("pause", allowedId, "paused")
        override fun resume(requirements: Set<CompartmentGuarantee>): ContainerLifecycleReply {
            resumed += requirements
            return ContainerLifecycleReply.Completed("resume", allowedId, "running")
        }
        override fun inspectRuntime() = BackendInspection(ContainerLifecycleReply.Completed("inspect", allowedId, observation?.state), observation)
        override fun hasRunningHelper() = false
    }

    private fun container(observation: RuntimeObservation?, config: String?) =
        IntegratedContainer(id, FakeInner(observation), { config }, home, runtime)

    @Test
    fun runningObservationReportsSharedAuthorityAsEffectiveAndNeverAGuarantee() {
        val shared = inspect(mounts = listOf("bind" to "/home/u"), devices = listOf("/dev/dri/renderD128"))
        val observation = container(RuntimeObservation("running"), shared).inspectRuntime().observation!!
        assertTrue(SHARED_HOME_DIRECTORY in observation.residualAuthority && HOST_GPU_DRI in observation.residualAuthority)
        assertTrue(observation.effectiveGuarantees.isEmpty() && observation.plannedGuarantees.isEmpty())
        assertTrue(SHARED_HOME_DIRECTORY in observation.plannedResidualAuthority)
    }

    @Test
    fun aStoppedContainerReportsItsPlanOnly() {
        val shared = inspect(mounts = listOf("bind" to "/home/u"))
        val observation = container(RuntimeObservation("exited"), shared).inspectRuntime().observation!!
        assertTrue(observation.residualAuthority.isEmpty())
        assertTrue(SHARED_HOME_DIRECTORY in observation.plannedResidualAuthority)
    }

    @Test
    fun anUnreadableConfigurationIsReportedAsUnverifiedNotAsClean() {
        val observation = container(RuntimeObservation("running"), null).inspectRuntime().observation!!
        assertTrue(HOST_INTEGRATION_UNVERIFIED in observation.residualAuthority)
        assertTrue(SHARED_HOST_KERNEL in observation.residualAuthority)
        val garbage = container(RuntimeObservation("running"), "not json").inspectRuntime().observation!!
        assertTrue(HOST_INTEGRATION_UNVERIFIED in garbage.residualAuthority)
    }

    @Test
    fun noObservationPassesThrough() {
        assertEquals(null, container(null, inspect()).inspectRuntime().observation)
    }

    @Test
    fun aRequiredGuaranteeIsRefusedAndNoneIsPassedOn() {
        val inner = FakeInner(null)
        val c = IntegratedContainer(id, inner, { null }, home, runtime)
        val refused = c.resume(setOf(CompartmentGuarantee.SEPARATE_KERNEL))
        assertTrue(refused is ContainerLifecycleReply.Unavailable)
        assertTrue(inner.resumed.isEmpty())
        assertTrue(c.resume(emptySet()) is ContainerLifecycleReply.Completed)
        assertEquals(1, inner.resumed.size)
        assertEquals(id, c.allowedId)
    }

    @Test
    fun theProviderKindIsNotAnAliasOfPlainPodman() {
        assertFalse(CompartmentResidualAuthority.entries.isEmpty())
        assertTrue(dev.droidtop.shared.containers.engine.CompartmentBackend.INTEGRATED_CONTAINER.isPodmanFamily)
    }
}
