package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.Compartment
import dev.droidtop.shared.containers.engine.CompartmentBackend
import dev.droidtop.shared.containers.engine.CompartmentResourceObservationReply
import dev.droidtop.shared.containers.engine.CompartmentRuntime
import dev.droidtop.shared.containers.engine.ContainerLifecycleReply
import dev.droidtop.shared.containers.engine.ResourceObservationScope
import dev.droidtop.shared.containers.engine.ResourceReading
import dev.droidtop.shared.containers.engine.ResourceReadingReason
import org.junit.Assert.*
import org.junit.Test

class CompartmentResourceObservationTest {
    private val containerId = "a".repeat(64)
    private val executionId = "b".repeat(64)
    private val scope = "/user.slice/libpod-$containerId.scope"
    private val compartment = Compartment("workload", "Workload", CompartmentRuntime(CompartmentBackend.ROOTLESS_PODMAN, containerId))
    private val identity = PodmanResourceIdentity(123, executionId, scope)

    private fun reply(value: PodmanResourceIdentity?): BackendInspection = BackendInspection(
        ContainerLifecycleReply.Completed("inspect", containerId, "running"),
        RuntimeObservation("running", executionId = value?.executionId, podmanResourceIdentity = value),
    )
    private fun reader(current: () -> Boolean = { true }, onRead: () -> Unit = {}): CurrentCgroup.Bound =
        CurrentCgroup.Bound(object : CgroupCounterReader {
            override fun read(counter: CgroupCounter): ResourceReading<String> {
                onRead()
                return if (counter == CgroupCounter.CPU) ResourceReading.observed("usage_usec 123")
                else ResourceReading.unsupported(ResourceReadingReason.COUNTER_NOT_EXPOSED)
            }
            override fun stillCurrent(): Boolean = current()
        })

    @Test fun onlyDedicatedFullIdScopeAndExactMembershipAreAccepted() {
        assertTrue(validPodmanCgroupPath(containerId, scope))
        assertTrue(membershipWithinPodmanScope(scope, "$scope/container"))
        assertTrue(membershipWithinPodmanScope(scope, scope))
        assertFalse(membershipWithinPodmanScope(scope, "$scope-other/container"))
        assertFalse(membershipWithinPodmanScope(scope, "/user.slice"))
        assertFalse(membershipWithinPodmanScope(scope, "$scope/../other"))
        assertFalse(validPodmanCgroupPath(containerId, "/user.slice/shared.scope"))
        assertFalse(validPodmanCgroupPath(containerId, "/user.slice/libpod-${"c".repeat(64)}.scope"))
        assertFalse(validPodmanCgroupPath(containerId, "/user.slice/../libpod-$containerId.scope"))
        assertFalse(validPodmanCgroupPath(containerId, "/user.slice//libpod-$containerId.scope"))
        assertFalse(validPodmanCgroupPath(containerId.take(12), scope))
    }

    @Test fun exactIdentityRoundTripsWithoutProviderPathOrPid() {
        var inspections = 0
        val result = observeCompartmentResources(compartment, { inspections++; reply(identity) }, { true }) { id, seen ->
            assertEquals(containerId, id)
            assertEquals(identity, seen)
            reader()
        } as CompartmentResourceObservationReply.BoundReadings
        assertEquals(2, inspections)
        assertEquals(compartment.id, result.compartmentId)
        assertEquals(executionId, result.executionId)
        assertEquals(ResourceObservationScope.ENROLLED_PODMAN_CGROUP_AGGREGATE, result.report.scope)
        assertEquals(123L, result.report.cpu.value!!.usageUsec)
        assertNull(result.report.memoryCurrentBytes.value)
        val encoded = kotlinx.serialization.json.Json.encodeToString(CompartmentResourceObservationReply.serializer(), result)
        assertFalse(encoded.contains(scope))
        assertFalse(encoded.contains("cgroupPath"))
        assertFalse(encoded.contains("pid"))
        assertEquals(result, kotlinx.serialization.json.Json.decodeFromString(CompartmentResourceObservationReply.serializer(), encoded))
    }

    @Test fun unknownOrMismatchedInitialExecutionNeverBindsOrReads() {
        for (bad in listOf(null, identity.copy(cgroupPath = "/user.slice"), identity.copy(pid = 0),
            identity.copy(executionId = "wrong"))) {
            val result = observeCompartmentResources(compartment, { reply(bad) }, { true }) { _, _ -> error("must not bind") }
            assertEquals(CompartmentResourceObservationReply.Unavailable(ResourceReadingReason.EXECUTION_BINDING_UNVERIFIED), result)
        }
    }

    @Test fun recycledPidDifferentExecutionOrLostProviderInvalidatesBatch() {
        for (changed in listOf(identity.copy(executionId = "c".repeat(64)), identity.copy(pid = 124), null)) {
            var inspections = 0
            val result = observeCompartmentResources(compartment, { reply(if (++inspections == 1) identity else changed) }, { true }) { _, _ -> reader() }
            assertEquals(CompartmentResourceObservationReply.Unavailable(ResourceReadingReason.EXECUTION_BINDING_UNVERIFIED), result)
        }
    }

    @Test fun membershipChangesAndInventoryReloadDiscardAllReadings() {
        var checks = 0
        val stale = observeCompartmentResources(compartment, { reply(identity) }, { true }) { _, _ ->
            reader(current = { ++checks == 1 })
        }
        assertEquals(CompartmentResourceObservationReply.Unavailable(ResourceReadingReason.MEMBERSHIP_CHANGED), stale)
        var current = true
        val replaced = observeCompartmentResources(compartment, { reply(identity) }, { current }) { _, _ ->
            reader(onRead = { current = false })
        }
        assertEquals(CompartmentResourceObservationReply.Unavailable(ResourceReadingReason.INVENTORY_CHANGED), replaced)
    }

    @Test fun unsupportedProviderAndExternalPathNeverResolve() {
        val vm = Compartment("vm", "VM", CompartmentRuntime(CompartmentBackend.LIBVIRT_QEMU_SESSION, "a0000000-0000-0000-0000-000000000000"))
        assertEquals(CompartmentResourceObservationReply.Unavailable(ResourceReadingReason.BACKEND_NOT_SUPPORTED),
            observeCompartmentResources(vm, { error("no provider") }, { true }) { _, _ -> error("no bind") })
        assertEquals("workload", resourceCompartmentId("compartment-resource-observations workload"))
        for (request in listOf("compartment-resource-observations /sys/fs/cgroup",
            "compartment-resource-observations workload 123",
            "compartment-resource-observations workload /sys/fs/cgroup",
            "compartment-resource-observations 123", "compartment-resource-observations")) {
            assertNull(resourceCompartmentId(request))
        }
    }
}
