package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.Compartment
import dev.droidtop.shared.containers.engine.CompartmentBackend
import dev.droidtop.shared.containers.engine.CompartmentRuntime
import dev.droidtop.shared.containers.engine.ComposeProject
import dev.droidtop.shared.containers.engine.ComposeService
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposeEnrollmentTest {
    private fun id(c: Char) = c.toString().repeat(64)

    private val shop = ComposeProject(
        name = "shop",
        services = listOf(
            ComposeService("api", listOf(id('b')), listOf("db")),
            ComposeService("db", listOf(id('c'), id('d')), emptyList()),
            ComposeService("web", listOf(id('a')), listOf("api")),
        ),
        startOrder = listOf("db", "api", "web"),
        problems = emptyList(),
    )

    @Test
    fun containersAreEnrolledInStartOrderAsOrdinaryRootlessPodman() {
        val plan = composeEnrollmentPlan(shop, emptyList())
        assertEquals(listOf("shop-db-1", "shop-db-2", "shop-api", "shop-web"), plan.enroll.map { it.id })
        assertTrue(plan.enroll.all { it.runtime.backend == CompartmentBackend.ROOTLESS_PODMAN && it.group == "shop" })
        // Grouping grants no isolation requirement and none is claimed.
        assertTrue(plan.enroll.all { it.requiredGuarantees.isEmpty() })
        assertEquals("shop/db", plan.enroll.first().name)
        assertEquals(listOf(id('c'), id('d'), id('b'), id('a')), plan.enroll.map { it.runtime.instanceId })
    }

    @Test
    fun alreadyEnrolledContainersAreSkippedWhateverTheirKind() {
        val existing = listOf(
            Compartment("mine", "mine", CompartmentRuntime(CompartmentBackend.ROOTLESS_PODMAN, id('b'))),
            Compartment("boxed", "boxed", CompartmentRuntime(CompartmentBackend.INTEGRATED_CONTAINER, id('a'))),
        )
        val plan = composeEnrollmentPlan(shop, existing)
        assertEquals(listOf("shop-db-1", "shop-db-2"), plan.enroll.map { it.id })
        assertEquals(listOf("mine", "boxed"), plan.alreadyEnrolled)
    }

    @Test
    fun idCollisionsGetASuffixInsteadOfFailing() {
        val existing = listOf(Compartment("shop-web", "x", CompartmentRuntime(CompartmentBackend.LIBVIRT_QEMU_SESSION, "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")))
        val plan = composeEnrollmentPlan(shop, existing)
        assertEquals("shop-web-2", plan.enroll.last().id)
        assertEquals(plan.enroll.size, plan.enroll.map { it.id }.toSet().size)
    }

    @Test
    fun namesAreMadeIntoValidIdsAndStayWithinTheLimit() {
        val odd = ComposeProject("My_App.v2", listOf(ComposeService("Web Server", listOf(id('a')), emptyList())), listOf("Web Server"), emptyList())
        val plan = composeEnrollmentPlan(odd, emptyList())
        assertEquals("my-app-v2-web-server", plan.enroll.single().id)
        assertEquals("my-app-v2", plan.group)
        val long = ComposeProject("p".repeat(80), listOf(ComposeService("s", listOf(id('a')), emptyList())), listOf("s"), emptyList())
        val longPlan = composeEnrollmentPlan(long, emptyList())
        assertTrue(longPlan.enroll.single().id.length <= 64 && longPlan.group.length <= 64)
    }

    @Test
    fun aDependencyLoopPlansNothing() {
        val loop = shop.copy(startOrder = emptyList(), problems = listOf("The service dependencies form a loop, so no start order exists"))
        val plan = composeEnrollmentPlan(loop, emptyList())
        assertTrue(plan.enroll.isEmpty())
        assertTrue(plan.problems.any { it.contains("loop") })
    }

    @Test
    fun unknownDependenciesAreCarriedAsProblemsButDoNotBlockEnrollment() {
        val plan = composeEnrollmentPlan(shop.copy(problems = listOf("web depends on ghost, which has no container in this project")), emptyList())
        assertEquals(4, plan.enroll.size)
        assertEquals(1, plan.problems.size)
    }

    @Test
    fun groupsAreValidatedAndHiddenFromOlderClients() {
        assertThrows(IllegalArgumentException::class.java) {
            Compartment("a", "a", CompartmentRuntime(CompartmentBackend.ROOTLESS_PODMAN, id('a')), group = "Bad Group")
        }
        val grouped = Compartment("a", "a", CompartmentRuntime(CompartmentBackend.ROOTLESS_PODMAN, id('a')), group = "shop")
        assertNull(visibleCompartments(1, listOf(grouped)).single().group)
        assertEquals("shop", visibleCompartments(2, listOf(grouped)).single().group)
        val oldWire = Json { encodeDefaults = true }.encodeToString(visibleCompartments(1, listOf(grouped)))
        assertFalse(oldWire.contains("shop"))
    }

    @Test
    fun anUngroupedCompartmentEncodesWithoutAGroupFieldByDefault() {
        val plain = Compartment("a", "a", CompartmentRuntime(CompartmentBackend.ROOTLESS_PODMAN, id('a')))
        assertFalse(Json.encodeToString(plain).contains("group"))
        // The agent encodes with defaults on, which would print "group":null and break a strict older client.
        val withDefaults = Json { encodeDefaults = true }
        assertFalse(withDefaults.encodeToString(plain).contains("group"))
        assertTrue(withDefaults.encodeToString(plain.copy(group = "shop")).contains("\"group\":\"shop\""))
    }
}
