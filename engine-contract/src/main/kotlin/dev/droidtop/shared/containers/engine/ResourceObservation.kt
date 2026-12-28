package dev.droidtop.shared.containers.engine

import kotlinx.serialization.Serializable

@Serializable
enum class ResourceReadingState { OBSERVED, UNAVAILABLE, UNSUPPORTED }

@Serializable
enum class ResourceReadingReason {
    CGROUP_V2_NOT_MOUNTED,
    CURRENT_CGROUP_NOT_VISIBLE,
    COUNTER_NOT_EXPOSED,
    COUNTER_UNREADABLE,
    MALFORMED_COUNTER,
    MEMBERSHIP_CHANGED,
    EXECUTION_BINDING_UNVERIFIED,
    SYSTEM_AUTHORITY_REQUIRED,
    COMPARTMENT_NOT_VISIBLE,
    BACKEND_NOT_SUPPORTED,
    INVENTORY_CHANGED,
    PROVIDER_BUSY,
}

@Serializable
data class ResourceReading<T>(
    val state: ResourceReadingState,
    val value: T? = null,
    val reason: ResourceReadingReason? = null,
) {
    init {
        require((state == ResourceReadingState.OBSERVED) == (value != null))
        require((state != ResourceReadingState.OBSERVED) == (reason != null))
    }

    companion object {
        fun <T> observed(value: T) = ResourceReading(ResourceReadingState.OBSERVED, value)
        fun <T> unavailable(reason: ResourceReadingReason) = ResourceReading<T>(ResourceReadingState.UNAVAILABLE, reason = reason)
        fun <T> unsupported(reason: ResourceReadingReason) = ResourceReading<T>(ResourceReadingState.UNSUPPORTED, reason = reason)
    }
}

/** Kernel accounting in microseconds; an absent optional field is null, never zero. */
@Serializable
data class ResourceCpuAccounting(
    val usageUsec: Long,
    val userUsec: Long? = null,
    val systemUsec: Long? = null,
    val periods: Long? = null,
    val throttledPeriods: Long? = null,
    val throttledUsec: Long? = null,
)

@Serializable
data class ResourceMemoryEvents(
    val low: Long? = null,
    val high: Long? = null,
    val max: Long? = null,
    val oom: Long? = null,
    val oomKill: Long? = null,
    val oomGroupKill: Long? = null,
)

/** PSI percentages over the kernel's 10, 60 and 300 second windows; total in microseconds. */
@Serializable
data class ResourcePressureSample(val avg10: Double, val avg60: Double, val avg300: Double, val totalUsec: Long)

@Serializable
data class ResourcePressureAccounting(val some: ResourcePressureSample?, val full: ResourcePressureSample?)

@Serializable
enum class ResourceObservationScope { CURRENT_DAEMON_CGROUP_AGGREGATE, ENROLLED_PODMAN_CGROUP_AGGREGATE }

@Serializable
enum class ResourceObservationAuthority { READ_ONLY }

@Serializable
data class ResourceScopeAvailability(
    val kind: ResourceWorkloadKind,
    val state: ResourceReadingState,
    val reason: ResourceReadingReason,
)

/**
 * Observations are not budgets, isolation claims, or controller delegation. This cgroup
 * may include other processes and descendants; it is not per-daemon or per-app accounting.
 */
@Serializable
data class ResourceObservationReport(
    val scope: ResourceObservationScope,
    val authority: ResourceObservationAuthority,
    val cpu: ResourceReading<ResourceCpuAccounting>,
    val memoryEvents: ResourceReading<ResourceMemoryEvents>,
    val memoryCurrentBytes: ResourceReading<Long>,
    val cpuPressure: ResourceReading<ResourcePressureAccounting>,
    val memoryPressure: ResourceReading<ResourcePressureAccounting>,
    val ioPressure: ResourceReading<ResourcePressureAccounting>,
    val workloadScopes: List<ResourceScopeAvailability>,
)


/** Point-in-time, execution-bound observation. No PID, cgroup pathname or action authority crosses IPC. */
@Serializable
sealed interface CompartmentResourceObservationReply {
    @Serializable
    @kotlinx.serialization.SerialName("bound-readings")
    data class BoundReadings(
        val compartmentId: String,
        val executionId: String,
        val report: ResourceObservationReport,
    ) : CompartmentResourceObservationReply

    @Serializable
    @kotlinx.serialization.SerialName("unavailable")
    data class Unavailable(val reason: ResourceReadingReason) : CompartmentResourceObservationReply
}
