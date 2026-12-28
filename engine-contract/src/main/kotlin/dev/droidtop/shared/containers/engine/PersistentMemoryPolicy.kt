package dev.droidtop.shared.containers.engine

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Keep the already-established resource persistence wire enum compatible. */
typealias ResourceChangePersistence = CpuChangePersistence

/** Finite provider configuration and independently observed limits of both the scope and its init subgroup. */
@Serializable
data class MemoryLimitConfiguration(
    val configuredMemoryBytes: Long,
    val configuredTotalMemoryAndSwapBytes: Long,
    val scopeMemoryMaxBytes: Long,
    val scopeSwapMaxBytes: Long,
    val initMemoryMaxBytes: Long,
    val initSwapMaxBytes: Long,
)

@Serializable
data class MemoryLimitReading(
    val configuration: MemoryLimitConfiguration,
    val memoryCurrentBytes: Long,
    val swapCurrentBytes: Long,
)

@Serializable
data class MemoryIncreaseTarget(
    val memoryBytes: Long,
    val totalMemoryAndSwapBytes: Long,
    val preservedSwapOnlyBytes: Long,
)

@Serializable
enum class PersistentMemoryReason {
    INVALID_REQUEST, COMPARTMENT_NOT_VISIBLE, BACKEND_NOT_SUPPORTED, PROVIDER_BUSY,
    EXECUTION_OR_FINITE_LIMITS_UNVERIFIED, ALREADY_CONFIGURED, REDUCTION_NOT_SUPPORTED, BELOW_CURRENT_USAGE,
    PLAN_EXPIRED_OR_USED, APPROVAL_MISMATCH, ENROLLMENT_CHANGED, BASELINE_CHANGED,
    PROVIDER_UPDATE_UNCONFIRMED, READBACK_UNCONFIRMED,
}

@Serializable
sealed interface PersistentMemoryReply {
    @Serializable
    @SerialName("plan")
    data class Plan(
        val approvalToken: String,
        val approvalId: String,
        val compartmentId: String,
        val runtime: CompartmentRuntime,
        val executionId: String,
        val before: MemoryLimitReading,
        val requestedMiB: Int,
        val target: MemoryIncreaseTarget,
        val persistence: ResourceChangePersistence = ResourceChangePersistence.PERSISTS_ACROSS_RESTART,
        val expiresInSeconds: Int,
    ) : PersistentMemoryReply

    @Serializable
    @SerialName("applied")
    data class Applied(
        val approvalId: String,
        val compartmentId: String,
        val runtime: CompartmentRuntime,
        val executionId: String,
        val before: MemoryLimitReading,
        val after: MemoryLimitReading,
        val persistence: ResourceChangePersistence = ResourceChangePersistence.PERSISTS_ACROSS_RESTART,
    ) : PersistentMemoryReply

    @Serializable
    @SerialName("rejected")
    data class Rejected(val reason: PersistentMemoryReason) : PersistentMemoryReply

    @Serializable
    @SerialName("unknown")
    data class Unknown(
        val approvalId: String,
        val reason: PersistentMemoryReason,
        val compartmentId: String,
        val runtime: CompartmentRuntime,
        val executionIdAtApproval: String,
        val target: MemoryIncreaseTarget,
        val persistence: ResourceChangePersistence = ResourceChangePersistence.PERSISTS_ACROSS_RESTART,
    ) : PersistentMemoryReply
}
