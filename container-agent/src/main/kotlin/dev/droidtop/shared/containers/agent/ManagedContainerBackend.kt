package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.CompartmentGuarantee
import dev.droidtop.shared.containers.engine.ContainerLifecycleReply
import dev.droidtop.shared.containers.engine.EngineRequest

internal data class BackendInspection(
    val reply: ContainerLifecycleReply,
    val observation: RuntimeObservation?,
)

internal val containerStateName = Regex("[a-z][a-z-]{0,31}")

/** Lifecycle operations for a single enrolled runtime instance. */
internal interface ManagedContainerBackend : AutoCloseable {
    val allowedId: String

    /** Reject requests outside the backend's configured runtime scope. */
    fun execute(request: EngineRequest.Lifecycle): ContainerLifecycleReply

    /** Pause a running workload without leaving its scoped provider. */
    fun pause(): ContainerLifecycleReply

    /** Native desktop recovery for the scoped runtime. */
    fun resume(requirements: Set<CompartmentGuarantee>): ContainerLifecycleReply

    fun inspectRuntime(): BackendInspection

    fun hasRunningHelper(): Boolean

    override fun close() = Unit
}
