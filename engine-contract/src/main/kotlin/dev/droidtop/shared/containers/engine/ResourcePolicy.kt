package dev.droidtop.shared.containers.engine

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Resource management is separate from the trust and isolation model of a workload. */
@Serializable
enum class ResourceWorkloadKind { NATIVE_PROCESS, CONTAINER, VIRTUAL_MACHINE, SYSTEM_SERVICE }

/** A visibility hint, not evidence that an execution is idle or safe to stop. */
@Serializable
enum class ResourceVisibility { FOREGROUND, HIDDEN, UNKNOWN }

/** Explicit, hypothetical background policy for the preview; it grants no management authority. */
@Serializable
enum class ResourceBackgroundPolicy { UNMANAGED, MANAGED, KEEP_ACTIVE }

@Serializable
enum class ResourcePressure { NORMAL, ELEVATED, CRITICAL, UNKNOWN }

@Serializable
data class ResourcePolicyScenario(
    val kind: ResourceWorkloadKind,
    val visibility: ResourceVisibility,
    val backgroundPolicy: ResourceBackgroundPolicy,
    val cpuPressure: ResourcePressure,
    val memoryPressure: ResourcePressure,
)

/** Advice only: neither operation is currently dispatched to an execution provider. */
@Serializable
enum class ResourceRecommendation { LOWER_RELATIVE_CPU_WEIGHT, REQUEST_COOPERATIVE_MEMORY_TRIM }

@Serializable
enum class ResourcePolicyReason {
    SEPARATE_SERVICE_AUTHORITY_REQUIRED,
    FOREGROUND,
    BACKGROUND_EXEMPTION,
    NOT_OPTED_IN,
    VISIBILITY_UNKNOWN,
    PRESSURE_UNKNOWN,
    NO_PRESSURE,
    BACKGROUND_PRESSURE,
}

@Serializable
enum class ResourcePolicyMode { PREVIEW_ONLY }

@Serializable
sealed interface ResourcePolicyReply {
    @Serializable
    @SerialName("preview")
    data class Preview(
        val scenario: ResourcePolicyScenario,
        val recommendations: List<ResourceRecommendation>,
        val reason: ResourcePolicyReason,
        val mode: ResourcePolicyMode = ResourcePolicyMode.PREVIEW_ONLY,
    ) : ResourcePolicyReply

    @Serializable
    @SerialName("invalid")
    data class Invalid(val code: ResourcePolicyError) : ResourcePolicyReply
}

@Serializable
enum class ResourcePolicyError { INVALID_SCENARIO }
