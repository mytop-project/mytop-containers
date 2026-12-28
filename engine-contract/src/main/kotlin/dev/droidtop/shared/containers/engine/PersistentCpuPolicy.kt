package dev.droidtop.shared.containers.engine

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** A persistent workload configuration, not a transient visibility policy or CPU quota. */
@Serializable
data class CpuShareReading(val configuredShares: Int, val cgroupWeight: Int)

@Serializable
enum class CpuChangePersistence { PERSISTS_ACROSS_RESTART }

@Serializable
enum class PersistentCpuReason {
    INVALID_REQUEST, COMPARTMENT_NOT_VISIBLE, BACKEND_NOT_SUPPORTED, PROVIDER_BUSY,
    EXECUTION_UNVERIFIED, ALREADY_CONFIGURED, PLAN_EXPIRED_OR_USED, APPROVAL_MISMATCH,
    ENROLLMENT_CHANGED, BASELINE_CHANGED, PROVIDER_UPDATE_UNCONFIRMED, READBACK_UNCONFIRMED,
}

@Serializable
sealed interface PersistentCpuReply {
    @Serializable
    @SerialName("plan")
    data class Plan(
        val approvalToken: String,
        val approvalId: String,
        val compartmentId: String,
        val runtime: CompartmentRuntime,
        val executionId: String,
        val before: CpuShareReading,
        val requestedShares: Int,
        val persistence: CpuChangePersistence = CpuChangePersistence.PERSISTS_ACROSS_RESTART,
        val expiresInSeconds: Int,
    ) : PersistentCpuReply

    @Serializable
    @SerialName("applied")
    data class Applied(
        val approvalId: String,
        val compartmentId: String,
        val runtime: CompartmentRuntime,
        val executionId: String,
        val before: CpuShareReading,
        val after: CpuShareReading,
        val persistence: CpuChangePersistence = CpuChangePersistence.PERSISTS_ACROSS_RESTART,
    ) : PersistentCpuReply

    @Serializable
    @SerialName("rejected")
    data class Rejected(val reason: PersistentCpuReason) : PersistentCpuReply

    /** A persistent configuration change may have happened; inspect before deciding on another request. */
    @Serializable
    @SerialName("unknown")
    data class Unknown(
        val approvalId: String,
        val reason: PersistentCpuReason,
        val compartmentId: String,
        val runtime: CompartmentRuntime,
        val executionIdAtApproval: String,
        val requestedShares: Int,
        val persistence: CpuChangePersistence = CpuChangePersistence.PERSISTS_ACROSS_RESTART,
    ) : PersistentCpuReply
}
