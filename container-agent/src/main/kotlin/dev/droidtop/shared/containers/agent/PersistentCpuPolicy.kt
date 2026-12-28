package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.Compartment
import dev.droidtop.shared.containers.engine.CompartmentBackend
import dev.droidtop.shared.containers.engine.CpuShareReading
import dev.droidtop.shared.containers.engine.PersistentCpuReason
import dev.droidtop.shared.containers.engine.PersistentCpuReply

internal const val CPU_PLAN = "compartment-cpu-plan"
internal const val CPU_APPLY = "compartment-cpu-apply"
internal const val PERSISTENT_CPU_CONFIRMATION = "CONFIRM_PERSISTENT_CPU_SHARES"
internal val supportedCpuShares = setOf(128, 256, 512, 1024, 2048, 4096)

internal data class CpuResourceEvidence(val identity: PodmanResourceIdentity, val reading: CpuShareReading, val current: () -> Boolean)

internal interface PersistentCpuProvider {
    fun <T> withCpuOperation(busy: () -> T, operation: () -> T): T
    fun readCpuEvidence(): CpuResourceEvidence?
    fun updatePersistentCpuShares(shares: Int): Boolean
}

internal data class CpuRequest(val id: String, val shares: Int, val token: String? = null)

internal fun parseCpuRequest(command: String): CpuRequest? {
    val args = command.split(' ')
    if (args.size !in setOf(3, 5) || !Regex("[a-z][a-z0-9-]{0,63}").matches(args[1])) return null
    val shares = args[2].toIntOrNull()?.takeIf { it in supportedCpuShares && it.toString() == args[2] } ?: return null
    return when {
        args[0] == CPU_PLAN && args.size == 3 -> CpuRequest(args[1], shares)
        args[0] == CPU_APPLY && args.size == 5 &&
            Regex("[a-f0-9]{32}").matches(args[3]) && args[4] == PERSISTENT_CPU_CONFIRMATION -> CpuRequest(args[1], shares, args[3])
        else -> null
    }
}

/** Only explicit owner-authorized persistence requests; preview recommendations never enter this controller. */
internal class PersistentCpuPlans(now: () -> Long = System::nanoTime) {
    private data class Record(
        val plan: PersistentCpuReply.Plan,
        val snapshot: InventorySnapshot,
        val provider: PersistentCpuProvider,
        val evidence: CpuResourceEvidence,
    )
    private val plans = PersistentApprovalStore<Record>(now)
    private fun reject(reason: PersistentCpuReason) = PersistentCpuReply.Rejected(reason)
    private fun effectiveShares(reading: CpuShareReading): Int = if (reading.configuredShares == 0) 1024 else reading.configuredShares
    private fun valid(evidence: CpuResourceEvidence, compartment: Compartment): Boolean =
        evidence.identity.pid > 0 && Regex("[a-f0-9]{64}").matches(evidence.identity.executionId) &&
            validPodmanCgroupPath(compartment.runtime.instanceId, evidence.identity.cgroupPath) &&
            (evidence.reading.configuredShares == 0 || evidence.reading.configuredShares in 2..262144) &&
            evidence.reading.cgroupWeight in 1..10000 && evidence.current()

    fun plan(
        compartment: Compartment, snapshot: InventorySnapshot, provider: PersistentCpuProvider,
        requested: Int, stillEnrolled: () -> Boolean,
    ): PersistentCpuReply = provider.withCpuOperation({ reject(PersistentCpuReason.PROVIDER_BUSY) }) {
        if (requested !in supportedCpuShares) return@withCpuOperation reject(PersistentCpuReason.INVALID_REQUEST)
        if (compartment.runtime.backend != CompartmentBackend.ROOTLESS_PODMAN) return@withCpuOperation reject(PersistentCpuReason.BACKEND_NOT_SUPPORTED)
        if (!stillEnrolled()) return@withCpuOperation reject(PersistentCpuReason.ENROLLMENT_CHANGED)
        val evidence = runCatching { provider.readCpuEvidence() }.getOrNull()
            ?: return@withCpuOperation reject(PersistentCpuReason.EXECUTION_UNVERIFIED)
        if (!valid(evidence, compartment)) return@withCpuOperation reject(PersistentCpuReason.EXECUTION_UNVERIFIED)
        if (effectiveShares(evidence.reading) == requested) return@withCpuOperation reject(PersistentCpuReason.ALREADY_CONFIGURED)
        if (!stillEnrolled()) return@withCpuOperation reject(PersistentCpuReason.ENROLLMENT_CHANGED)
        plans.issue(compartment.runtime) { approval ->
            val reply = PersistentCpuReply.Plan(approval.secret, approval.id, compartment.id, compartment.runtime,
                evidence.identity.executionId, evidence.reading, requested, expiresInSeconds = approval.expiresInSeconds)
            Record(reply, snapshot, provider, evidence)
        }?.plan ?: reject(PersistentCpuReason.PROVIDER_BUSY)
    }

