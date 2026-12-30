package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.PackageChange
import dev.droidtop.shared.containers.engine.PackageEnvironment
import dev.droidtop.shared.containers.engine.PackageOperationReply
import dev.droidtop.shared.containers.engine.PackageOperationState
import dev.droidtop.shared.containers.engine.PackageOperationStatus
import dev.droidtop.shared.containers.engine.PackagePlan
import dev.droidtop.shared.containers.engine.PackagePlanReply
import dev.droidtop.shared.containers.engine.PackageRefusal
import dev.droidtop.shared.containers.engine.PackageRequest
import dev.droidtop.shared.containers.engine.PackageScope
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/** Produced only by an authenticated ingress, not decoded from a package request. */
internal data class PackageCaller(val principal: String, val session: String) {
    init {
        require(listOf(principal, session).all { it.length in 1..128 && it.isNotBlank() && it.none(Char::isISOControl) })
    }
}
internal enum class PackagePhase { PREVIEW, EXECUTE, STATUS, CANCEL }

internal fun interface PackageAuthorizer {
    fun allowed(caller: PackageCaller, request: PackageRequest, phase: PackagePhase): Boolean
}

/** A local, bounded confirmation verifier consumes a pre-issued proof for this exact caller and full plan. No interactive prompt or external I/O. */
internal fun interface PackageConfirmationBroker {
    fun consume(caller: PackageCaller, plan: PackagePlan, proof: String): Boolean
}

/** A trusted registry supplies an exact scope lease; a missing provider must return null, not a fallback. */
internal fun interface PackageProviderRegistry {
    fun resolve(caller: PackageCaller, scope: PackageScope): PackageProviderLease?
}

internal data class ProviderPackagePlan(val request: PackageRequest, val token: String, val changes: List<PackageChange>)
internal enum class ProviderPackageResult { SUCCEEDED, REFUSED, FAILED, CANCELED, UNKNOWN }

/**
 * Provider-side contract. Preview is nonmutating. Execute must accept the exact
 * provider-issued token + revision atomically under its binding lease and call
 * admission immediately before admitting the transaction. A false admission,
 * changed runtime/activation/revision, or unsupported action is a refusal,
 * never an alternate provider. CANCELED means verified cancellation; throwing
 * or losing contact after acceptance leaves the outcome unknown.
 *
 * There is deliberately no arbitrary executable, command line, DBus target,
 * path, URL, or privilege handle on this interface.
 */
internal interface PackageProviderLease : AutoCloseable {
    val scope: PackageScope
    val bindingRevision: String
    fun stillCurrent(): Boolean
    fun preview(request: PackageRequest, deadlineNanos: Long): ProviderPackagePlan?
    fun execute(
        plan: ProviderPackagePlan,
        deadlineNanos: Long,
        cancellationRequested: () -> Boolean,
        admission: () -> Boolean,
        progress: (Int) -> Unit,
    ): ProviderPackageResult
}

/**
 * Bounded in-process package transaction state machine. Not a production socket
 * handler: the existing same-UID daemon boundary does not prove host/guest
 * caller class and no real scoped package registry/confirmation broker exists.
 * On restart, in-flight transactions require provider-side reconciliation.
 */
