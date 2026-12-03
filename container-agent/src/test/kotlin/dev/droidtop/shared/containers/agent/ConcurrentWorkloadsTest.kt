package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.Compartment
import dev.droidtop.shared.containers.engine.CompartmentBackend
import dev.droidtop.shared.containers.engine.CompartmentGuarantee
import dev.droidtop.shared.containers.engine.CompartmentRuntime
import dev.droidtop.shared.containers.engine.ContainerLifecycleReply
import dev.droidtop.shared.containers.engine.EngineRequest
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** The #985 acceptance shape, driven against fake providers: two containers and two VMs, each addressed on its own. */
class ConcurrentWorkloadsTest {
    private val podmanA = "a".repeat(64)
    private val podmanB = "b".repeat(64)
    private val vmA = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
    private val vmB = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"

    private fun compartment(id: String, backend: CompartmentBackend, instance: String, vararg required: CompartmentGuarantee) =
        Compartment(id, id, CompartmentRuntime(backend, instance), required.toSet())

    private val ctrA = compartment("ctr-a", CompartmentBackend.ROOTLESS_PODMAN, podmanA)
    private val ctrB = compartment("ctr-b", CompartmentBackend.ROOTLESS_PODMAN, podmanB)
    private val vmCompA = compartment("vm-a", CompartmentBackend.LIBVIRT_QEMU_SESSION, vmA, CompartmentGuarantee.SEPARATE_KERNEL)
    private val vmCompB = compartment("vm-b", CompartmentBackend.LIBVIRT_QEMU_SESSION, vmB)
    private val all = listOf(ctrA, ctrB, vmCompA, vmCompB)

    private class FakeBackend(override val allowedId: String) : ManagedContainerBackend {
        val operations = ConcurrentLinkedQueue<String>()
        val closed = AtomicBoolean(false)
        @Volatile var barrier: CyclicBarrier? = null
        @Volatile var failWith: ContainerLifecycleReply? = null
        @Volatile var throwOnExecute: RuntimeException? = null

        override fun execute(request: EngineRequest.Lifecycle): ContainerLifecycleReply {
            operations += request.operation
            // Every workload's operation waits here until all of them are inside it at once.
            barrier?.await(5, TimeUnit.SECONDS)
            throwOnExecute?.let { throw it }
            return failWith ?: ContainerLifecycleReply.Completed(request.operation, allowedId, "running")
        }

        override fun pause() = ContainerLifecycleReply.Completed("pause", allowedId, "paused")
        override fun resume(requirements: Set<CompartmentGuarantee>) = ContainerLifecycleReply.Completed("resume", allowedId, "running")
        override fun inspectRuntime() = BackendInspection(ContainerLifecycleReply.Completed("inspect", allowedId, "running"), RuntimeObservation("running"))
        override fun hasRunningHelper() = false
        override fun close() {
            closed.set(true)
        }
    }

    private val created = mutableMapOf<CompartmentRuntime, FakeBackend>()

    private fun inventory(
        entries: () -> List<Compartment> = { all },
        create: (CompartmentRuntime) -> ManagedContainerBackend = { runtime ->
            FakeBackend(runtime.instanceId).also { created[runtime] = it }
        },
    ) = RunningInventory({ entries() }, { it.joinToString(",") { c -> c.id } }, create)

    private fun backend(runtime: CompartmentRuntime) = created.getValue(runtime)

    @Test
    fun fourWorkloadsAreAddressableIndividuallyWithTheirOwnProvider() {
        inventory().use { inv ->
            inv.withSnapshot { snapshot ->
                assertEquals(setOf("ctr-a", "ctr-b", "vm-a", "vm-b"), snapshot.bindings.keys)
                all.forEach { c ->
                    val (bound, provider) = snapshot.bindings.getValue(c.id)
                    assertEquals(c, bound)
                    assertEquals(c.runtime.instanceId, provider.allowedId)
                }
                assertEquals(4, snapshot.bindings.values.map { it.second }.toSet().size)
            }
        }
    }