    fun apply(
        compartment: Compartment, snapshot: InventorySnapshot, provider: PersistentCpuProvider,
        request: CpuRequest, stillEnrolled: () -> Boolean,
    ): PersistentCpuReply {
        val token = request.token ?: return reject(PersistentCpuReason.APPROVAL_MISMATCH)
        val entry = plans.consume(token) ?: return reject(PersistentCpuReason.PLAN_EXPIRED_OR_USED)
        val record = entry.payload
        val plan = record.plan
        if (request.id != plan.compartmentId || request.shares != plan.requestedShares ||
            compartment.id != plan.compartmentId || compartment.runtime != plan.runtime) {
            return reject(PersistentCpuReason.APPROVAL_MISMATCH)
        }
        if (snapshot !== record.snapshot || provider !== record.provider || !stillEnrolled()) return reject(PersistentCpuReason.ENROLLMENT_CHANGED)
        return provider.withCpuOperation({ reject(PersistentCpuReason.PROVIDER_BUSY) }) {
            if (!stillEnrolled()) return@withCpuOperation reject(PersistentCpuReason.ENROLLMENT_CHANGED)
            val current = runCatching { provider.readCpuEvidence() }.getOrNull()
                ?: return@withCpuOperation reject(PersistentCpuReason.EXECUTION_UNVERIFIED)
            if (!valid(current, compartment) || current.identity != record.evidence.identity || !record.evidence.current()) {
                return@withCpuOperation reject(PersistentCpuReason.EXECUTION_UNVERIFIED)
            }
            if (current.reading != plan.before) return@withCpuOperation reject(PersistentCpuReason.BASELINE_CHANGED)
            if (plans.expired(entry)) return@withCpuOperation reject(PersistentCpuReason.PLAN_EXPIRED_OR_USED)
            if (!current.current()) return@withCpuOperation reject(PersistentCpuReason.EXECUTION_UNVERIFIED)
            if (!stillEnrolled()) return@withCpuOperation reject(PersistentCpuReason.ENROLLMENT_CHANGED)

            // This is a persistent full-container-ID operation, not a provider execution CAS.
            // Once issued, every error is UNKNOWN: the change could already have happened.
            fun unknown(reason: PersistentCpuReason) = PersistentCpuReply.Unknown(plan.approvalId, reason, compartment.id, compartment.runtime, plan.executionId, plan.requestedShares)
            if (!runCatching { provider.updatePersistentCpuShares(plan.requestedShares) }.getOrDefault(false)) {
                return@withCpuOperation unknown(PersistentCpuReason.PROVIDER_UPDATE_UNCONFIRMED)
            }
            val after = runCatching { provider.readCpuEvidence() }.getOrNull()
                ?: return@withCpuOperation unknown(PersistentCpuReason.READBACK_UNCONFIRMED)
            if (!stillEnrolled() || !valid(after, compartment) || after.identity != current.identity || !current.current() ||
                after.reading.configuredShares != plan.requestedShares) {
                return@withCpuOperation unknown(PersistentCpuReason.READBACK_UNCONFIRMED)
            }
            val expectedDirection = plan.requestedShares.compareTo(effectiveShares(plan.before))
            if (after.reading.cgroupWeight.compareTo(plan.before.cgroupWeight) != expectedDirection) {
                return@withCpuOperation unknown(PersistentCpuReason.READBACK_UNCONFIRMED)
            }
            if (!stillEnrolled() || !after.current()) return@withCpuOperation unknown(PersistentCpuReason.READBACK_UNCONFIRMED)
            PersistentCpuReply.Applied(plan.approvalId, compartment.id, compartment.runtime, current.identity.executionId, plan.before, after.reading)
        }
    }
}
