package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.Compartment
import dev.droidtop.shared.containers.engine.CompartmentBackend
import dev.droidtop.shared.containers.engine.CompartmentRuntime
import dev.droidtop.shared.containers.engine.DaemonHello
import dev.droidtop.shared.containers.engine.EngineFeatures
import dev.droidtop.shared.containers.engine.EngineInfoReply
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

// What a client built before the integrated kind decodes: strict, with only the two original kinds and no extra fields.
@Serializable
private enum class OldBackend { ROOTLESS_PODMAN, LIBVIRT_QEMU_SESSION }

@Serializable
private data class OldRuntime(val backend: OldBackend, val instanceId: String)

@Serializable
private data class OldCompartment(val id: String, val name: String, val runtime: OldRuntime, val requiredGuarantees: Set<String> = emptySet())

@Serializable
private sealed interface OldInfoReply {
    @Serializable
    @SerialName("info")
    data class Info(val observations: EngineFeatures, val controllersRead: Boolean) : OldInfoReply

    @Serializable
    @SerialName("unavailable")
    data class Unavailable(val reason: String) : OldInfoReply
}

class ClientNegotiationTest {
    private val strict = Json
    private val wire = Json { encodeDefaults = true }

    private fun compartment(id: String, backend: CompartmentBackend, instance: String) =
        Compartment(id, id, CompartmentRuntime(backend, instance))

    private val podman = compartment("ctr", CompartmentBackend.ROOTLESS_PODMAN, "a".repeat(64))
    private val integrated = compartment("box", CompartmentBackend.INTEGRATED_CONTAINER, "b".repeat(64))
    private val vm = compartment("vm", CompartmentBackend.LIBVIRT_QEMU_SESSION, "cccccccc-cccc-cccc-cccc-cccccccccccc")
    private val all = listOf(podman, integrated, vm)

    @Test
    fun noDeclarationIsProtocolOne() {
        assertEquals(ClientRequest(1, "compartments"), parseClientRequest("compartments"))
        assertEquals(ClientRequest(1, "compartment-inspect box x"), parseClientRequest("compartment-inspect box x"))
    }

    @Test
    fun aDeclarationIsStrippedAndRecorded() {
        assertEquals(ClientRequest(2, "compartments"), parseClientRequest("@proto=2 compartments"))
        assertEquals(ClientRequest(1, "info"), parseClientRequest("@proto=1 info"))
        assertEquals(ClientRequest(2, "compartment-start box --instance x"), parseClientRequest("@proto=2 compartment-start box --instance x"))
    }

    @Test
    fun malformedOrFutureDeclarationsAreRefused() {
        assertNull(parseClientRequest("@proto=2"))
        assertNull(parseClientRequest("@proto=2 "))
        assertNull(parseClientRequest("@proto=x compartments"))
        assertNull(parseClientRequest("@proto=0 compartments"))
        assertNull(parseClientRequest("@proto=3 compartments"))
        assertNull(parseClientRequest("@proto= compartments"))
    }

    @Test
    fun anOlderClientNeverSeesTheIntegratedKind() {
        assertEquals(listOf(podman, vm), visibleCompartments(1, all))
        assertEquals(all, visibleCompartments(2, all))
        // Hidden compartments are omitted, never relabelled as another kind.
        assertTrue(visibleCompartments(1, all).none { it.runtime.backend == CompartmentBackend.INTEGRATED_CONTAINER })
    }

    @Test
    fun aHiddenCompartmentAnswersAsAnUnknownId() {
        val bindings = all.associate { it.id to (it to "provider-${it.id}") }
        assertEquals(setOf("ctr", "vm"), visibleBindings(1, bindings).keys)
        assertNull(visibleBindings(1, bindings)["box"])
        assertEquals(setOf("ctr", "box", "vm"), visibleBindings(2, bindings).keys)
    }

