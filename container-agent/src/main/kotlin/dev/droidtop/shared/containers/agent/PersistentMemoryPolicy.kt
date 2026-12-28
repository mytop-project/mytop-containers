package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.Compartment
import dev.droidtop.shared.containers.engine.CompartmentBackend
import dev.droidtop.shared.containers.engine.MemoryIncreaseTarget
import dev.droidtop.shared.containers.engine.MemoryLimitReading
import dev.droidtop.shared.containers.engine.PersistentMemoryReason
import dev.droidtop.shared.containers.engine.PersistentMemoryReply

internal const val MEMORY_PLAN = "compartment-memory-plan"
internal const val MEMORY_APPLY = "compartment-memory-apply"
internal const val PERSISTENT_MEMORY_CONFIRMATION = "CONFIRM_PERSISTENT_MEMORY_INCREASE"
internal val supportedMemoryMiB = 64..65536
private const val MIB = 1024L * 1024

internal data class MemoryResourceEvidence(val identity: PodmanResourceIdentity, val reading: MemoryLimitReading, val current: () -> Boolean)
internal data class MemoryRequest(val id: String, val memoryMiB: Int, val token: String? = null)

internal interface PersistentMemoryProvider {
    fun <T> withMemoryOperation(busy: () -> T, operation: () -> T): T
    fun readMemoryEvidence(): MemoryResourceEvidence?
    fun increasePersistentMemory(target: MemoryIncreaseTarget): Boolean
}

internal fun parseMemoryRequest(command: String): MemoryRequest? {
    val args = command.split(' ')
    if (args.size !in setOf(3,5) || !Regex("[a-z][a-z0-9-]{0,63}").matches(args[1])) return null
    val memory = args[2].toIntOrNull()?.takeIf { it in supportedMemoryMiB && it.toString() == args[2] } ?: return null
    return when {
        args[0] == MEMORY_PLAN && args.size == 3 -> MemoryRequest(args[1], memory)
        args[0] == MEMORY_APPLY && args.size == 5 &&
            Regex("[a-f0-9]{32}").matches(args[3]) && args[4] == PERSISTENT_MEMORY_CONFIRMATION -> MemoryRequest(args[1], memory, args[3])
        else -> null
    }
}

/** Only the qualified positive finite swap shape; do not guess defaults or unlimited semantics. */
internal fun finiteMemoryConfiguration(reading: MemoryLimitReading): Boolean {
    val config = reading.configuration
    return config.configuredMemoryBytes > 0 && config.configuredTotalMemoryAndSwapBytes > config.configuredMemoryBytes &&
        config.scopeMemoryMaxBytes == config.configuredMemoryBytes &&
        config.scopeSwapMaxBytes == config.configuredTotalMemoryAndSwapBytes - config.configuredMemoryBytes &&
        config.initMemoryMaxBytes == config.scopeMemoryMaxBytes && config.initSwapMaxBytes == config.scopeSwapMaxBytes &&
        reading.memoryCurrentBytes >= 0 && reading.swapCurrentBytes in 0..config.scopeSwapMaxBytes
}

internal fun memoryIncreaseTarget(reading: MemoryLimitReading, requestedMiB: Int): MemoryIncreaseTarget? {
    if (requestedMiB !in supportedMemoryMiB || !finiteMemoryConfiguration(reading)) return null
    val requested = requestedMiB * MIB
    val config = reading.configuration
    // Never impose or lower a hard limit on an active workload. A sampling margin is not an OOM guarantee.
    if (requested <= config.configuredMemoryBytes || requested <= reading.memoryCurrentBytes) return null
    val combined = runCatching { Math.addExact(requested, config.scopeSwapMaxBytes) }.getOrNull() ?: return null
    return MemoryIncreaseTarget(requested, combined, config.scopeSwapMaxBytes)
}

internal class PersistentMemoryPlans(now: () -> Long = System::nanoTime) {
    private data class Record(
        val plan: PersistentMemoryReply.Plan,
        val snapshot: InventorySnapshot,
        val provider: PersistentMemoryProvider,
        val evidence: MemoryResourceEvidence,
    )
    private val plans = PersistentApprovalStore<Record>(now)
    private fun reject(reason: PersistentMemoryReason) = PersistentMemoryReply.Rejected(reason)

    private fun valid(evidence: MemoryResourceEvidence, compartment: Compartment): Boolean =
        evidence.identity.pid > 0 && Regex("[a-f0-9]{64}").matches(evidence.identity.executionId) &&
            validPodmanCgroupPath(compartment.runtime.instanceId, evidence.identity.cgroupPath) &&
            finiteMemoryConfiguration(evidence.reading) && evidence.current()

