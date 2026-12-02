package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.EngineRequest
import dev.droidtop.shared.containers.engine.ManagedContainer.Companion.isContainerId

internal class RootlessPodman(allowedId: String) : ProcessLifecycleBackend(allowedId, "Podman") {
    init {
        require(isContainerId(allowedId)) { "Configure Podman with a full 64-character lowercase container ID" }
    }

    override fun command(request: EngineRequest.Lifecycle): ProcessBuilder {
        val operation = request.operation
        val args = when (request) {
            is EngineRequest.Inspect -> listOf(operation, "--format", "{{.State.Status}}")
            is EngineRequest.Stop -> listOf(operation, "--time", "10")
            is EngineRequest.Start -> listOf(operation)
        }
        return ProcessBuilder(listOf("/usr/bin/podman", "--remote=false", "container") + args + listOf("--", allowedId))
            .apply {
                environment().remove("CONTAINER_HOST")
                environment().remove("CONTAINER_CONNECTION")
            }
    }

    override fun inspectState(output: String): String? = output.takeIf(containerStateName::matches)

    override fun failureReason(request: EngineRequest.Lifecycle): String = when (request) {
        is EngineRequest.Inspect ->
            "Podman could not inspect this container. Check that the configured ID exists in the service user's rootless Podman store"
        else -> "Podman rejected the operation"
    }
}
