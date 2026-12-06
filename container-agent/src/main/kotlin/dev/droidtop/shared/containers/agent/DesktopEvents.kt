package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.CompartmentBackend
import kotlinx.serialization.Serializable

@Serializable
internal enum class DesktopEventKind { APPEARED, REMOVED, STATE_CHANGED, OPERATION_FAILED }

@Serializable
internal data class DesktopEvent(
    val seq: Long,
    val id: String,
    val name: String,
    val kind: DesktopEventKind,
    val from: String?,
    val to: String?,
    val message: String?,
)

internal data class JournalRead(val cursor: Long, val reset: Boolean, val events: List<DesktopEvent>)

/**
 * Turns successive observations into events the desktop can notify about. Polling clients pass the last cursor they saw.
 * A failed observation never produces an event and never replaces the last known state.
 */
internal class DesktopEventJournal(private val capacity: Int = 256) {
    private val events = ArrayDeque<DesktopEvent>()
    private var last = -1L
    private data class Observation(
        val name: String,
        val kind: CompartmentBackend,
        val instanceId: String,
        val state: String?,
    ) {
        fun matchesInstance(other: Observation): Boolean =
            kind == other.kind && instanceId == other.instanceId
    }

    private var known: Map<String, Observation>? = null

    @Synchronized
    fun observe(workloads: List<DesktopWorkload>) {
        val before = known
        val after = workloads.associate {
            val observedState = it.state?.takeUnless { state -> state == DESKTOP_STATE_UNAVAILABLE }
            it.id to Observation(it.name, it.kind, it.instanceId, observedState)
        }
        if (before != null) {
            for ((id, now) in after) {
                val was = before[id]
                if (was == null) {
                    add(id, now.name, DesktopEventKind.APPEARED, null, now.state, null)
                } else if (!now.matchesInstance(was)) {
                    add(id, was.name, DesktopEventKind.REMOVED, was.state, null, null)
                    add(id, now.name, DesktopEventKind.APPEARED, null, now.state, null)
                } else if (was.state != null && now.state != null && was.state != now.state) {
                    add(id, now.name, DesktopEventKind.STATE_CHANGED, was.state, now.state, null)
                }
            }
            for ((id, was) in before) {
                if (id !in after) add(id, was.name, DesktopEventKind.REMOVED, was.state, null, null)
            }
        }
        // Keep the last known state through a gap only for the same runtime instance.
        known = after.mapValues { (id, now) ->
            val previous = before?.get(id)?.takeIf(now::matchesInstance)
            now.copy(state = now.state ?: previous?.state)
        }
    }

    @Synchronized
    fun recordFailure(id: String, name: String, message: String) {
        add(id, name, DesktopEventKind.OPERATION_FAILED, null, null, message.take(300))
    }

    @Synchronized
    fun read(since: Long?): JournalRead {
        val newest = if (last < 0) 0L else last
        // No cursor means "from now"; 0 means every event the journal has.
        if (since == null) return JournalRead(newest, false, emptyList())
        val oldest = events.firstOrNull()?.seq
        val stale = since > newest || (oldest != null && oldest > since + 1)
        if (stale) return JournalRead(newest, true, emptyList())
        return JournalRead(newest, false, events.filter { it.seq > since })
    }

    private fun add(id: String, name: String, kind: DesktopEventKind, from: String?, to: String?, message: String?) {
        last = if (last < 0) 1 else last + 1
        events.addLast(DesktopEvent(last, id, name, kind, from, to, message))
        while (events.size > capacity) events.removeFirst()
    }
}
