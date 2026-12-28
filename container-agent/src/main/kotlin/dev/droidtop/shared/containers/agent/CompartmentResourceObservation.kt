package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.Compartment
import dev.droidtop.shared.containers.engine.CompartmentBackend
import dev.droidtop.shared.containers.engine.CompartmentResourceObservationReply
import dev.droidtop.shared.containers.engine.ContainerLifecycleReply
import dev.droidtop.shared.containers.engine.ResourceObservationScope
import dev.droidtop.shared.containers.engine.ResourceReadingReason

internal const val COMPARTMENT_RESOURCE_OBSERVATIONS = "compartment-resource-observations"

/** Private provider observation, never serialized. */
internal data class PodmanResourceIdentity(val pid: Long, val executionId: String, val cgroupPath: String)

internal fun resourceCompartmentId(command: String): String? {
    val arguments = command.split(' ')
    return arguments.getOrNull(1)?.takeIf {
        arguments.size == 2 && arguments[0] == COMPARTMENT_RESOURCE_OBSERVATIONS &&
            Regex("[a-z][a-z0-9-]{0,63}").matches(it)
    }
}

/** Test seam carries only verified internal provider/kernel observations; IPC cannot construct these values. */
internal fun observeCompartmentResources(
    compartment: Compartment,
    inspect: () -> BackendInspection,
    stillEnrolled: () -> Boolean,
    bind: (String, PodmanResourceIdentity) -> CurrentCgroup = ::bindPodmanCgroup,
): CompartmentResourceObservationReply {
    fun missing(reason: ResourceReadingReason) = CompartmentResourceObservationReply.Unavailable(reason)
    if (compartment.runtime.backend != CompartmentBackend.ROOTLESS_PODMAN) return missing(ResourceReadingReason.BACKEND_NOT_SUPPORTED)
    if (!stillEnrolled()) return missing(ResourceReadingReason.INVENTORY_CHANGED)
    val id = compartment.runtime.instanceId
    fun identity(): PodmanResourceIdentity? {
        val inspection = inspect()
        val evidence = inspection.observation ?: return null
        val bound = evidence.podmanResourceIdentity ?: return null
        return bound.takeIf {
            inspection.reply is ContainerLifecycleReply.Completed &&
                evidence.state in setOf("running", "paused") && bound.pid > 0 &&
                evidence.executionId == bound.executionId &&
                Regex("[a-f0-9]{64}").matches(bound.executionId) &&
                validPodmanCgroupPath(id, bound.cgroupPath)
        }
    }
    val initial = identity() ?: return missing(ResourceReadingReason.EXECUTION_BINDING_UNVERIFIED)
    if (!stillEnrolled()) return missing(ResourceReadingReason.INVENTORY_CHANGED)
    val cgroup = bind(id, initial)
    if (cgroup is CurrentCgroup.Missing) return missing(cgroup.reason)
    cgroup as CurrentCgroup.Bound
    val report = collectResourceObservations(cgroup, ResourceObservationScope.ENROLLED_PODMAN_CGROUP_AGGREGATE)
    if (report.cpu.reason == ResourceReadingReason.MEMBERSHIP_CHANGED) return missing(ResourceReadingReason.MEMBERSHIP_CHANGED)
    // Same provider generation, cgroup and inventory must remain bound after the entire counter batch.
    if (!stillEnrolled()) return missing(ResourceReadingReason.INVENTORY_CHANGED)
    if (identity() != initial) return missing(ResourceReadingReason.EXECUTION_BINDING_UNVERIFIED)
    if (!cgroup.reader.stillCurrent()) return missing(ResourceReadingReason.MEMBERSHIP_CHANGED)
    if (!stillEnrolled()) return missing(ResourceReadingReason.INVENTORY_CHANGED)
    return CompartmentResourceObservationReply.BoundReadings(compartment.id, initial.executionId, report)
}
