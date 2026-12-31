package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.Compartment
import dev.droidtop.shared.containers.engine.CompartmentBackend
import dev.droidtop.shared.containers.engine.CompartmentRuntime
import java.io.IOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread
import kotlinx.serialization.Serializable

@Serializable
internal data class CompartmentStatus(
    val id: String,
    val name: String,
    val runtime: CompartmentRuntime,
    val state: String?,
)

internal fun compartmentStatuses(inventory: List<Compartment>, observe: Boolean): List<CompartmentStatus> {
    val work = if (observe) inventory.groupBy { it.runtime.backend } else emptyMap()
    val queries = work.map { (backend, compartments) ->
        val instances = compartments.map { it.runtime.instanceId }.toSet()
        FutureTask { observeProviderStates(backend, instances) }.also { task ->
            thread(name = "compartment-status-${backend.name.lowercase()}", isDaemon = true) { task.run() }
        }
    }
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(7)
    val states = mutableMapOf<CompartmentRuntime, String>()
    try {
        for (query in queries) {
            val remaining = (deadline - System.nanoTime()).coerceAtLeast(0)
            try {
                states.putAll(query.get(remaining, TimeUnit.NANOSECONDS))
            } catch (_: ExecutionException) {
                // Provider-specific failures leave only that provider's states unknown.
            } catch (_: TimeoutException) {
                query.cancel(true)
            }
        }
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
    } finally {
        queries.filterNot { it.isDone }.forEach { it.cancel(true) }
    }
    return inventory.map { CompartmentStatus(it.id, it.name, it.runtime, states[it.runtime]) }
}

private fun observeProviderStates(backend: CompartmentBackend, instances: Set<String>): Map<CompartmentRuntime, String> {
    val command = when (backend) {
        CompartmentBackend.ROOTLESS_PODMAN, CompartmentBackend.INTEGRATED_CONTAINER -> localPodmanCommand(
            listOf("ps", "--all", "--no-trunc", "--format", "{{.ID}} {{.State}}") +
                instances.map { "--filter=id=$it" },
        )
        CompartmentBackend.LIBVIRT_QEMU_SESSION, CompartmentBackend.LIBVIRT_QEMU_SYSTEM -> ProcessBuilder(
            listOf("/usr/bin/python3", "-I", "-c", libvirtScript(LIBVIRT_STATES, backend)) + instances,
        )
    }
    val output = try {
        readWorkloadProviderOutput(command, backend)
    } catch (error: IOException) {
        System.err.println("rainbow-virtd: ${error.message}")
        return emptyMap()
    } catch (error: IllegalStateException) {
        System.err.println("rainbow-virtd: ${error.message}")
        return emptyMap()
    }
    val states = mutableMapOf<CompartmentRuntime, String>()
    val conflicting = mutableSetOf<CompartmentRuntime>()
    for (line in output.lineSequence()) {
        val id = line.substringBefore(' ')
        if (id !in instances) continue
        val state = line.substringAfter(' ', "").trim().takeIf(containerStateName::matches) ?: continue
        val runtime = CompartmentRuntime(backend, id)
        val previous = states.putIfAbsent(runtime, state)
        if (previous != null && previous != state) {
            conflicting.add(runtime)
        }
    }
    states.keys.removeAll(conflicting)
    return states
}

private val LIBVIRT_STATES = libvirtDomainStates + """
    import sys

    expected = set(sys.argv[1:])
    connection = libvirt.openReadOnly("qemu:///session")
    try:
        if connection.getType() != "QEMU" or connection.getURI() != "qemu:///session":
            raise RuntimeError("The local libvirt QEMU session is unavailable")
        stats = connection.getAllDomainStats(libvirt.VIR_DOMAIN_STATS_STATE, libvirt.VIR_CONNECT_GET_ALL_DOMAINS_STATS_NOWAIT)
        for domain, values in stats:
            try:
                uuid = domain.UUIDString()
            except libvirt.libvirtError as error:
                if error.get_error_code() != libvirt.VIR_ERR_NO_DOMAIN:
                    raise
                # A transient VM can disappear while walking the stats response.
                continue
            if uuid in expected and "state.state" in values:
                print(uuid, DOMAIN_STATES.get(values["state.state"], "unknown"))
    finally:
        connection.close()
""".trimIndent()
