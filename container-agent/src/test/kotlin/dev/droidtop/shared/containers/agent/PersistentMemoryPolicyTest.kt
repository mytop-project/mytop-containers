package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.Compartment
import dev.droidtop.shared.containers.engine.CompartmentBackend
import dev.droidtop.shared.containers.engine.CompartmentRuntime
import dev.droidtop.shared.containers.engine.MemoryIncreaseTarget
import dev.droidtop.shared.containers.engine.MemoryLimitConfiguration
import dev.droidtop.shared.containers.engine.MemoryLimitReading
import dev.droidtop.shared.containers.engine.PersistentMemoryReason
import dev.droidtop.shared.containers.engine.PersistentMemoryReply
import dev.droidtop.shared.containers.engine.ResourceChangePersistence
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class PersistentMemoryPolicyTest {
    private val mib = 1024L * 1024
    private val container = "a".repeat(64)
    private val target = Compartment("game", "Fixture", CompartmentRuntime(CompartmentBackend.ROOTLESS_PODMAN, container))
    private val snapshot = InventorySnapshot(listOf(target), "[]", emptyMap())
    private val identity = PodmanResourceIdentity(123, "b".repeat(64), "/user.slice/libpod-$container.scope")
    private val initial = MemoryLimitReading(MemoryLimitConfiguration(128*mib,256*mib,128*mib,128*mib,128*mib,128*mib),32*mib,0)
    private val desired = MemoryIncreaseTarget(192*mib,320*mib,128*mib)

    private fun updated(target: MemoryIncreaseTarget) = MemoryLimitReading(
        MemoryLimitConfiguration(target.memoryBytes,target.totalMemoryAndSwapBytes,target.memoryBytes,
            target.preservedSwapOnlyBytes,target.memoryBytes,target.preservedSwapOnlyBytes),34*mib,0,
    )

    private inner class Fake : PersistentMemoryProvider {
        var evidence: MemoryResourceEvidence? = MemoryResourceEvidence(identity, initial) { true }
        var changes = 0
        var update: (MemoryIncreaseTarget) -> Boolean = { next -> evidence=evidence!!.copy(reading=updated(next)); true }
        override fun <T> withMemoryOperation(busy: () -> T, operation: () -> T): T = operation()
        override fun readMemoryEvidence(): MemoryResourceEvidence? = evidence
        override fun increasePersistentMemory(target: MemoryIncreaseTarget): Boolean { changes++; return update(target) }
    }

    private fun prepare(plans: PersistentMemoryPlans, fake: Fake): PersistentMemoryReply.Plan {
        val plan = plans.plan(target,snapshot,fake,192) { true } as PersistentMemoryReply.Plan
        assertEquals(0,fake.changes)
        assertEquals(desired,plan.target)
        assertEquals(ResourceChangePersistence.PERSISTS_ACROSS_RESTART,plan.persistence)
        assertEquals(target.runtime,plan.runtime)
        return plan
    }
    private fun approval(plan: PersistentMemoryReply.Plan) = MemoryRequest(target.id,192,plan.approvalToken)
    private fun rejection(reason: PersistentMemoryReason) = PersistentMemoryReply.Rejected(reason)

    @Test fun exactIncreasePreservesIndependentSwapLimitAndConsumesApproval() {
        val plans=PersistentMemoryPlans()
        val fake=Fake()
        val plan=prepare(plans,fake)
        // Usage changes normally between preview and approval; configuration stays exact.
        fake.evidence=fake.evidence!!.copy(reading=initial.copy(memoryCurrentBytes=48*mib))
        val applied=plans.apply(target,snapshot,fake,approval(plan)) { true } as PersistentMemoryReply.Applied
        assertEquals(plan.approvalId,applied.approvalId)
        assertEquals(48*mib,applied.before.memoryCurrentBytes)
        assertEquals(updated(desired),applied.after)
        assertEquals(initial.configuration.scopeSwapMaxBytes,applied.after.configuration.scopeSwapMaxBytes)
        assertEquals(1,fake.changes)
        assertEquals(rejection(PersistentMemoryReason.PLAN_EXPIRED_OR_USED),plans.apply(target,snapshot,fake,approval(plan)) { true })
        assertEquals(1,fake.changes)
    }

    @Test fun anyReductionAndBelowCurrentUsageRefuseEvenWhenThereIsHeadroom() {
        val plans=PersistentMemoryPlans()
        val fake=Fake()
        assertEquals(rejection(PersistentMemoryReason.REDUCTION_NOT_SUPPORTED),plans.plan(target,snapshot,fake,96) { true })
        assertEquals(rejection(PersistentMemoryReason.ALREADY_CONFIGURED),plans.plan(target,snapshot,fake,128) { true })
        fake.evidence=fake.evidence!!.copy(reading=initial.copy(memoryCurrentBytes=100*mib))
        assertEquals(rejection(PersistentMemoryReason.BELOW_CURRENT_USAGE),plans.plan(target,snapshot,fake,64) { true })
        fake.evidence=fake.evidence!!.copy(reading=initial)
        val plan=prepare(plans,fake)
        fake.evidence=fake.evidence!!.copy(reading=initial.copy(memoryCurrentBytes=193*mib))
        assertEquals(rejection(PersistentMemoryReason.BELOW_CURRENT_USAGE),plans.apply(target,snapshot,fake,approval(plan)) { true })
        assertEquals(0,fake.changes)
    }

    @Test fun unqualifiedUnlimitedDefaultsAndMismatchedScopeOrSwapNeverPlan() {
        val plans=PersistentMemoryPlans()
        val fake=Fake()
        val limits=initial.configuration
        for (bad in listOf(limits.copy(configuredMemoryBytes=0),
            limits.copy(configuredTotalMemoryAndSwapBytes=0),
            limits.copy(configuredTotalMemoryAndSwapBytes=-1),
            limits.copy(scopeSwapMaxBytes=64*mib),limits.copy(initSwapMaxBytes=64*mib),
            limits.copy(initMemoryMaxBytes=64*mib))) {
            fake.evidence=MemoryResourceEvidence(identity,initial.copy(configuration=bad)) { true }
            assertEquals(rejection(PersistentMemoryReason.EXECUTION_OR_FINITE_LIMITS_UNVERIFIED),plans.plan(target,snapshot,fake,192) { true })
        }
        val hugeSwap=Long.MAX_VALUE-128*mib
        val overflow=initial.copy(configuration=MemoryLimitConfiguration(128*mib,Long.MAX_VALUE,128*mib,hugeSwap,128*mib,hugeSwap))
        assertNull(memoryIncreaseTarget(overflow,192))
        val integrated=target.copy(runtime=CompartmentRuntime(CompartmentBackend.INTEGRATED_CONTAINER,container))
        assertEquals(rejection(PersistentMemoryReason.BACKEND_NOT_SUPPORTED),plans.plan(integrated,snapshot,fake,192) { true })
        assertEquals(0,fake.changes)
    }

    @Test fun staleExecutionChangedBaselineWrongApprovalAndExpiryRejectBeforeProvider() {
        var tick=0L
        val plans=PersistentMemoryPlans { tick }
        val fake=Fake()
        var plan=prepare(plans,fake)
        fake.evidence=fake.evidence!!.copy(identity=identity.copy(executionId="c".repeat(64)))
        assertEquals(rejection(PersistentMemoryReason.EXECUTION_OR_FINITE_LIMITS_UNVERIFIED),plans.apply(target,snapshot,fake,approval(plan)) { true })
        fake.evidence=MemoryResourceEvidence(identity,initial) { true }
        plan=prepare(plans,fake)
        fake.evidence=fake.evidence!!.copy(reading=updated(MemoryIncreaseTarget(144*mib,272*mib,128*mib)))
        assertEquals(rejection(PersistentMemoryReason.BASELINE_CHANGED),plans.apply(target,snapshot,fake,approval(plan)) { true })
        fake.evidence=MemoryResourceEvidence(identity,initial) { true }
        plan=prepare(plans,fake)
        assertEquals(rejection(PersistentMemoryReason.APPROVAL_MISMATCH),plans.apply(target,snapshot,fake,approval(plan).copy(memoryMiB=256)) { true })
        plan=prepare(plans,fake)
        tick+=TimeUnit.SECONDS.toNanos(121)
        assertEquals(rejection(PersistentMemoryReason.PLAN_EXPIRED_OR_USED),plans.apply(target,snapshot,fake,approval(plan)) { true })
        assertEquals(0,fake.changes)
    }

    @Test fun postIssueUnconfirmedProviderOrChangedSwapIsUnknownAndNeverRetried() {
        for (case in 0..4) {
            val plans=PersistentMemoryPlans()
            val fake=Fake()
            val plan=prepare(plans,fake)
            fake.update={ next ->
                val result=updated(next)
                fake.evidence=when(case) {
                    0 -> fake.evidence!!.copy(reading=result)
                    1 -> fake.evidence!!.copy(reading=result.copy(configuration=result.configuration.copy(scopeSwapMaxBytes=64*mib)))
                    2 -> fake.evidence!!.copy(reading=result,identity=identity.copy(executionId="c".repeat(64)))
                    3 -> fake.evidence!!.copy(reading=result.copy(memoryCurrentBytes=193*mib))
                    else -> null
                }
                case!=0
            }
            assertTrue(plans.apply(target,snapshot,fake,approval(plan)) { true } is PersistentMemoryReply.Unknown)
            assertEquals(1,fake.changes)
            assertEquals(rejection(PersistentMemoryReason.PLAN_EXPIRED_OR_USED),plans.apply(target,snapshot,fake,approval(plan)) { true })
            assertEquals(1,fake.changes)
        }
    }

    @Test fun memoryCommandsHaveExplicitDifferentApprovalAndBoundedMiB() {
        val token="a".repeat(32)
        assertEquals(MemoryRequest("game",192),parseMemoryRequest("compartment-memory-plan game 192"))
        assertNotNull(parseMemoryRequest("compartment-memory-apply game 192 $token CONFIRM_PERSISTENT_MEMORY_INCREASE"))
        for (request in listOf("compartment-memory-plan /sys/fs/cgroup 192","compartment-memory-plan game 0",
            "compartment-memory-plan game 65537","compartment-memory-plan game 192m",
            "compartment-memory-apply game 192 $token","compartment-memory-apply game 192 $token CONFIRM_PERSISTENT_CPU_SHARES")) {
            assertNull(parseMemoryRequest(request))
        }
    }
}
