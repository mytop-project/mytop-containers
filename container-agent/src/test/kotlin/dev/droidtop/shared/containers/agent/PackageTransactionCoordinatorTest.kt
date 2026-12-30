package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class PackageTransactionCoordinatorTest {
    @get:org.junit.Rule val temporary = org.junit.rules.TemporaryFolder()
    private val alice = PackageCaller("synthetic-user", "session-a")
    private val otherSession = PackageCaller("synthetic-user", "session-b")
    private fun scope(name: String, hex: Char = 'a') = PackageScope(
        PackageEnvironment.Compartment(
            name, CompartmentRuntime(CompartmentBackend.ROOTLESS_PODMAN, hex.toString().repeat(64)), "activation-1",
        ),
        "fixture-package", "provider-" + name, "installation-" + name,
    )
    private fun request(scope: PackageScope = scope("box-a"), action: PackageAction = PackageAction.REMOVE) =
        PackageRequest(PackageTarget(scope, "example.app"), action, "reviewed-revision-1")
    private fun change(request: PackageRequest) = PackageChange(request.target, request.action, PackageDataEffect.PRESERVED)

    private inner class Fixture {
        val resolveCalls = AtomicInteger()
        val previewCalls = AtomicInteger()
        val executeCalls = AtomicInteger()
        val admittedCalls = AtomicInteger()
        val bindingRevision = AtomicReference("binding-1")
        val current = AtomicBoolean(true)
        val policy = AtomicReference<(PackageCaller, PackageRequest, PackagePhase) -> Boolean>({ _, _, _ -> true })
        val resolveScope = AtomicReference<(PackageScope) -> PackageScope>({ it })
        val previewPlan = AtomicReference<(PackageRequest) -> ProviderPackagePlan?>({ req ->
            ProviderPackagePlan(req, "provider-private-plan", listOf(PackageChange(req.target, req.action, PackageDataEffect.PRESERVED)))
        })
        val executePlan = AtomicReference<(ProviderPackagePlan, () -> Boolean, () -> Boolean, (Int) -> Unit) -> ProviderPackageResult>(
            { _, _, admit, progress ->
                if (!admit()) ProviderPackageResult.REFUSED
                else {
                    progress(100)
                    ProviderPackageResult.SUCCEEDED
                }
            },
        )
        val usedProofs = mutableSetOf<String>()

        fun coordinator(
            directory: java.nio.file.Path = temporary.newFolder().toPath(),
            planTtlMillis: Long = 5_000,
            previewTimeoutMillis: Long = 2_000,
            operationTimeoutMillis: Long = 3_000,
            statusRetentionMillis: Long = 5_000,
            maxPlans: Int = 16,
            maxOperations: Int = 16,
        ) = PackageTransactionCoordinator(
            reservationDirectory = directory,
            authority = PackageAuthorizer { caller, req, phase -> policy.get()(caller, req, phase) },
            confirmation = PackageConfirmationBroker { caller, plan, proof ->
                synchronized(usedProofs) {
                    proof == "approval-${caller.session}-${plan.id}" && usedProofs.add(proof)
                }
            },
            registry = PackageProviderRegistry { _, requested ->
                resolveCalls.incrementAndGet()
                val actual = resolveScope.get()(requested)
                val revision = this.bindingRevision.get()
                object : PackageProviderLease {
                    override val scope = actual
                    override val bindingRevision = revision
                    override fun stillCurrent() = current.get() && this@Fixture.bindingRevision.get() == revision
                    override fun preview(request: PackageRequest, deadlineNanos: Long): ProviderPackagePlan? {
                        previewCalls.incrementAndGet()
                        return previewPlan.get()(request)
                    }
                    override fun execute(
                        plan: ProviderPackagePlan,
                        deadlineNanos: Long,
                        cancellationRequested: () -> Boolean,
                        admission: () -> Boolean,
                        progress: (Int) -> Unit,
                    ): ProviderPackageResult {
                        executeCalls.incrementAndGet()
                        return executePlan.get()(plan, cancellationRequested, {
                            admission().also { if (it) admittedCalls.incrementAndGet() }
                        }, progress)
                    }
                    override fun close() = Unit
                }
            },
            planTtlMillis = planTtlMillis,
            previewTimeoutMillis = previewTimeoutMillis,
            operationTimeoutMillis = operationTimeoutMillis,
            statusRetentionMillis = statusRetentionMillis,
            maxPlans = maxPlans,
            maxOperations = maxOperations,
        )
    }

    private fun plan(coordinator: PackageTransactionCoordinator, req: PackageRequest = request(), caller: PackageCaller = alice) =
        (coordinator.prepare(caller, req) as PackagePlanReply.Ready).plan
    private fun proof(p: PackagePlan, caller: PackageCaller = alice) = "approval-${caller.session}-${p.id}"
    private fun start(coordinator: PackageTransactionCoordinator, p: PackagePlan, caller: PackageCaller = alice) =
        (coordinator.start(caller, p.id, proof(p, caller)) as PackageOperationReply.Status).operation.id
    private fun status(coordinator: PackageTransactionCoordinator, id: String) =
        (coordinator.status(alice, id) as PackageOperationReply.Status).operation
    private fun await(coordinator: PackageTransactionCoordinator, id: String, state: PackageOperationState): PackageOperationStatus {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        do {
            val s = status(coordinator, id)
            if (s.state == state) return s
            Thread.sleep(3)
        } while (System.nanoTime() < end)
        fail("Expected $state, observed ${status(coordinator, id).state}")
        error("unreachable")
    }

    @Test fun unauthorizedPreviewNeverResolvesProvider() {
        val f = Fixture()
        f.policy.set { _, _, _ -> false }
        f.coordinator().use { c ->
            assertEquals(PackagePlanReply.Refused(PackageRefusal.NOT_AUTHORIZED), c.prepare(alice, request()))
            assertEquals(0, f.resolveCalls.get())
        }
    }

    @Test fun exactEnvironmentProviderInstallationAndActivationMustMatch() {
        val req = request()
        val s = req.target.scope
        val env = s.environment as PackageEnvironment.Compartment
        val mismatches = listOf(
            s.copy(environment = scope("box-b", 'b').environment),
            s.copy(environment = env.copy(runtime = CompartmentRuntime(CompartmentBackend.ROOTLESS_PODMAN, "b".repeat(64)))),
            s.copy(environment = env.copy(activation = "activation-2")),
            s.copy(environment = PackageEnvironment.Local("host-fixture", "not-guest")),
            s.copy(providerId = "other-provider"),
            s.copy(providerInstanceId = "other-provider-instance"),
            s.copy(installationId = "other-installation"),
        )
        mismatches.forEach { wrong ->
            val f = Fixture()
            f.resolveScope.set { wrong }
            f.coordinator().use { c ->
                assertEquals(PackagePlanReply.Refused(PackageRefusal.SCOPE_UNAVAILABLE), c.prepare(alice, req))
                assertEquals(0, f.previewCalls.get())
                assertEquals(0, f.executeCalls.get())
            }
        }
    }

    @Test fun previewRejectsUnreviewedRevisionCrossScopeAndDuplicateEffects() {
        val req = request()
        val change = change(req)
        listOf(
            ProviderPackagePlan(req.copy(reviewedRevision = "other"), "plan", listOf(change)),
            ProviderPackagePlan(req, "plan", listOf(change, change.copy(target = PackageTarget(scope("box-b"), "dependency")))),
            ProviderPackagePlan(req, "plan", listOf(change, change)),
            ProviderPackagePlan(req, "plan", listOf(change.copy(action = PackageAction.INSTALL))),
            ProviderPackagePlan(req, "plan", emptyList()),
            ProviderPackagePlan(req, "plan", (0..32).map { change.copy(target = PackageTarget(req.target.scope, "package-$it")) }),
        ).forEach { bad ->
            val f = Fixture()
            f.previewPlan.set { bad }
            f.coordinator().use { c ->
                assertEquals(PackagePlanReply.Refused(PackageRefusal.INVALID_PLAN), c.prepare(alice, req))
                assertEquals(0, f.executeCalls.get())
            }
        }
    }

    @Test fun installAndRemovalBothRequirePlanBoundSingleUseConfirmation() {
        listOf(PackageAction.INSTALL, PackageAction.REMOVE).forEach { action ->
            val f = Fixture()
            f.coordinator().use { c ->
                val p = plan(c, request(action = action))
                assertTrue(p.requiresConfirmation)
                assertEquals(PackageOperationReply.Refused(PackageRefusal.CONFIRMATION_REQUIRED), c.start(alice, p.id, "yes"))
                assertEquals(PackageOperationReply.Refused(PackageRefusal.EXPIRED_OR_UNKNOWN), c.start(alice, p.id, proof(p)))
                assertEquals(0, f.executeCalls.get())
            }
        }
        val f = Fixture()
        f.coordinator().use { c ->
            val p = plan(c)
            assertEquals(PackageOperationReply.Refused(PackageRefusal.EXPIRED_OR_UNKNOWN), c.start(otherSession, p.id, proof(p, otherSession)))
            val id = start(c, p)
            await(c, id, PackageOperationState.SUCCEEDED)
            assertEquals(1, f.admittedCalls.get())
            assertEquals(PackageOperationReply.Refused(PackageRefusal.EXPIRED_OR_UNKNOWN), c.start(alice, p.id, proof(p)))
            assertEquals(PackageOperationReply.Refused(PackageRefusal.EXPIRED_OR_UNKNOWN), c.status(otherSession, id))
            assertEquals(PackageOperationReply.Refused(PackageRefusal.EXPIRED_OR_UNKNOWN), c.cancel(otherSession, id))
        }
    }

    @Test fun exactProviderPreviewIsImmutableAndUsedForExecution() {
        val f = Fixture()
        val req = request()
        val wanted = listOf(change(req), PackageChange(PackageTarget(req.target.scope, "dependency"), PackageAction.REMOVE, PackageDataEffect.MAY_CHANGE))
        val mutable = wanted.toMutableList()
        f.previewPlan.set { ProviderPackagePlan(it, "provider-private-plan", mutable) }
        f.executePlan.set { providerPlan, _, admission, progress ->
            assertEquals(req, providerPlan.request)
            assertEquals(wanted, providerPlan.changes)
            assertEquals("provider-private-plan", providerPlan.token)
            if (!admission()) return@set ProviderPackageResult.REFUSED
            progress(-1); progress(20); progress(5); progress(101); progress(80)
            ProviderPackageResult.SUCCEEDED
        }
        f.coordinator().use { c ->
            val p = plan(c)
            mutable.clear()
            try {
                (p.changes as MutableList).clear()
                fail("caller modified an issued preview")
            } catch (_: UnsupportedOperationException) { }
            val id = start(c, p)
            assertEquals(80, await(c, id, PackageOperationState.SUCCEEDED).progressPercent)
        }
    }

    @Test fun wirePreviewAndStatusKeepExactRequestWithoutProofOrProviderToken() {
        val f = Fixture()
        val req = request(action = PackageAction.INSTALL)
        f.coordinator().use { c ->
            val p = plan(c, req)
            val wire = Json.encodeToString(PackagePlan.serializer(), p)
            assertTrue(wire.contains("\"requiresConfirmation\":true"))
            assertFalse(wire.contains("provider-private-plan"))
            assertFalse(wire.contains(proof(p)))
            assertEquals(p, Json.decodeFromString(PackagePlan.serializer(), wire))
            val s = await(c, start(c, p), PackageOperationState.SUCCEEDED)
            assertEquals(req, s.request)
            val statusWire = Json.encodeToString(PackageOperationStatus.serializer(), s)
            assertFalse(statusWire.contains("provider-private-plan"))
            assertEquals(s, Json.decodeFromString(PackageOperationStatus.serializer(), statusWire))
        }
    }

    @Test fun providerRebindAndPermissionRevocationBeforeAdmissionDenyMutation() {
        val f = Fixture()
        f.coordinator().use { c ->
            val p = plan(c)
            f.bindingRevision.set("binding-2")
            val id = start(c, p)
            await(c, id, PackageOperationState.REFUSED)
            assertEquals(0, f.executeCalls.get())
        }
        val revoked = Fixture()
        revoked.executePlan.set { _, _, admission, _ ->
            // A trusted provider must invoke guard immediately before admission.
            revoked.policy.set { _, _, phase -> phase != PackagePhase.EXECUTE }
            assertFalse(admission())
            ProviderPackageResult.REFUSED
        }
        revoked.coordinator().use { c ->
            val id = start(c, plan(c))
            await(c, id, PackageOperationState.REFUSED)
            assertEquals(0, revoked.admittedCalls.get())
        }
    }

    @Test fun packageRevisionMustBeAtomicallyRevalidatedByProvider() {
        val f = Fixture()
        val revision = AtomicReference("reviewed-revision-1")
        f.previewPlan.set { request ->
            if (request.reviewedRevision != revision.get()) null
            else ProviderPackagePlan(request, "exact-plan-token", listOf(change(request)))
        }
        f.executePlan.set { providerPlan, _, admission, _ ->
            // Fixture represents the provider's atomic transaction-admission
            // boundary. A changed package revision never crosses it.
            synchronized(revision) {
                if (providerPlan.request.reviewedRevision != revision.get() ||
                    providerPlan.token != "exact-plan-token" || !admission()
                ) ProviderPackageResult.REFUSED else ProviderPackageResult.SUCCEEDED
            }
        }
        f.coordinator().use { c ->
            val p = plan(c)
            revision.set("package-replaced")
            val id = start(c, p)
            await(c, id, PackageOperationState.REFUSED)
            assertEquals(0, f.admittedCalls.get())
        }
    }

    @Test fun providerCannotClaimSuccessWithoutAdmissionAndUnknownLocksScope() {
        val f = Fixture()
        f.executePlan.set { _, _, _, _ -> ProviderPackageResult.SUCCEEDED }
        f.coordinator().use { c ->
            val id = start(c, plan(c))
            await(c, id, PackageOperationState.OUTCOME_UNKNOWN)
            assertEquals(PackagePlanReply.Refused(PackageRefusal.SCOPE_NEEDS_RECONCILIATION), c.prepare(alice, request()))
            val oldScope = request().target.scope
            val replaced = oldScope.copy(
                environment = (oldScope.environment as PackageEnvironment.Compartment).copy(
                    runtime = CompartmentRuntime(CompartmentBackend.ROOTLESS_PODMAN, "b".repeat(64)),
                    activation = "activation-2",
                ),
                providerInstanceId = "restarted-provider",
            )
            assertEquals(PackagePlanReply.Refused(PackageRefusal.SCOPE_NEEDS_RECONCILIATION), c.prepare(alice, request(replaced)))
            assertTrue(c.prepare(alice, request(scope("box-b", 'b'))) is PackagePlanReply.Ready)
        }
    }

    @Test fun cancelRunningRequiresProviderConfirmationAndStatusRemainsOwnerScoped() {
        val f = Fixture()
        val admitted = CountDownLatch(1)
        f.executePlan.set { _, canceled, admit, _ ->
            if (!admit()) return@set ProviderPackageResult.REFUSED
            admitted.countDown()
            while (!canceled()) Thread.sleep(3)
            ProviderPackageResult.CANCELED
        }
        f.coordinator().use { c ->
            val id = start(c, plan(c))
            assertTrue(admitted.await(1, TimeUnit.SECONDS))
            assertEquals(PackageOperationReply.Refused(PackageRefusal.EXPIRED_OR_UNKNOWN), c.cancel(otherSession, id))
            val cancel = c.cancel(alice, id) as PackageOperationReply.Status
            assertTrue(cancel.operation.state in setOf(PackageOperationState.CANCEL_REQUESTED, PackageOperationState.CANCELED))
            await(c, id, PackageOperationState.CANCELED)
            assertEquals(1, f.admittedCalls.get())
        }
    }

    @Test fun timeoutAfterAdmissionIsUnknownEvenIfProviderLaterReportsSuccess() {
        val f = Fixture()
        val admitted = CountDownLatch(1)
        val release = CountDownLatch(1)
        f.executePlan.set { _, _, admit, _ ->
            if (!admit()) return@set ProviderPackageResult.REFUSED
            admitted.countDown()
            // Simulate a provider losing cancellation responsiveness. Never
            // claim rollback just because the worker thread was interrupted.
            while (release.count > 0) {
                try { release.await(10, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { }
            }
            ProviderPackageResult.SUCCEEDED
        }
        try {
            f.coordinator(operationTimeoutMillis = 300, statusRetentionMillis = 10).use { c ->
                val id = start(c, plan(c))
                assertTrue(admitted.await(1, TimeUnit.SECONDS))
                await(c, id, PackageOperationState.OUTCOME_UNKNOWN)
                release.countDown()
                Thread.sleep(25)
                assertEquals(PackageOperationState.OUTCOME_UNKNOWN, status(c, id).state)
                assertEquals(PackagePlanReply.Refused(PackageRefusal.SCOPE_NEEDS_RECONCILIATION), c.prepare(alice, request()))
            }
        } finally { release.countDown() }
    }

    @Test fun queuedCancellationNeverCallsProviderAndActiveScopeIsExclusive() {
        val f = Fixture()
        val twoAdmitted = CountDownLatch(2)
        val release = CountDownLatch(1)
        f.executePlan.set { _, _, admit, _ ->
            if (!admit()) return@set ProviderPackageResult.REFUSED
            twoAdmitted.countDown()
            release.await(2, TimeUnit.SECONDS)
            ProviderPackageResult.SUCCEEDED
        }
        try {
            f.coordinator().use { c ->
                val pA = plan(c)
                val pA2 = plan(c)
                val pB = plan(c, request(scope("box-b", 'b')))
                val pC = plan(c, request(scope("box-c", 'c')))
                val a = start(c, pA)
                val b = start(c, pB)
                assertTrue(twoAdmitted.await(1, TimeUnit.SECONDS))
                assertEquals(PackageOperationReply.Refused(PackageRefusal.BUSY), c.start(alice, pA2.id, proof(pA2)))
                val queued = start(c, pC)
                assertEquals(PackageOperationState.QUEUED, status(c, queued).state)
                assertEquals(PackageOperationState.CANCELED, (c.cancel(alice, queued) as PackageOperationReply.Status).operation.state)
                release.countDown()
                await(c, a, PackageOperationState.SUCCEEDED)
                await(c, b, PackageOperationState.SUCCEEDED)
                assertEquals(2, f.executeCalls.get())
            }
        } finally { release.countDown() }
    }

    @Test fun plansAndRetainedOperationsAreBoundedAndExpiredPlansCannotExecute() {
        val f = Fixture()
        f.coordinator(maxPlans = 1, maxOperations = 1).use { c ->
            val p = plan(c)
            assertEquals(PackagePlanReply.Refused(PackageRefusal.LIMIT_REACHED), c.prepare(alice, request(scope("box-b", 'b'))))
            await(c, start(c, p), PackageOperationState.SUCCEEDED)
            val next = plan(c, request(scope("box-b", 'b')))
            assertEquals(PackageOperationReply.Refused(PackageRefusal.LIMIT_REACHED), c.start(alice, next.id, proof(next)))
        }
        f.coordinator(planTtlMillis = 15).use { c ->
            val p = plan(c)
            Thread.sleep(35)
            assertEquals(PackageOperationReply.Refused(PackageRefusal.EXPIRED_OR_UNKNOWN), c.start(alice, p.id, proof(p)))
        }
    }

    companion object {
        // Child JVM only. Simulate abrupt process loss inside the provider.
        @JvmStatic fun main(args: Array<String>) {
            require(args.size == 2 && args[0] == "synthetic-crash")
            PackageTransactionCoordinatorTest().run {
                val fixture = Fixture()
                fixture.executePlan.set { _, _, admit, _ ->
                    check(admit())
                    Runtime.getRuntime().halt(73)
                    error("unreachable")
                }
                fixture.coordinator(java.nio.file.Path.of(args[1])).use { c ->
                    start(c, plan(c))
                    Thread.sleep(5_000)
                }
            }
        }
    }

    @Test fun abruptProviderExitBlocksReboundScopeButNotOtherInstallations() {
        val directory = temporary.newFolder().toPath()
        // Gradle test workers may expose only their bootstrap jar on java.class.path.
        val classpath = listOf(
            javaClass, PackageTransactionCoordinator::class.java, PackageRequest::class.java,
            Unit::class.java, Json::class.java, kotlinx.serialization.KSerializer::class.java,
            Test::class.java, org.hamcrest.Matcher::class.java,
        ).map { java.io.File(it.protectionDomain.codeSource.location.toURI()).path }
            .distinct().joinToString(java.io.File.pathSeparator)
        val child = ProcessBuilder(
            System.getProperty("java.home") + "/bin/java", "-cp", classpath,
            javaClass.name, "synthetic-crash", directory.toString(),
        ).inheritIO().start()
        try {
            assertTrue(child.waitFor(12, TimeUnit.SECONDS))
            assertEquals(73, child.exitValue())
        } finally {
            if (child.isAlive) child.destroyForcibly()
        }
        val fixture = Fixture()
        fixture.coordinator(directory).use { c ->
            val rebound = scope("box-a", 'b').copy(providerInstanceId = "replacement")
            fixture.policy.set { _, _, _ -> false }
            assertEquals(PackagePlanReply.Refused(PackageRefusal.NOT_AUTHORIZED), c.prepare(alice, request()))
            fixture.policy.set { _, _, _ -> true }
            for (target in listOf(scope("box-a"), rebound)) {
                assertEquals(PackagePlanReply.Refused(PackageRefusal.SCOPE_NEEDS_RECONCILIATION),
                    c.prepare(alice, request(target)))
            }
            assertEquals(0, fixture.resolveCalls.get())
            val id = start(c, plan(c, request(rebound.copy(installationId = "separate"))))
            await(c, id, PackageOperationState.SUCCEEDED)
        }
        val marker = directory.toFile().listFiles()!!.single()
        assertEquals(java.util.UUID.fromString(marker.readText()).toString(), marker.readText())
    }

    @Test fun lostResponsePersistsAndDefinitiveSuccessReleases() {
        val directory = temporary.newFolder().toPath()
        val fixture = Fixture()
        fixture.coordinator(directory).use { c ->
            await(c, start(c, plan(c)), PackageOperationState.SUCCEEDED)
        }
        fixture.executePlan.set { _, _, admit, _ ->
            check(admit())
            throw java.io.IOException("lost response")
        }
        fixture.coordinator(directory).use { c ->
            await(c, start(c, plan(c)), PackageOperationState.OUTCOME_UNKNOWN)
        }
        Fixture().coordinator(directory).use { c ->
            assertEquals(PackagePlanReply.Refused(PackageRefusal.SCOPE_NEEDS_RECONCILIATION),
                c.prepare(alice, request()))
        }
    }

    @Test fun markerAppearingAfterStartCannotBeOverwritten() {
        val directory = temporary.newFolder().toPath()
        val fixture = Fixture()
        fixture.coordinator(directory).use { c ->
            // Learn the actual location from a separate coordinator's unresolved operation.
            val rival = Fixture()
            rival.executePlan.set { _, _, _, _ -> ProviderPackageResult.UNKNOWN }
            val p = plan(c)
            fixture.resolveScope.set { requested ->
                rival.coordinator(directory).use { other ->
                    await(other, start(other, plan(other)), PackageOperationState.OUTCOME_UNKNOWN)
                }
                directory.toFile().listFiles()!!.single().writeText("")
                requested
            }
            await(c, start(c, p), PackageOperationState.REFUSED)
            assertEquals(0, fixture.executeCalls.get())
            assertEquals("", directory.toFile().listFiles()!!.single().readText())
            assertEquals(PackagePlanReply.Refused(PackageRefusal.SCOPE_NEEDS_RECONCILIATION),
                c.prepare(alice, request()))
        }
    }

    @Test fun unavailableStorageFailsClosedBeforeExecution() {
        val directory = temporary.newFolder().toPath()
        val fixture = Fixture()
        fixture.coordinator(directory).use { c ->
            val p = plan(c)
            java.nio.file.Files.delete(directory)
            assertEquals(PackageOperationReply.Refused(PackageRefusal.SCOPE_UNAVAILABLE),
                c.start(alice, p.id, proof(p)))
            assertEquals(0, fixture.executeCalls.get())
        }
    }
}