    @Test
    fun anOldStrictClientDecodesTheInventoryItIsGiven() {
        val forOld = wire.encodeToString(visibleCompartments(1, all))
        val decoded = strict.decodeFromString<List<OldCompartment>>(forOld)
        assertEquals(listOf("ctr", "vm"), decoded.map { it.id })
    }

    @Test
    fun anOldStrictClientCannotDecodeTheFullInventoryWhichIsWhyItIsFiltered() {
        val full = wire.encodeToString(all)
        assertThrows(SerializationException::class.java) { strict.decodeFromString<List<OldCompartment>>(full) }
    }

    @Test
    fun aNewClientDecodesTheFullInventory() {
        val full = wire.encodeToString(visibleCompartments(2, all))
        assertEquals(all, strict.decodeFromString<List<Compartment>>(full))
    }

    private val features = EngineFeatures("boot", emptyMap())
    private val info = EngineInfoReply.Info(features, controllersRead = true)

    @Test
    fun theCapabilityReportListsKindsOnlyForDeclaringClients() {
        val old = infoJson.encodeToString(EngineInfoReply.serializer(), infoFor(1, info))
        assertFalse(old.contains("compartmentKinds"))
        // A strict old decoder accepts that reply.
        assertTrue(strict.decodeFromString(OldInfoReply.serializer(), old) is OldInfoReply.Info)

        val declared = infoJson.encodeToString(EngineInfoReply.serializer(), infoFor(2, info))
        val decoded = strict.decodeFromString(EngineInfoReply.serializer(), declared) as EngineInfoReply.Info
        assertEquals(CompartmentBackend.entries.toList(), decoded.compartmentKinds)
        assertTrue(CompartmentBackend.INTEGRATED_CONTAINER in decoded.compartmentKinds!!)
    }

    @Test
    fun anOldStrictClientRejectsTheDeclaredReplyConfirmingTheNeedToGateIt() {
        val declared = infoJson.encodeToString(EngineInfoReply.serializer(), infoFor(2, info))
        assertThrows(SerializationException::class.java) { strict.decodeFromString(OldInfoReply.serializer(), declared) }
    }

    @Test
    fun aNewClientReadsAnOlderDaemonsReportWithoutKinds() {
        val fromOldDaemon = wire.encodeToString(OldInfoReply.serializer(), OldInfoReply.Info(features, true))
        val decoded = strict.decodeFromString(EngineInfoReply.serializer(), fromOldDaemon) as EngineInfoReply.Info
        assertNull(decoded.compartmentKinds)
    }

    @Test
    fun errorsAndUnavailableRepliesAreNotChanged() {
        val unavailable = EngineInfoReply.Unavailable("no procfs")
        assertEquals(unavailable, infoFor(2, unavailable))
        assertEquals(unavailable, infoFor(1, unavailable))
    }

    @Test
    fun theHelloNamesTheProtocolAndEveryKind() {
        val hello = strict.decodeFromString(DaemonHello.serializer(), wire.encodeToString(DaemonHello.serializer(), daemonHello()))
        assertEquals(DAEMON_PROTOCOL, hello.protocol)
        assertEquals(CompartmentBackend.entries.toList(), hello.compartmentKinds)
        // An older daemon's answer to the unknown question is not a hello.
        assertThrows(SerializationException::class.java) {
            strict.decodeFromString(DaemonHello.serializer(), """{"type":"invalid","reason":"unknown command"}""")
        }
        assertNotNull(hello)
    }

    @Test
    fun onePodmanContainerCannotBeBothKinds() {
        val a = compartment("one", CompartmentBackend.ROOTLESS_PODMAN, "d".repeat(64))
        val b = compartment("two", CompartmentBackend.INTEGRATED_CONTAINER, "d".repeat(64))
        assertTrue(a.runtime != b.runtime)
        assertTrue(a.runtime.backend.isPodmanFamily && b.runtime.backend.isPodmanFamily)
        assertFalse(vm.runtime.backend.isPodmanFamily)
    }
}
