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

private const val MAX_WORKLOADS = 128
private const val MAX_PROVIDER_BYTES = 256 * 1024

@Serializable
internal data class WorkloadDiscovery(
    val backend: CompartmentBackend,
    val workloads: List<DiscoveredWorkload>,
    val truncated: Boolean,
)

@Serializable
internal data class DiscoveredWorkload(
    val instanceId: String,
    val name: String,
    val enrolledCompartmentId: String?,
)

internal fun discoverWorkloads(backend: CompartmentBackend, inventory: List<Compartment>): WorkloadDiscovery {
    val process = when (backend) {
        CompartmentBackend.ROOTLESS_PODMAN -> localPodmanCommand(
            listOf("ps", "--last", (MAX_WORKLOADS + 1).toString(), "--no-trunc", "--format", "{{range .}}{{.ID}} {{.Names}}\n{{end}}"),
        )
        CompartmentBackend.LIBVIRT_QEMU_SESSION -> ProcessBuilder("/usr/bin/python3", "-I", "-c", LIBVIRT_DISCOVERY)
    }
    val enrolled = inventory.associateBy(Compartment::runtime)
    val records = readDiscoveryOutput(process, backend).lineSequence().filter { it.isNotBlank() }.map { line ->
        val id = line.substringBefore(' ')
        val runtime = CompartmentRuntime(backend, id)
        val label = line.substringAfter(' ', "").map { character ->
            if (character.isISOControl() || Character.getType(character) == Character.FORMAT.toInt()) ' ' else character
        }.joinToString("").take(128).trimEnd { Character.isHighSurrogate(it) }.trim().ifBlank { id }
        DiscoveredWorkload(id, label, enrolled[runtime]?.id)
    }.distinctBy(DiscoveredWorkload::instanceId).take(MAX_WORKLOADS + 1).toList()

    val sorted = records.take(MAX_WORKLOADS).sortedWith(compareBy<DiscoveredWorkload> { it.name.lowercase() }.thenBy { it.instanceId })
    return WorkloadDiscovery(backend, sorted, records.size > MAX_WORKLOADS)
}

private fun readDiscoveryOutput(command: ProcessBuilder, backend: CompartmentBackend): String {
    val process = try {
        command.redirectError(ProcessBuilder.Redirect.INHERIT).start()
    } catch (error: IOException) {
        throw IOException("Could not launch the $backend discovery provider", error)
    }
    val output = FutureTask {
        process.inputStream.use { stream ->
            stream.readNBytes(MAX_PROVIDER_BYTES + 1).also {
                if (it.size > MAX_PROVIDER_BYTES) process.destroyForcibly()
            }
        }
    }

    return try {
        process.outputStream.close()
        thread(name = "workload-discovery-output", isDaemon = true) { output.run() }
        check(process.waitFor(5, TimeUnit.SECONDS)) { "$backend discovery timed out. Enter a runtime ID manually or retry." }
        val bytes = output.get(1, TimeUnit.SECONDS)
        check(bytes.size <= MAX_PROVIDER_BYTES) { "$backend returned too many discovery bytes. Enter a runtime ID manually." }
        check(process.exitValue() == 0) { "$backend could not list local workloads. Check that the provider is installed and available." }
        bytes.decodeToString(throwOnInvalidSequence = true)
    } catch (error: InterruptedException) {
        Thread.currentThread().interrupt()
        throw IOException("$backend discovery was interrupted", error)
    } catch (error: ExecutionException) {
        throw IOException("Could not read the $backend discovery results", error)
    } catch (error: TimeoutException) {
        throw IOException("$backend discovery did not finish delivering results", error)
    } finally {
        if (process.isAlive) process.destroyForcibly()
        output.cancel(true)
    }
}

private val LIBVIRT_DISCOVERY = """
    import sys
    import libvirt

    sys.stdout.reconfigure(encoding="utf-8")
    connection = libvirt.openReadOnly("qemu:///session")
    try:
        if connection.getType() != "QEMU":
            raise RuntimeError("The local libvirt QEMU session is unavailable")
        for domain in connection.listAllDomains(0)[:${MAX_WORKLOADS + 1}]:
            name = domain.name().replace("\n", " ").replace("\r", " ")[:128]
            print(domain.UUIDString(), name)
    finally:
        connection.close()
""".trimIndent()
