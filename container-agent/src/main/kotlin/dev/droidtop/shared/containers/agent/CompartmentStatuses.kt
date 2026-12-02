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
        CompartmentBackend.ROOTLESS_PODMAN -> localPodmanCommand(
            listOf("ps", "--all", "--no-trunc", "--format", "{{range .}}{{.ID}} {{.State}}\n{{end}}") +
                instances.map { "--filter=id=$it" },
        )
        CompartmentBackend.LIBVIRT_QEMU_SESSION -> ProcessBuilder(
            listOf("/usr/bin/python3", "-I", "-c", LIBVIRT_STATES) + instances,
        )
    }
    val output = try {
        readWorkloadProviderOutput(command, backend)
    } catch (error: IOException) {
        System.err.println("mytop-container-agent: ${error.message}")
        return emptyMap()
    } catch (error: IllegalStateException) {
        System.err.println("mytop-container-agent: ${error.message}")
        return emptyMap()
    }
    return output.lineSequence().mapNotNull { line ->
        val id = line.substringBefore(' ')
        val state = line.substringAfter(' ', "").trim().takeIf(containerStateName::matches)
        if (id in instances && state != null) CompartmentRuntime(backend, id) to state else null
    }.toMap()
}

private val LIBVIRT_STATES = """
    import sys
    import libvirt

    expected = set(sys.argv[1:])
    connection = libvirt.openReadOnly("qemu:///session")
    try:
        if connection.getType() != "QEMU":
            raise RuntimeError("The local libvirt QEMU session is unavailable")
        states = {
            libvirt.VIR_DOMAIN_NOSTATE: "unknown",
            libvirt.VIR_DOMAIN_RUNNING: "running",
            libvirt.VIR_DOMAIN_BLOCKED: "blocked",
            libvirt.VIR_DOMAIN_PAUSED: "paused",
            libvirt.VIR_DOMAIN_SHUTDOWN: "shutting-down",
            libvirt.VIR_DOMAIN_SHUTOFF: "shutoff",
            libvirt.VIR_DOMAIN_CRASHED: "crashed",
            libvirt.VIR_DOMAIN_PMSUSPENDED: "suspended",
        }
        stats = connection.getAllDomainStats(libvirt.VIR_DOMAIN_STATS_STATE, libvirt.VIR_CONNECT_GET_ALL_DOMAINS_STATS_NOWAIT)
        for domain, values in stats:
            uuid = domain.UUIDString()
            if uuid in expected and "state.state" in values:
                print(uuid, states.get(values["state.state"], "unknown"))
    finally:
        connection.close()
""".trimIndent()
