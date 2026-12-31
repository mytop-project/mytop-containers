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
    val manager: String?,
)

internal fun discoverWorkloads(backend: CompartmentBackend, inventory: List<Compartment>): WorkloadDiscovery {
    val process = when (backend) {
        CompartmentBackend.ROOTLESS_PODMAN, CompartmentBackend.INTEGRATED_CONTAINER -> localPodmanCommand(
            // Podman versions disagree on the type of .Labels and support for .Label.
            listOf(
                "ps", "--last", (MAX_WORKLOADS + 1).toString(), "--no-trunc", "--format",
                "{{.ID}} {{.Names}}",
            ),
        )
        CompartmentBackend.LIBVIRT_QEMU_SESSION, CompartmentBackend.LIBVIRT_QEMU_SYSTEM ->
            ProcessBuilder("/usr/bin/python3", "-I", "-c", libvirtScript(LIBVIRT_DISCOVERY, backend))
    }
    val discovery = parseWorkloads(backend, inventory, readWorkloadProviderOutput(process, backend))
    if (!backend.isPodmanFamily || discovery.workloads.isEmpty()) return discovery
    // Ask Podman to filter labels. Never interpolate arbitrary label text into a line-based record.
    val boxes = checkNotNull(distroboxContainerIds { argv ->
        runProvider(argv, seconds = 5, maxBytes = MAX_PROVIDER_BYTES, removeEnvironment = listOf("CONTAINER_HOST", "CONTAINER_CONNECTION"))
    }) { "Podman could not identify Distrobox containers. Refresh the list." }
    return discovery.copy(workloads = discovery.workloads.map {
        it.copy(manager = if (it.instanceId in boxes) "distrobox" else null)
    })
}

internal fun parseWorkloads(
    backend: CompartmentBackend,
    inventory: List<Compartment>,
    output: String,
): WorkloadDiscovery {
    // The two libvirt connections are separate kinds: a domain is enrolled on the one it was found on.
    val enrolled = inventory.filter { if (backend.isPodmanFamily) it.runtime.backend.isPodmanFamily else it.runtime.backend == backend }
        .associateBy { it.runtime.instanceId }
    val records = output.lineSequence().filter { it.isNotBlank() }.mapNotNull { line ->
        val id = line.substringBefore(' ')
        val runtime = try {
            CompartmentRuntime(backend, id)
        } catch (_: IllegalArgumentException) {
            // A malformed provider row cannot be enrolled. Keep the valid rows.
            return@mapNotNull null
        }
        val fields = line.substringAfter(' ', "")
        val manager = if (backend.isPodmanFamily && fields.substringAfter(' ', "") == "distrobox") "distrobox" else null
        val name = if (backend.isPodmanFamily) fields.substringBefore(' ') else fields
        val label = name.map { character ->
            when {
                character.isISOControl() -> ' '
                Character.getType(character) == Character.FORMAT.toInt() -> ' '
                character == '\u2028' || character == '\u2029' -> ' '
                else -> character
            }
        }.joinToString("").take(128).trimEnd { Character.isHighSurrogate(it) }.trim().ifBlank { id }
        DiscoveredWorkload(id, label, enrolled[runtime.instanceId]?.id, manager)
    }.distinctBy(DiscoveredWorkload::instanceId).take(MAX_WORKLOADS + 1).toList()

    val sorted = records.take(MAX_WORKLOADS).sortedWith(compareBy<DiscoveredWorkload> { it.name.lowercase() }.thenBy { it.instanceId })
    return WorkloadDiscovery(backend, sorted, records.size > MAX_WORKLOADS)
}

internal fun readWorkloadProviderOutput(command: ProcessBuilder, backend: CompartmentBackend): String {
    val process = try {
        command.redirectError(ProcessBuilder.Redirect.INHERIT).start()
    } catch (error: IOException) {
        throw IOException("Could not launch the $backend workload provider", error)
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
        thread(name = "workload-provider-output", isDaemon = true) { output.run() }
        check(process.waitFor(5, TimeUnit.SECONDS)) { "$backend workload lookup timed out" }
        val bytes = output.get(1, TimeUnit.SECONDS)
        check(bytes.size <= MAX_PROVIDER_BYTES) { "$backend workload lookup exceeded the reply limit" }
        check(process.exitValue() == 0) { "$backend could not list local workloads. Check that the provider is installed and available." }
        bytes.decodeToString(throwOnInvalidSequence = true)
    } catch (error: InterruptedException) {
        Thread.currentThread().interrupt()
        throw IOException("$backend workload lookup was interrupted", error)
    } catch (error: ExecutionException) {
        throw IOException("Could not read the $backend workload lookup results", error)
    } catch (error: TimeoutException) {
        throw IOException("$backend workload lookup did not finish delivering results", error)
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
        if connection.getType() != "QEMU" or connection.getURI() != "qemu:///session":
            raise RuntimeError("The local libvirt QEMU session is unavailable")
        found = 0
        for domain in connection.listAllDomains(0):
            try:
                name = domain.name().replace("\n", " ").replace("\r", " ")[:128]
                instance_id = domain.UUIDString()
            except libvirt.libvirtError as error:
                if error.get_error_code() == libvirt.VIR_ERR_NO_DOMAIN:
                    continue
                raise
            print(instance_id, name)
            found += 1
            if found > $MAX_WORKLOADS:
                break
    finally:
        connection.close()
""".trimIndent()
