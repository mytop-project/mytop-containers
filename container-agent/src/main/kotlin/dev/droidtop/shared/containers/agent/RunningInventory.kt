package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.Compartment
import dev.droidtop.shared.containers.engine.CompartmentRuntime
import java.io.IOException
import java.util.concurrent.locks.ReentrantLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

@Serializable
internal sealed interface InventoryReloadReply {
    @Serializable
    @SerialName("reloaded")
    data class Reloaded(val compartments: List<Compartment>) : InventoryReloadReply

    @Serializable
    @SerialName("rejected")
    data class Rejected(val reason: String) : InventoryReloadReply
}

internal class InventorySnapshot(
    val entries: List<Compartment>,
    val record: String,
    val bindings: Map<String, Pair<Compartment, ManagedContainerBackend>>,
)

/** Reuse the scoped provider for as long as any accepted request or child process can still use it. */
internal class RunningInventory(
    private val load: (requireDefaultFile: Boolean) -> List<Compartment>,
    private val encode: (List<Compartment>) -> String,
    private val createProvider: (CompartmentRuntime) -> ManagedContainerBackend,
) : AutoCloseable {
    private val reloadLock = ReentrantLock()
    private val providers = mutableMapOf<CompartmentRuntime, ManagedContainerBackend>()
    private val borrowed = mutableMapOf<InventorySnapshot, Int>()
    private var closed = false
    private var current = newSnapshot(load(false))

    fun reload(): InventoryReloadReply {
        if (!reloadLock.tryLock()) return InventoryReloadReply.Rejected("An inventory reload is already in progress. Try again.")
        val retired = mutableListOf<ManagedContainerBackend>()
        try {
            val requireDefaultFile = synchronized(this) { current.entries.isNotEmpty() }
            // File I/O is deliberately outside the snapshot lock. Existing requests keep serving.
            val entries = load(requireDefaultFile)
            synchronized(this) {
                if (closed) return InventoryReloadReply.Rejected("The service is shutting down.")
                retired += detachUnusedProviders()
                val enrolled = current.entries.mapTo(mutableSetOf()) { it.runtime }
                val stillRetiring = entries.firstOrNull { it.runtime !in enrolled && it.runtime in providers }
                if (stillRetiring != null) {
                    return InventoryReloadReply.Rejected("A previous operation for ${stillRetiring.id} is still stopping. Try reloading again after it ends.")
                }
                current = newSnapshot(entries)
                retired += detachUnusedProviders()
            }
            return InventoryReloadReply.Reloaded(entries)
        } catch (_: SerializationException) {
            return InventoryReloadReply.Rejected("The inventory is invalid. Check its entries and try again.")
        } catch (error: IllegalArgumentException) {
            return InventoryReloadReply.Rejected(error.message ?: "The inventory is invalid")
        } catch (error: IOException) {
            return InventoryReloadReply.Rejected("Could not read the compartment inventory: ${error.message}")
        } catch (_: SecurityException) {
            return InventoryReloadReply.Rejected("The service cannot access the compartment inventory")
        } finally {
            try {
                retired.forEach { it.close() }
            } finally {
                reloadLock.unlock()
            }
        }
    }

    fun <T> withSnapshot(operation: (InventorySnapshot) -> T): T {
        val snapshot = synchronized(this) {
            current.also { borrowed[it] = borrowed.getOrDefault(it, 0) + 1 }
        }
        try {
            return operation(snapshot)
        } finally {
            val retired = synchronized(this) {
                val remaining = borrowed.getValue(snapshot) - 1
                if (remaining == 0) borrowed.remove(snapshot) else borrowed[snapshot] = remaining
                detachUnusedProviders()
            }
            retired.forEach { it.close() }
        }
    }

    fun stillCurrent(snapshot: InventorySnapshot): Boolean = synchronized(this) { !closed && current === snapshot }

    fun stillBound(id: String, runtime: CompartmentRuntime, provider: ManagedContainerBackend): Boolean = synchronized(this) {
        val binding = current.bindings[id] ?: return@synchronized false
        !closed && binding.first.runtime == runtime && binding.second === provider
    }

    private fun newSnapshot(entries: List<Compartment>): InventorySnapshot {
        val record = encode(entries)
        val bindings = entries.associate { compartment ->
            compartment.id to Pair(compartment, providers.getOrPut(compartment.runtime) { createProvider(compartment.runtime) })
        }
        return InventorySnapshot(entries, record, bindings)
    }

    // Remove providers under the snapshot lock and close them after releasing it.
    private fun detachUnusedProviders(): List<ManagedContainerBackend> {
        if (providers.size <= current.bindings.size) return emptyList()
        val retained = current.entries.mapTo(mutableSetOf()) { it.runtime }
        for (snapshot in borrowed.keys) {
            snapshot.entries.mapTo(retained) { it.runtime }
        }
        val retired = mutableListOf<ManagedContainerBackend>()
        val iterator = providers.iterator()
        while (iterator.hasNext()) {
            val (runtime, provider) = iterator.next()
            if (runtime !in retained && !provider.hasRunningHelper()) {
                iterator.remove()
                retired.add(provider)
            }
        }
        return retired
    }

    override fun close() {
        val closing = synchronized(this) {
            closed = true
            providers.values.toList().also { providers.clear() }
        }
        closing.forEach { it.close() }
    }
}
