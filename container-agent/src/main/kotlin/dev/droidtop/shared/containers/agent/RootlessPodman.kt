package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.CompartmentGuarantee
import dev.droidtop.shared.containers.engine.CompartmentResidualAuthority
import dev.droidtop.shared.containers.engine.ContainerLifecycleReply
import dev.droidtop.shared.containers.engine.EngineRequest
import dev.droidtop.shared.containers.engine.ManagedContainer.Companion.isContainerId
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

internal class RootlessPodman(allowedId: String) : ProcessLifecycleBackend(allowedId, "Podman") {
    init {
        require(isContainerId(allowedId)) { "Configure Podman with a full 64-character lowercase container ID" }
    }

    override fun command(request: EngineRequest.Lifecycle): ProcessBuilder {
        val operation = request.operation
        val args = when (request) {
            is EngineRequest.Inspect -> listOf(
                operation, "--format",
                INSPECT_FORMAT,
            )
            is EngineRequest.Stop -> listOf(operation, "--time", "10")
            is EngineRequest.Start -> listOf(operation)
        }
        return localPodmanCommand(args + listOf("--", allowedId))
    }

    /** Optional cgroup observation must not change the normal lifecycle inspect contract on older providers. */
    fun inspectResourceIdentity(): BackendInspection {
        val request = EngineRequest.Inspect(listOf(allowedId))
        val command = localPodmanCommand(listOf(
            "inspect", "--format", "$INSPECT_FORMAT {{if .State.CgroupPath}}{{.State.CgroupPath}}{{else}}-{{end}}",
            "--", allowedId,
        ))
        var observation: RuntimeObservation? = null
        val reply = executeOperation(request, processBuilder = command) { observation = it }
        return BackendInspection(reply, observation)
    }

    override fun execute(request: EngineRequest.Lifecycle): ContainerLifecycleReply =
        executeOperation(request, confirmsOutput = { request is EngineRequest.Inspect || it == allowedId })

    override fun pause(): ContainerLifecycleReply =
        changePauseState("pause", "pause", "running")

    override fun resume(requirements: Set<CompartmentGuarantee>): ContainerLifecycleReply {
        if (requirements.isNotEmpty()) {
            return ContainerLifecycleReply.Unavailable("Podman cannot verify the required isolation guarantees")
        }
        return changePauseState("resume", "unpause", "paused")
    }

    private fun changePauseState(operation: String, podmanCommand: String, expectedState: String): ContainerLifecycleReply =
        executeRuntimeOperation(
            operation,
            localPodmanCommand(listOf(podmanCommand, "--filter=id=$allowedId", "--filter=status=$expectedState")),
            { ContainerLifecycleReply.Failed("Podman could not $operation the enrolled container. Confirm it is still $expectedState.", it) },
            confirmsOutput = { it == allowedId },
        )

    override fun decodeObservation(output: String): RuntimeObservation? {
        val fields = output.split(' ')
        if (fields.size !in 5..6 || fields[0] != allowedId ||
            !containerStateName.matches(fields[1]) || fields[4] !in setOf("-", "x-")
        ) return null
        val state = fields[1]
        val pid = fields[2].toLongOrNull()
        val startedAt = fields[3].toLongOrNull()
        val active = state == "running" || state == "paused" || (pid != null && pid > 0)
        val executionId = if ((state == "running" || state == "paused") &&
            pid != null && pid > 0 && startedAt != null && startedAt > 0
        ) {
            runningPodmanExecutionId(allowedId, pid, startedAt)
        } else {
            null
        }
        val bindMount = if (fields[4] == "x-") setOf(CompartmentResidualAuthority.HOST_FILESYSTEM_PASSTHROUGH) else emptySet()
        return RuntimeObservation(
            state,
            residualAuthority = if (active) bindMount else emptySet(),
            plannedResidualAuthority = if (active) emptySet() else bindMount,
            executionId = executionId,
            podmanResourceIdentity = if (pid != null && executionId != null) fields.getOrNull(5)
                ?.takeIf { validPodmanCgroupPath(allowedId, it) }
                ?.let { PodmanResourceIdentity(pid, executionId, it) } else null,
        )
    }

    override fun failureReason(request: EngineRequest.Lifecycle): String = when (request) {
        is EngineRequest.Inspect ->
            "Podman could not inspect this container. Check that the configured ID exists in the service user's rootless Podman store"
        else -> "Podman rejected the operation"
    }
}

private const val INSPECT_FORMAT =
    "{{.ID}} {{.State.Status}} {{.State.Pid}} {{.State.StartedAt.UnixNano}} " +
        "{{range .Mounts}}{{if eq .Type \"bind\"}}x{{break}}{{end}}{{end}}-"

private val bootIdPath = Path.of("/proc/sys/kernel/random/boot_id")
private val hex = HexFormat.of()

/** Identify a current provider observation without exposing process identifiers in the reply. */
private fun runningPodmanExecutionId(containerId: String, pid: Long, startedAt: Long): String? {
    val stat: String
    val bootId: String
    try {
        stat = Files.readString(Path.of("/proc", pid.toString(), "stat"))
        bootId = Files.readString(bootIdPath).trim().takeIf(String::isNotEmpty) ?: return null
    } catch (_: IOException) {
        return null
    } catch (_: SecurityException) {
        return null
    }
    // Linux stat fields after the last ')' start with field 3 (state); field 22 is the start tick.
    val fields = stat.substringAfterLast(") ", "").split(' ')
    val state = fields.firstOrNull()?.singleOrNull() ?: return null
    if (state in "ZXx") return null
    val startTicks = fields.getOrNull(19)?.toLongOrNull()?.takeIf { it > 0 } ?: return null
    val evidence = "rootless-podman:$containerId:$bootId:$pid:$startTicks:$startedAt"
    return hex.formatHex(MessageDigest.getInstance("SHA-256").digest(evidence.toByteArray(Charsets.UTF_8)))
}

internal fun localPodmanCommand(arguments: List<String>): ProcessBuilder =
    ProcessBuilder(listOf("/usr/bin/podman", "--remote=false", "container") + arguments).apply {
        environment().remove("CONTAINER_HOST")
        environment().remove("CONTAINER_CONNECTION")
    }