internal class PackageTransactionCoordinator(
    private val authority: PackageAuthorizer,
    private val confirmation: PackageConfirmationBroker,
    private val registry: PackageProviderRegistry,
    // Stable, pre-provisioned daemon-private directory, never selected by a client.
    private val reservationDirectory: Path,
    private val planTtlMillis: Long = 60_000,
    private val previewTimeoutMillis: Long = 10_000,
    private val operationTimeoutMillis: Long = 120_000,
    private val statusRetentionMillis: Long = 300_000,
    private val maxPlans: Int = 32,
    private val maxOperations: Int = 64,
) : AutoCloseable {
    init {
        require(planTtlMillis in 1..300_000 && previewTimeoutMillis in 1..30_000)
        require(operationTimeoutMillis in 1..300_000 && statusRetentionMillis in 1..3_600_000)
        require(maxPlans in 1..64 && maxOperations in 1..128)
    }

    private val executor = ThreadPoolExecutor(
        2, 2, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(4),
        { task -> Thread(task, "package-provider").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy(),
    )
    private val timers = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "package-deadline").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    private val lock = Any()
    private val plans = mutableMapOf<String, PlanRecord>()
    private val operations = mutableMapOf<String, Operation>()
    private var closed = false

    private data class PlanRecord(
        val caller: PackageCaller,
        val preview: PackagePlan,
        val providerPlan: ProviderPackagePlan,
        val bindingRevision: String,
        val expiresAt: Long,
    )

    private data class BoundPreview(val plan: ProviderPackagePlan, val bindingRevision: String)

    private class Operation(
        val id: String,
        val record: PlanRecord,
        val deadline: Long,
    ) {
        var marker: Path? = null
        var state = PackageOperationState.QUEUED
        var progress: Int? = null
        var finishedAt: Long? = null
        val cancellation = AtomicBoolean(false)
        var worker: Future<*>? = null
        var timer: ScheduledFuture<*>? = null
        fun status() = PackageOperationStatus(id, record.preview.request, state, progress)
    }

    private fun now() = System.nanoTime()
    private fun millis(value: Long) = TimeUnit.MILLISECONDS.toNanos(value)
    private fun expired(deadline: Long) = now() - deadline >= 0
    private fun allowed(caller: PackageCaller, request: PackageRequest, phase: PackagePhase): Boolean =
        try { authority.allowed(caller, request, phase) } catch (_: RuntimeException) { false }

    private fun prune() {
        plans.entries.removeIf { expired(it.value.expiresAt) }
        operations.entries.removeIf { (_, operation) ->
            operation.state != PackageOperationState.OUTCOME_UNKNOWN &&
                (operation.finishedAt?.let { expired(it + millis(statusRetentionMillis)) } ?: false)
        }
    }

    /** Unknown operations retain their scope reservation; never retry by losing a status record. */
    private data class Reservation(val kind: String, val environment: String, val provider: String, val installation: String)

    /**
     * The exact execution scope includes activation and runtime identity. The
     * exclusion reservation is deliberately broader: reactivation/rebinding of
     * the same logical environment and installation cannot evade an unresolved
     * operation on its retained state.
     */
    private fun reservation(scope: PackageScope): Reservation {
        val (kind, id) = when (val environment = scope.environment) {
            is PackageEnvironment.Compartment -> "compartment" to environment.id
            is PackageEnvironment.Local -> "local" to environment.environmentId
        }
        return Reservation(kind, id, scope.providerId, scope.installationId)
    }

    private fun marker(scope: PackageScope): Path {
        val key = reservation(scope)
        // Control characters are forbidden in every component, including NUL.
        val bytes = listOf(key.kind, key.environment, key.provider, key.installation)
            .joinToString("\u0000").toByteArray()
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return reservationDirectory.resolve("v1-" + java.util.HexFormat.of().formatHex(digest))
    }

    private fun syncDirectory() {
        FileChannel.open(reservationDirectory, StandardOpenOption.READ).use { it.force(true) }
    }

    // Exclusive creation also closes the race between two coordinator processes.
    // Even a zero-length or damaged marker blocks reuse. Never adopt an existing file.
    private fun reserve(operation: Operation): Boolean = try {
        val path = marker(operation.record.preview.request.target.scope)
        FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { channel ->
            val buffer = java.nio.ByteBuffer.wrap(operation.id.toByteArray())
            while (buffer.hasRemaining()) channel.write(buffer)
            channel.force(true)
        }
        syncDirectory()
        operation.marker = path
        true
    } catch (_: Exception) {
        false
    }

    private fun scopeRefusal(scope: PackageScope): PackageRefusal? = when {
        operations.values.any { reservation(it.record.preview.request.target.scope) == reservation(scope) &&
            it.state == PackageOperationState.OUTCOME_UNKNOWN } -> PackageRefusal.SCOPE_NEEDS_RECONCILIATION
        operations.values.any { reservation(it.record.preview.request.target.scope) == reservation(scope) &&
            it.finishedAt == null } -> PackageRefusal.BUSY
        !Files.isDirectory(reservationDirectory, LinkOption.NOFOLLOW_LINKS) -> PackageRefusal.SCOPE_UNAVAILABLE
        !Files.notExists(marker(scope), LinkOption.NOFOLLOW_LINKS) -> PackageRefusal.SCOPE_NEEDS_RECONCILIATION
        else -> null
    }

    fun prepare(caller: PackageCaller, request: PackageRequest): PackagePlanReply {
        fun refused(reason: PackageRefusal) = PackagePlanReply.Refused(reason)
        if (!allowed(caller, request, PackagePhase.PREVIEW)) return refused(PackageRefusal.NOT_AUTHORIZED)
        synchronized(lock) {
            prune()
            if (closed) return refused(PackageRefusal.CLOSED)
            if (plans.size >= maxPlans) return refused(PackageRefusal.LIMIT_REACHED)
            scopeRefusal(request.target.scope)?.let { return refused(it) }
        }
        val deadline = now() + millis(previewTimeoutMillis)
        val future = try {
            executor.submit<BoundPreview?> {
                if (expired(deadline) || !allowed(caller, request, PackagePhase.PREVIEW)) return@submit null
                registry.resolve(caller, request.target.scope)?.use { lease ->
                    if (lease.scope != request.target.scope || !lease.stillCurrent()) return@use null
                    val bindingRevision = lease.bindingRevision
                    if (bindingRevision.length !in 1..256 || bindingRevision.isBlank() ||
                        bindingRevision.any(Char::isISOControl)
                    ) return@use null
                    val preview = lease.preview(request, deadline) ?: return@use null
                    if (!lease.stillCurrent() || lease.bindingRevision != bindingRevision || expired(deadline)) null
                    else BoundPreview(preview, bindingRevision)
                }
            }
        } catch (_: RejectedExecutionException) {
            return refused(PackageRefusal.BUSY)
        }
        val boundPreview = try {
            future.get(previewTimeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            future.cancel(true)
            return refused(PackageRefusal.TIMEOUT)
        } catch (_: InterruptedException) {
            future.cancel(true)
            Thread.currentThread().interrupt()
            return refused(PackageRefusal.PROVIDER_REFUSED)
        } catch (_: ExecutionException) {
            return refused(PackageRefusal.PROVIDER_REFUSED)
        } ?: return refused(PackageRefusal.SCOPE_UNAVAILABLE)
        if (!allowed(caller, request, PackagePhase.PREVIEW)) return refused(PackageRefusal.NOT_AUTHORIZED)
        // Validate provider output, including all dependency changes; no cross-installation effects.
        val providerPlan = boundPreview.plan
        if (providerPlan.changes.size !in 1..32) return refused(PackageRefusal.INVALID_PLAN)
        val changes = Collections.unmodifiableList(ArrayList(providerPlan.changes))
        if (providerPlan.request != request || providerPlan.token.length !in 1..256 ||
            providerPlan.token.isBlank() || providerPlan.token.any(Char::isISOControl) ||
            changes.size !in 1..32 ||
            changes.any { it.target.scope != request.target.scope } ||
            changes.map(PackageChange::target).distinct().size != changes.size ||
            changes.none { it.target == request.target && it.action == request.action }
        ) return refused(PackageRefusal.INVALID_PLAN)
        val frozen = providerPlan.copy(changes = changes)
        val preview = PackagePlan(UUID.randomUUID().toString(), request, changes, planTtlMillis, requiresConfirmation = true)
        synchronized(lock) {
            prune()
            if (closed) return refused(PackageRefusal.CLOSED)
            if (plans.size >= maxPlans) return refused(PackageRefusal.LIMIT_REACHED)
            scopeRefusal(request.target.scope)?.let { return refused(it) }
            plans[preview.id] = PlanRecord(caller, preview, frozen, boundPreview.bindingRevision, now() + millis(planTtlMillis))
        }
        return PackagePlanReply.Ready(preview)
    }

    fun start(caller: PackageCaller, planId: String, proof: String): PackageOperationReply {
        fun refused(reason: PackageRefusal) = PackageOperationReply.Refused(reason)
        val record = synchronized(lock) {
            prune()
            if (closed) return refused(PackageRefusal.CLOSED)
            val entry = plans[planId]?.takeIf { it.caller == caller } ?: return refused(PackageRefusal.EXPIRED_OR_UNKNOWN)
            // Single owner attempt consumes the plan, even if confirmation subsequently fails.
            plans.remove(planId)
            entry
        }
        if (!allowed(caller, record.preview.request, PackagePhase.EXECUTE)) return refused(PackageRefusal.NOT_AUTHORIZED)
        if (proof.length !in 1..512 || proof.isBlank() || proof.any(Char::isISOControl) ||
            !try { confirmation.consume(caller, record.preview, proof) } catch (_: RuntimeException) { false }
        ) return refused(PackageRefusal.CONFIRMATION_REQUIRED)
        if (expired(record.expiresAt)) return refused(PackageRefusal.EXPIRED_OR_UNKNOWN)
        val operation = Operation(
            UUID.randomUUID().toString(), record,
            now() + millis(operationTimeoutMillis),
        )
        synchronized(lock) {
            prune()
            if (closed) return refused(PackageRefusal.CLOSED)
            if (operations.size >= maxOperations) return refused(PackageRefusal.LIMIT_REACHED)
            scopeRefusal(record.preview.request.target.scope)?.let { return refused(it) }
            operations[operation.id] = operation
            try {
                operation.timer = timers.schedule(
                    { timeout(operation) }, maxOf(0L, operation.deadline - now()), TimeUnit.NANOSECONDS,
                )
                operation.worker = executor.submit { run(operation) }
            } catch (_: RejectedExecutionException) {
                operations.remove(operation.id)
                operation.timer?.cancel(false)
                return refused(PackageRefusal.BUSY)
            }
            return PackageOperationReply.Status(operation.status())
        }
    }

    private fun run(operation: Operation) {
        val record = operation.record
        val caller = record.caller
        val request = record.preview.request
        fun mayAdmit(): Boolean =
            !operation.cancellation.get() && !expired(operation.deadline) && !expired(record.expiresAt) &&
                allowed(caller, request, PackagePhase.EXECUTE)
        try {
            if (!mayAdmit()) return finish(operation, PackageOperationState.REFUSED)
            registry.resolve(caller, request.target.scope)?.use { lease ->
                fun admission(): Boolean = mayAdmit() && lease.scope == request.target.scope &&
                    lease.bindingRevision == record.bindingRevision && lease.stillCurrent() && synchronized(lock) { !closed && operation.finishedAt == null }
                if (!admission()) return finish(operation, PackageOperationState.REFUSED)
                synchronized(lock) {
                    if (operation.state != PackageOperationState.QUEUED) return
                    if (!reserve(operation)) return finish(operation, PackageOperationState.REFUSED)
                    operation.state = PackageOperationState.RUNNING
                }
                if (!admission()) return finish(operation, PackageOperationState.REFUSED)
                val admitted = AtomicBoolean(false)
                val result = lease.execute(
                    record.providerPlan, operation.deadline, operation.cancellation::get,
                    { admission().also { if (it) admitted.set(true) } },
                ) { percent ->
                    synchronized(lock) {
                        if (admitted.get() && operation.finishedAt == null && percent in 0..100 &&
                            percent >= (operation.progress ?: 0)
                        ) operation.progress = percent
                    }
                }
                finish(operation, when (result) {
                    ProviderPackageResult.SUCCEEDED -> if (admitted.get()) PackageOperationState.SUCCEEDED else PackageOperationState.OUTCOME_UNKNOWN
                    ProviderPackageResult.REFUSED -> PackageOperationState.REFUSED
                    ProviderPackageResult.FAILED -> PackageOperationState.FAILED
                    ProviderPackageResult.CANCELED -> PackageOperationState.CANCELED
                    ProviderPackageResult.UNKNOWN -> PackageOperationState.OUTCOME_UNKNOWN
                })
            } ?: finish(operation, PackageOperationState.REFUSED)
        } catch (_: Exception) {
            // Once the provider has potentially begun work, a lost response is not rollback.
            synchronized(lock) {
                finish(operation, if (operation.state == PackageOperationState.QUEUED)
                    PackageOperationState.REFUSED else PackageOperationState.OUTCOME_UNKNOWN)
            }
        }
    }

    private fun finish(operation: Operation, state: PackageOperationState) = synchronized(lock) {
        if (operation.finishedAt != null) return@synchronized
        // Only the first definitive completion may release our own reservation.
        // Timeout, shutdown and lost responses leave it for trusted reconciliation.
        operation.state = try {
            if (state != PackageOperationState.OUTCOME_UNKNOWN) operation.marker?.let {
                Files.delete(it)
                syncDirectory()
            }
            state
        } catch (_: Exception) {
            PackageOperationState.OUTCOME_UNKNOWN
        }
        operation.finishedAt = now()
        operation.timer?.cancel(false)
    }

    private fun timeout(operation: Operation) = synchronized(lock) {
        if (operation.finishedAt != null) return@synchronized
        operation.cancellation.set(true)
        val notStarted = operation.state == PackageOperationState.QUEUED
        finish(operation, if (notStarted) PackageOperationState.REFUSED else PackageOperationState.OUTCOME_UNKNOWN)
        operation.worker?.cancel(true)
    }

    fun status(caller: PackageCaller, id: String): PackageOperationReply {
        val operation = synchronized(lock) {
            prune()
            operations[id]?.takeIf { it.record.caller == caller }
        } ?: return PackageOperationReply.Refused(PackageRefusal.EXPIRED_OR_UNKNOWN)
        if (!allowed(caller, operation.record.preview.request, PackagePhase.STATUS)) {
            return PackageOperationReply.Refused(PackageRefusal.NOT_AUTHORIZED)
        }
        return synchronized(lock) { PackageOperationReply.Status(operation.status()) }
    }

    fun cancel(caller: PackageCaller, id: String): PackageOperationReply {
        val operation = synchronized(lock) {
            prune()
            operations[id]?.takeIf { it.record.caller == caller }
        } ?: return PackageOperationReply.Refused(PackageRefusal.EXPIRED_OR_UNKNOWN)
        if (!allowed(caller, operation.record.preview.request, PackagePhase.CANCEL)) {
            return PackageOperationReply.Refused(PackageRefusal.NOT_AUTHORIZED)
        }
        return synchronized(lock) {
            if (operation.finishedAt == null) {
                operation.cancellation.set(true)
                if (operation.state == PackageOperationState.QUEUED) {
                    finish(operation, PackageOperationState.CANCELED)
                    operation.worker?.cancel(false)
                } else {
                    operation.state = PackageOperationState.CANCEL_REQUESTED
                }
            }
            PackageOperationReply.Status(operation.status())
        }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            plans.clear()
            operations.values.forEach { timeout(it) }
        }
        executor.shutdownNow()
        timers.shutdownNow()
    }
}
