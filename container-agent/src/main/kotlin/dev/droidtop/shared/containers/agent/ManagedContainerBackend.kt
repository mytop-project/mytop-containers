package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.CompartmentGuarantee
import dev.droidtop.shared.containers.engine.ContainerLifecycleReply
import dev.droidtop.shared.containers.engine.EngineRequest

internal data class BackendInspection(
    val reply: ContainerLifecycleReply,
    val effectiveGuarantees: Set<CompartmentGuarantee> = emptySet(),
    val plannedGuarantees: Set<CompartmentGuarantee> = emptySet(),
)

internal val containerStateName = Regex("[a-z][a-z-]{0,31}")

/** Lifecycle operations for a single enrolled runtime instance. */
internal interface ManagedContainerBackend {
    val allowedId: String

    /** Reject requests outside the backend's configured runtime scope. */
    fun execute(request: EngineRequest.Lifecycle): ContainerLifecycleReply

    fun inspectRuntime(): BackendInspection
}
