package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.ResourceBackgroundPolicy
import dev.droidtop.shared.containers.engine.ResourcePolicyError
import dev.droidtop.shared.containers.engine.ResourcePolicyReason
import dev.droidtop.shared.containers.engine.ResourcePolicyReply
import dev.droidtop.shared.containers.engine.ResourcePolicyScenario
import dev.droidtop.shared.containers.engine.ResourcePressure
import dev.droidtop.shared.containers.engine.ResourceRecommendation
import dev.droidtop.shared.containers.engine.ResourceVisibility
import dev.droidtop.shared.containers.engine.ResourceWorkloadKind

internal const val RESOURCE_POLICY_PREVIEW = "resource-policy-preview"

/**
 * Computes policy advice for an explicit scenario. The caller supplies no process, unit,
 * cgroup, or runtime identity, and this function has no provider or mutation access.
 */
internal fun previewResourcePolicy(scenario: ResourcePolicyScenario): ResourcePolicyReply.Preview {
    fun unchanged(reason: ResourcePolicyReason) = ResourcePolicyReply.Preview(scenario, emptyList(), reason)

    // A user-session daemon cannot infer authority over system services. Their workload
    // policy and admission must stay separate even if they never present a window.
    if (scenario.kind == ResourceWorkloadKind.SYSTEM_SERVICE) {
        return unchanged(ResourcePolicyReason.SEPARATE_SERVICE_AUTHORITY_REQUIRED)
    }
    if (scenario.visibility == ResourceVisibility.FOREGROUND) return unchanged(ResourcePolicyReason.FOREGROUND)
    if (scenario.backgroundPolicy == ResourceBackgroundPolicy.KEEP_ACTIVE) {
        return unchanged(ResourcePolicyReason.BACKGROUND_EXEMPTION)
    }
    if (scenario.backgroundPolicy != ResourceBackgroundPolicy.MANAGED) return unchanged(ResourcePolicyReason.NOT_OPTED_IN)
    if (scenario.visibility != ResourceVisibility.HIDDEN) return unchanged(ResourcePolicyReason.VISIBILITY_UNKNOWN)

    // Never conflate memory pressure with CPU pressure: lowering the CPU weight
    // does not free memory, and suspending an execution does not release its RAM.
    // These are recommendations, not controller writes or guest API calls.
    val recommendations = buildList {
        if (scenario.cpuPressure.isElevated()) add(ResourceRecommendation.LOWER_RELATIVE_CPU_WEIGHT)
        if (scenario.memoryPressure.isElevated()) add(ResourceRecommendation.REQUEST_COOPERATIVE_MEMORY_TRIM)
    }
    val reason = when {
        recommendations.isNotEmpty() -> ResourcePolicyReason.BACKGROUND_PRESSURE
        scenario.cpuPressure == ResourcePressure.UNKNOWN || scenario.memoryPressure == ResourcePressure.UNKNOWN -> ResourcePolicyReason.PRESSURE_UNKNOWN
        else -> ResourcePolicyReason.NO_PRESSURE
    }
    return ResourcePolicyReply.Preview(scenario, recommendations, reason)
}

private fun ResourcePressure.isElevated() = this == ResourcePressure.ELEVATED || this == ResourcePressure.CRITICAL

/** Exact token grammar: no identifier, free-form path, numeric budget, or shell command is accepted. */
internal fun parseResourcePolicyScenario(command: String): ResourcePolicyScenario? {
    val args = command.split(' ')
    if (args.size != 6 || args[0] != RESOURCE_POLICY_PREVIEW) return null
    return try {
        ResourcePolicyScenario(
            ResourceWorkloadKind.valueOf(args[1]),
            ResourceVisibility.valueOf(args[2]),
            ResourceBackgroundPolicy.valueOf(args[3]),
            ResourcePressure.valueOf(args[4]),
            ResourcePressure.valueOf(args[5]),
        )
    } catch (_: IllegalArgumentException) {
        null
    }
}

internal fun resourcePolicyCommand(command: String): ResourcePolicyReply =
    parseResourcePolicyScenario(command)?.let(::previewResourcePolicy)
        ?: ResourcePolicyReply.Invalid(ResourcePolicyError.INVALID_SCENARIO)
