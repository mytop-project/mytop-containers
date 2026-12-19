package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.Compartment
import dev.droidtop.shared.containers.engine.CompartmentBackend
import dev.droidtop.shared.containers.engine.CompartmentRuntime
import org.junit.Assert.assertEquals
import org.junit.Test

class WorkloadDiscoveryTest {
    @Test
    fun podmanReportsOnlyDistroboxAndRecognizesIntegratedEnrollment() {
        val box = "a".repeat(64)
        val plain = "b".repeat(64)
        val other = "c".repeat(64)
        val runtime = CompartmentRuntime(CompartmentBackend.INTEGRATED_CONTAINER, box)
        val result = parseWorkloads(
            CompartmentBackend.ROOTLESS_PODMAN,
            listOf(Compartment("box", "Box", runtime)),
            "$box ai-host distrobox\n$plain distrobox\n$other web other",
        )
        assertEquals(
            listOf(
                DiscoveredWorkload(box, "ai-host", "box", "distrobox"),
                DiscoveredWorkload(plain, "distrobox", null, null),
                DiscoveredWorkload(other, "web", null, null),
            ),
            result.workloads,
        )
    }

    @Test
    fun libvirtNamesKeepSpacesAndDoNotImplyAManager() {
        val id = "11111111-1111-1111-1111-111111111111"
        val result = parseWorkloads(CompartmentBackend.LIBVIRT_QEMU_SESSION, emptyList(), "$id my distrobox")
        assertEquals(DiscoveredWorkload(id, "my distrobox", null, null), result.workloads.single())
    }
}
