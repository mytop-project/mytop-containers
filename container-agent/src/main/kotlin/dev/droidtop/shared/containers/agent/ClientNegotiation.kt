package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.Compartment
import dev.droidtop.shared.containers.engine.CompartmentBackend
import dev.droidtop.shared.containers.engine.DaemonHello
import dev.droidtop.shared.containers.engine.EngineInfoReply
import kotlinx.serialization.json.Json

/** The newest wire protocol this build speaks. Protocol 1 is every client that sends no declaration. */
internal const val DAEMON_PROTOCOL = 2

/** One request line with the protocol its sender declared. */
internal data class ClientRequest(val protocol: Int, val command: String)

/**
 * A declaring client prefixes its request with `@proto=N `. Anything else is protocol 1: such a client may decode
 * replies strictly, so it must never be sent a kind or field it does not know. Null means a malformed declaration.
 */
internal fun parseClientRequest(line: String): ClientRequest? {
    if (!line.startsWith("@proto=")) return ClientRequest(1, line)
    val space = line.indexOf(' ')
    if (space < 0) return null
    val protocol = line.substring("@proto=".length, space).toIntOrNull()?.takeIf { it in 1..DAEMON_PROTOCOL } ?: return null
    val command = line.substring(space + 1)
    return if (command.isBlank()) null else ClientRequest(protocol, command)
}

/** The first protocol in which a client may be shown [kind]. */
internal fun minimumProtocol(kind: CompartmentBackend): Int =
    if (kind == CompartmentBackend.INTEGRATED_CONTAINER) 2 else 1

/** Compartments a client of [protocol] may be told about. Hidden ones are omitted, never shown as another kind. */
internal fun visibleCompartments(protocol: Int, entries: List<Compartment>): List<Compartment> =
    entries.filter { minimumProtocol(it.runtime.backend) <= protocol }
        // Groups arrived with protocol 2; a strict older client would reject the unknown field.
        .map { if (protocol < 2 && it.group != null) it.copy(group = null) else it }

/** The bindings a client of [protocol] may address. A hidden compartment answers as an unknown ID. */
internal fun <T> visibleBindings(protocol: Int, bindings: Map<String, Pair<Compartment, T>>): Map<String, Pair<Compartment, T>> =
    if (protocol >= DAEMON_PROTOCOL) bindings else bindings.filterValues { minimumProtocol(it.first.runtime.backend) <= protocol }

internal fun daemonHello() = DaemonHello(DAEMON_PROTOCOL, CompartmentBackend.entries.toList())

/** The capability report, with the supported kinds only for clients that declared support. */
internal fun infoFor(protocol: Int, reply: EngineInfoReply): EngineInfoReply =
    if (protocol >= DAEMON_PROTOCOL && reply is EngineInfoReply.Info) {
        reply.copy(compartmentKinds = CompartmentBackend.entries.toList())
    } else {
        reply
    }

/** For the capability report: a field that was not stated is left out, so strict older clients see their own shape. */
internal val infoJson = Json {
    encodeDefaults = true
    explicitNulls = false
}