    @Test
    fun anOperationOnOneWorkloadTouchesNoOther() {
        inventory().use { inv ->
            inv.withSnapshot { snapshot ->
                snapshot.bindings.getValue("vm-b").second.execute(EngineRequest.Stop(listOf(vmB)))
            }
            assertEquals(listOf("stop"), backend(vmCompB.runtime).operations.toList())
            listOf(ctrA, ctrB, vmCompA).forEach { assertTrue(backend(it.runtime).operations.isEmpty()) }
        }
    }

    @Test
    fun allFourStartTogetherWithoutTheInventorySerializingThem() {
        inventory().use { inv ->
            val barrier = CyclicBarrier(4)
            val pool = Executors.newFixedThreadPool(4)
            try {
                inv.withSnapshot { snapshot ->
                    snapshot.bindings.values.forEach { (_, provider) -> (provider as FakeBackend).barrier = barrier }
                    // If a lock held across the operation serialized these, the barrier would time out and fail.
                    val replies = all.map { c ->
                        pool.submit<ContainerLifecycleReply> {
                            inv.withSnapshot { it.bindings.getValue(c.id).second.execute(EngineRequest.Start(listOf(c.runtime.instanceId))) }
                        }
                    }.map { it.get(10, TimeUnit.SECONDS) }
                    assertTrue(replies.all { it is ContainerLifecycleReply.Completed })
                    assertEquals(all.map { it.runtime.instanceId }, replies.map { (it as ContainerLifecycleReply.Completed).containerId })
                }
            } finally {
                pool.shutdownNow()
            }
        }
    }

    @Test
    fun oneProviderFailingLeavesTheOtherThreeWorking() {
        inventory().use { inv ->
            val pool = Executors.newFixedThreadPool(4)
            try {
                inv.withSnapshot { snapshot ->
                    (snapshot.bindings.getValue("vm-a").second as FakeBackend).failWith =
                        ContainerLifecycleReply.Unavailable("Unmet guarantee: SEPARATE_KERNEL.")
                    (snapshot.bindings.getValue("ctr-b").second as FakeBackend).throwOnExecute = IllegalStateException("podman is gone")
                }
                val outcomes = all.associate { c ->
                    c.id to pool.submit<Result<ContainerLifecycleReply>> {
                        runCatching {
                            inv.withSnapshot { it.bindings.getValue(c.id).second.execute(EngineRequest.Start(listOf(c.runtime.instanceId))) }
                        }
                    }.get(10, TimeUnit.SECONDS)
                }
                assertTrue(outcomes.getValue("ctr-a").getOrThrow() is ContainerLifecycleReply.Completed)
                assertTrue(outcomes.getValue("vm-b").getOrThrow() is ContainerLifecycleReply.Completed)
                assertTrue(outcomes.getValue("vm-a").getOrThrow() is ContainerLifecycleReply.Unavailable)
                assertTrue(outcomes.getValue("ctr-b").isFailure)
                // The failed workloads still hold their providers, so they can be retried.
                inv.withSnapshot { assertEquals(4, it.bindings.size) }
            } finally {
                pool.shutdownNow()
            }
        }
    }

    @Test
    fun aReloadThatCannotBuildAProviderKeepsServingTheCurrentFour() {
        var entries = all
        var failFor: String? = null
        val inv = inventory(entries = { entries }, create = { runtime ->
            require(runtime.instanceId != failFor) { "provider unavailable" }
            FakeBackend(runtime.instanceId).also { created[runtime] = it }
        })
        inv.use {
            val extra = compartment("ctr-c", CompartmentBackend.ROOTLESS_PODMAN, "c".repeat(64))
            entries = all + extra
            failFor = extra.runtime.instanceId
            val reply = inv.reload()
            assertTrue(reply is InventoryReloadReply.Rejected)
            inv.withSnapshot { snapshot ->
                assertEquals(setOf("ctr-a", "ctr-b", "vm-a", "vm-b"), snapshot.bindings.keys)
            }
            all.forEach { assertFalse(backend(it.runtime).closed.get()) }
        }
    }

