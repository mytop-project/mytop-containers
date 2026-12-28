package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.Compartment
import dev.droidtop.shared.containers.engine.CompartmentBackend
import dev.droidtop.shared.containers.engine.CompartmentRuntime
import dev.droidtop.shared.containers.engine.CpuChangePersistence
import dev.droidtop.shared.containers.engine.CpuShareReading
import dev.droidtop.shared.containers.engine.PersistentCpuReason
import dev.droidtop.shared.containers.engine.PersistentCpuReply
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class PersistentCpuPolicyTest {
    private val container = "a".repeat(64)
    private val target = Compartment("game", "Fixture", CompartmentRuntime(CompartmentBackend.ROOTLESS_PODMAN, container))
    private val snapshot = InventorySnapshot(listOf(target), "[]", emptyMap())
    private val identity = PodmanResourceIdentity(123, "b".repeat(64), "/user.slice/libpod-$container.scope")

    private inner class Fake : PersistentCpuProvider {
        var evidence: CpuResourceEvidence? = CpuResourceEvidence(identity, CpuShareReading(1024, 100)) { true }
        var changes = 0
        var update: (Int) -> Boolean = { shares ->
            evidence = evidence!!.copy(reading = CpuShareReading(shares, 59)); true
        }
        override fun <T> withCpuOperation(busy: () -> T, operation: () -> T): T = operation()
        override fun readCpuEvidence(): CpuResourceEvidence? = evidence
        override fun updatePersistentCpuShares(shares: Int): Boolean { changes++; return update(shares) }
    }

    private fun prepare(plans: PersistentCpuPlans, fake: Fake): PersistentCpuReply.Plan {
        val plan = plans.plan(target, snapshot, fake, 512) { true } as PersistentCpuReply.Plan
        assertEquals(0, fake.changes)
        assertEquals(CpuChangePersistence.PERSISTS_ACROSS_RESTART, plan.persistence)
        assertEquals(target.runtime, plan.runtime)
        assertEquals(identity.executionId, plan.executionId)
        return plan
    }

    private fun approval(plan: PersistentCpuReply.Plan) = CpuRequest(target.id, 512, plan.approvalToken)
    private fun rejection(reason: PersistentCpuReason) = PersistentCpuReply.Rejected(reason)

    @Test fun explicitMatchingOneTimeApprovalAndReadback() {
        val plans = PersistentCpuPlans()
        val fake = Fake()
        val plan = prepare(plans, fake)
        val applied = plans.apply(target, snapshot, fake, approval(plan)) { true } as PersistentCpuReply.Applied
        assertEquals(plan.approvalId, applied.approvalId)
        assertFalse(applied.approvalId.contains(plan.approvalToken))
        assertEquals(CpuShareReading(1024,100), applied.before)
        assertEquals(CpuShareReading(512,59), applied.after)
        assertEquals(CpuChangePersistence.PERSISTS_ACROSS_RESTART, applied.persistence)
        assertEquals(1, fake.changes)
        assertEquals(rejection(PersistentCpuReason.PLAN_EXPIRED_OR_USED), plans.apply(target, snapshot, fake, approval(plan)) { true })
        assertEquals(1, fake.changes)
    }

    @Test fun explicitPersistentConfirmationIsRequiredAndArgumentsAreBounded() {
        assertEquals(CpuRequest("game",512), parseCpuRequest("compartment-cpu-plan game 512"))
        assertNotNull(parseCpuRequest("compartment-cpu-apply game 512 ${"b".repeat(32)} CONFIRM_PERSISTENT_CPU_SHARES"))
        for (invalid in listOf("compartment-cpu-plan /sys/fs/cgroup 512", "compartment-cpu-plan game 1",
            "compartment-cpu-plan game 99999999", "compartment-cpu-apply game 512 ${"b".repeat(32)}",
            "compartment-cpu-apply game 512 ${"b".repeat(32)} CONFIRM",
            "compartment-cpu-apply game 512 ${"b".repeat(32)} CONFIRM_PERSISTENT_CPU_SHARES /host/path")) {
            assertNull(parseCpuRequest(invalid))
        }
    }

    @Test fun wrongApprovalAndExpiredTokensNeverMutate() {
        var tick = 0L
        val plans = PersistentCpuPlans { tick }
        val fake = Fake()
        val wrong = prepare(plans, fake)
        assertEquals(rejection(PersistentCpuReason.APPROVAL_MISMATCH), plans.apply(target,snapshot,fake,approval(wrong).copy(shares=256)) { true })
        assertEquals(rejection(PersistentCpuReason.PLAN_EXPIRED_OR_USED), plans.apply(target,snapshot,fake,approval(wrong)) { true })
        val expired = prepare(plans, fake)
        tick += TimeUnit.SECONDS.toNanos(121)
        assertEquals(rejection(PersistentCpuReason.PLAN_EXPIRED_OR_USED), plans.apply(target,snapshot,fake,approval(expired)) { true })
        assertEquals(0, fake.changes)
    }

    @Test fun changedExecutionBaselineOrEnrollmentRefusesBeforeMutation() {
        val plans = PersistentCpuPlans()
        val fake = Fake()
        var plan = prepare(plans, fake)
        fake.evidence = fake.evidence!!.copy(identity = identity.copy(executionId="c".repeat(64)))
        assertEquals(rejection(PersistentCpuReason.EXECUTION_UNVERIFIED), plans.apply(target,snapshot,fake,approval(plan)) { true })
        fake.evidence = CpuResourceEvidence(identity,CpuShareReading(1024,100)) { true }
        plan = prepare(plans, fake)
        fake.evidence = fake.evidence!!.copy(reading=CpuShareReading(2048,166))
        assertEquals(rejection(PersistentCpuReason.BASELINE_CHANGED), plans.apply(target,snapshot,fake,approval(plan)) { true })
        fake.evidence = CpuResourceEvidence(identity,CpuShareReading(1024,100)) { true }
        plan = prepare(plans, fake)
        assertEquals(rejection(PersistentCpuReason.ENROLLMENT_CHANGED), plans.apply(target,InventorySnapshot(listOf(target),"[]",emptyMap()),fake,approval(plan)) { true })
        assertEquals(0, fake.changes)
    }

    @Test fun unsupportedOrDefaultEquivalentNeverProducesPlan() {
        val plans = PersistentCpuPlans()
        val fake = Fake()
        fake.evidence = null
        assertEquals(rejection(PersistentCpuReason.EXECUTION_UNVERIFIED), plans.plan(target,snapshot,fake,512) { true })
        fake.evidence = CpuResourceEvidence(identity,CpuShareReading(0,100)) { true }
        assertEquals(rejection(PersistentCpuReason.ALREADY_CONFIGURED), plans.plan(target,snapshot,fake,1024) { true })
        val vm = Compartment("vm","VM",CompartmentRuntime(CompartmentBackend.LIBVIRT_QEMU_SESSION,"a0000000-0000-0000-0000-000000000000"))
        assertEquals(rejection(PersistentCpuReason.BACKEND_NOT_SUPPORTED), plans.plan(vm,snapshot,fake,512) { true })
        val integrated = target.copy(runtime=CompartmentRuntime(CompartmentBackend.INTEGRATED_CONTAINER,container))
        assertEquals(rejection(PersistentCpuReason.BACKEND_NOT_SUPPORTED), plans.plan(integrated,snapshot,fake,512) { true })
        assertEquals(0, fake.changes)
    }

    @Test fun lostAcknowledgementRestartOrWrongWeightIsUnknownNotRetriedOrRolledBack() {
        for (scenario in 0..3) {
            val plans = PersistentCpuPlans()
            val fake = Fake()
            val plan = prepare(plans,fake)
            fake.update = {
                fake.evidence = when (scenario) {
                    0 -> fake.evidence!!.copy(reading=CpuShareReading(512,59))
                    1 -> fake.evidence!!.copy(identity=identity.copy(executionId="c".repeat(64)),reading=CpuShareReading(512,59))
                    2 -> fake.evidence!!.copy(reading=CpuShareReading(512,100))
                    else -> null
                }
                scenario != 0
            }
            assertTrue(plans.apply(target,snapshot,fake,approval(plan)) { true } is PersistentCpuReply.Unknown)
            assertEquals(1, fake.changes)
            assertEquals(rejection(PersistentCpuReason.PLAN_EXPIRED_OR_USED), plans.apply(target,snapshot,fake,approval(plan)) { true })
            assertEquals(1, fake.changes)
        }
    }
}
