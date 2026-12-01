package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.ContainerLifecycleReply
import dev.droidtop.shared.containers.engine.EngineRequest

internal val containerStateName = Regex("[a-z][a-z-]{0,31}")

/** Lifecycle operations for the one container configured by the service owner. */
internal interface ManagedContainerBackend {
    val allowedId: String

    /** Reject requests outside the backend's configured container scope. */
    fun execute(request: EngineRequest.Lifecycle): ContainerLifecycleReply
}