    fun plan(
        compartment: Compartment, snapshot: InventorySnapshot, provider: PersistentMemoryProvider,
        requestedMiB: Int, stillEnrolled: () -> Boolean,
    ): PersistentMemoryReply = provider.withMemoryOperation({ reject(PersistentMemoryReason.PROVIDER_BUSY) }) {
        if (requestedMiB !in supportedMemoryMiB) return@withMemoryOperation reject(PersistentMemoryReason.INVALID_REQUEST)
        if (compartment.runtime.backend != CompartmentBackend.ROOTLESS_PODMAN) return@withMemoryOperation reject(PersistentMemoryReason.BACKEND_NOT_SUPPORTED)
        if (!stillEnrolled()) return@withMemoryOperation reject(PersistentMemoryReason.ENROLLMENT_CHANGED)
        val evidence = runCatching { provider.readMemoryEvidence() }.getOrNull()
            ?: return@withMemoryOperation reject(PersistentMemoryReason.EXECUTION_OR_FINITE_LIMITS_UNVERIFIED)
        if (!valid(evidence, compartment)) return@withMemoryOperation reject(PersistentMemoryReason.EXECUTION_OR_FINITE_LIMITS_UNVERIFIED)
        val requested = requestedMiB * MIB
        if (requested == evidence.reading.configuration.configuredMemoryBytes) return@withMemoryOperation reject(PersistentMemoryReason.ALREADY_CONFIGURED)
        if (requested <= evidence.reading.memoryCurrentBytes) return@withMemoryOperation reject(PersistentMemoryReason.BELOW_CURRENT_USAGE)
        if (requested < evidence.reading.configuration.configuredMemoryBytes) return@withMemoryOperation reject(PersistentMemoryReason.REDUCTION_NOT_SUPPORTED)
        val target = memoryIncreaseTarget(evidence.reading, requestedMiB)
            ?: return@withMemoryOperation reject(PersistentMemoryReason.EXECUTION_OR_FINITE_LIMITS_UNVERIFIED)
        if (!stillEnrolled()) return@withMemoryOperation reject(PersistentMemoryReason.ENROLLMENT_CHANGED)
        plans.issue(compartment.runtime) { approval ->
            val plan = PersistentMemoryReply.Plan(approval.secret, approval.id, compartment.id, compartment.runtime,
                evidence.identity.executionId, evidence.reading, requestedMiB, target, expiresInSeconds = approval.expiresInSeconds)
            Record(plan, snapshot, provider, evidence)
        }?.plan ?: reject(PersistentMemoryReason.PROVIDER_BUSY)
    }

    fun apply(
        compartment: Compartment, snapshot: InventorySnapshot, provider: PersistentMemoryProvider,
        request: MemoryRequest, stillEnrolled: () -> Boolean,
    ): PersistentMemoryReply {
        val token = request.token ?: return reject(PersistentMemoryReason.APPROVAL_MISMATCH)
        val entry = plans.consume(token) ?: return reject(PersistentMemoryReason.PLAN_EXPIRED_OR_USED)
        val record = entry.payload
        val plan = record.plan
        if (request.id != plan.compartmentId || request.memoryMiB != plan.requestedMiB ||
            compartment.id != plan.compartmentId || compartment.runtime != plan.runtime) return reject(PersistentMemoryReason.APPROVAL_MISMATCH)
        if (snapshot !== record.snapshot || provider !== record.provider || !stillEnrolled()) return reject(PersistentMemoryReason.ENROLLMENT_CHANGED)
        return provider.withMemoryOperation({ reject(PersistentMemoryReason.PROVIDER_BUSY) }) {
            if (!stillEnrolled()) return@withMemoryOperation reject(PersistentMemoryReason.ENROLLMENT_CHANGED)
            val current = runCatching { provider.readMemoryEvidence() }.getOrNull()
                ?: return@withMemoryOperation reject(PersistentMemoryReason.EXECUTION_OR_FINITE_LIMITS_UNVERIFIED)
            if (!valid(current, compartment) || current.identity != record.evidence.identity || !record.evidence.current()) {
                return@withMemoryOperation reject(PersistentMemoryReason.EXECUTION_OR_FINITE_LIMITS_UNVERIFIED)
            }
            // Usage is dynamic; only the configuration and current execution are exact preconditions.
            if (current.reading.configuration != plan.before.configuration) return@withMemoryOperation reject(PersistentMemoryReason.BASELINE_CHANGED)
            if (plan.target.memoryBytes <= current.reading.memoryCurrentBytes) return@withMemoryOperation reject(PersistentMemoryReason.BELOW_CURRENT_USAGE)
            if (memoryIncreaseTarget(current.reading, request.memoryMiB) != plan.target) return@withMemoryOperation reject(PersistentMemoryReason.BASELINE_CHANGED)
            if (plans.expired(entry)) return@withMemoryOperation reject(PersistentMemoryReason.PLAN_EXPIRED_OR_USED)
            if (!current.current()) return@withMemoryOperation reject(PersistentMemoryReason.EXECUTION_OR_FINITE_LIMITS_UNVERIFIED)
            if (!stillEnrolled()) return@withMemoryOperation reject(PersistentMemoryReason.ENROLLMENT_CHANGED)

            // This approves persistent full-ID configuration, not execution-only CAS. Never retry or rollback after issue.
            fun unknown(reason: PersistentMemoryReason) =
                PersistentMemoryReply.Unknown(plan.approvalId, reason, compartment.id, compartment.runtime, plan.executionId, plan.target)
            if (!runCatching { provider.increasePersistentMemory(plan.target) }.getOrDefault(false)) {
                return@withMemoryOperation unknown(PersistentMemoryReason.PROVIDER_UPDATE_UNCONFIRMED)
            }
            val after = runCatching { provider.readMemoryEvidence() }.getOrNull()
                ?: return@withMemoryOperation unknown(PersistentMemoryReason.READBACK_UNCONFIRMED)
            val config = after.reading.configuration
            if (!valid(after, compartment) || after.identity != current.identity || !current.current() ||
                config.configuredMemoryBytes != plan.target.memoryBytes ||
                config.configuredTotalMemoryAndSwapBytes != plan.target.totalMemoryAndSwapBytes ||
                config.scopeSwapMaxBytes != plan.target.preservedSwapOnlyBytes ||
                after.reading.memoryCurrentBytes > plan.target.memoryBytes ||
                !stillEnrolled() || !after.current()) {
                return@withMemoryOperation unknown(PersistentMemoryReason.READBACK_UNCONFIRMED)
            }
            PersistentMemoryReply.Applied(plan.approvalId, compartment.id, compartment.runtime, current.identity.executionId, current.reading, after.reading)
        }
    }
}