    @Test
    fun removingAWorkloadWaitsForItsInFlightOperationBeforeClosingItsProvider() {
        var entries = all
        inventory(entries = { entries }).use { inv ->
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val pool = Executors.newSingleThreadExecutor()
            try {
                val inFlight = pool.submit {
                    inv.withSnapshot { snapshot ->
                        entered.countDown()
                        release.await(10, TimeUnit.SECONDS)
                        snapshot.bindings.getValue("vm-b").second.execute(EngineRequest.Stop(listOf(vmB)))
                    }
                }
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                entries = listOf(ctrA, ctrB, vmCompA)
                assertTrue(inv.reload() is InventoryReloadReply.Reloaded)
                // The old snapshot still borrows vm-b's provider.
                assertFalse(backend(vmCompB.runtime).closed.get())
                release.countDown()
                inFlight.get(10, TimeUnit.SECONDS)
                assertTrue(backend(vmCompB.runtime).closed.get())
                assertEquals(listOf("stop"), backend(vmCompB.runtime).operations.toList())
                listOf(ctrA, ctrB, vmCompA).forEach { assertFalse(backend(it.runtime).closed.get()) }
                inv.withSnapshot { assertEquals(setOf("ctr-a", "ctr-b", "vm-a"), it.bindings.keys) }
            } finally {
                release.countDown()
                pool.shutdownNow()
            }
        }
    }

    @Test
    fun reloadKeepsTheSameProviderForAnUnchangedWorkload() {
        var entries = all
        inventory(entries = { entries }).use { inv ->
            val before = inv.withSnapshot { it.bindings.getValue("vm-a").second }
            entries = all.reversed()
            assertTrue(inv.reload() is InventoryReloadReply.Reloaded)
            val after = inv.withSnapshot { it.bindings.getValue("vm-a").second }
            assertSame(before, after)
            assertTrue(inv.stillBound("vm-a", vmCompA.runtime, after))
        }
    }

    @Test
    fun aProviderThatWasRebindStopsBeingCurrent() {
        var entries = all
        inventory(entries = { entries }).use { inv ->
            val old = inv.withSnapshot { it.bindings.getValue("vm-a").second }
            entries = all.filter { it.id != "vm-a" } + compartment("vm-a", CompartmentBackend.LIBVIRT_QEMU_SESSION, "cccccccc-cccc-cccc-cccc-cccccccccccc")
            assertTrue(inv.reload() is InventoryReloadReply.Reloaded)
            assertFalse(inv.stillBound("vm-a", vmCompA.runtime, old))
            assertFalse(inv.stillBound("nope", vmCompA.runtime, old))
        }
    }

    @Test
    fun aSecondReloadIsRejectedWhileOneIsReadingTheInventory() {
        val reading = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        var slow = false
        val inv = RunningInventory(
            load = {
                if (slow) {
                    reading.countDown()
                    proceed.await(10, TimeUnit.SECONDS)
                }
                all
            },
            encode = { "x" },
            createProvider = { FakeBackend(it.instanceId) },
        )
        val pool = Executors.newSingleThreadExecutor()
        try {
            slow = true
            val first = pool.submit<InventoryReloadReply> { inv.reload() }
            assertTrue(reading.await(5, TimeUnit.SECONDS))
            val second = inv.reload()
            assertTrue(second is InventoryReloadReply.Rejected)
            assertTrue((second as InventoryReloadReply.Rejected).reason.contains("already in progress"))
            proceed.countDown()
            assertTrue(first.get(10, TimeUnit.SECONDS) is InventoryReloadReply.Reloaded)
        } finally {
            proceed.countDown()
            pool.shutdownNow()
            inv.close()
        }
    }

    @Test
    fun closingTheServiceClosesEveryProviderExactlyThroughTheInventory() {
        val inv = inventory()
        inv.close()
        assertEquals(4, created.size)
        assertTrue(created.values.all { it.closed.get() })
        assertTrue(inv.reload() is InventoryReloadReply.Rejected)
    }
}
