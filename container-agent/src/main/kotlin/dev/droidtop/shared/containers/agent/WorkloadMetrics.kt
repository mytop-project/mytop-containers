package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.Compartment
import dev.droidtop.shared.containers.engine.CompartmentBackend
import java.io.IOException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** One point-in-time reading. A field the provider did not give is null, never zero. */
@Serializable
internal data class WorkloadMetrics(
    val compartmentId: String,
    val cpuPercent: Double? = null,
    /** Cumulative guest CPU time, for VMs: two readings give a rate. */
    val cpuTimeNs: Long? = null,
    val memoryBytes: Long? = null,
    val pids: Int? = null,
)

@Serializable
internal data class WorkloadEvent(val compartmentId: String, val containerId: String, val status: String, val epochSeconds: Long?)

@Serializable
internal sealed interface MetricsReply {
    @Serializable
    data class Metrics(val readings: List<WorkloadMetrics>, val unavailable: List<String>) : MetricsReply

    @Serializable
    data class Events(val events: List<WorkloadEvent>, val notes: List<String>) : MetricsReply

    @Serializable
    data class Failed(val reason: String) : MetricsReply
}

private fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.content

/** `"12.5%"`, `12.5` and `"--"` to a number or null. */
internal fun parsePercent(text: String?): Double? = text?.trim()?.removeSuffix("%")?.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }

private val UNITS = mapOf(
    "b" to 1L, "kb" to 1_000L, "mb" to 1_000_000L, "gb" to 1_000_000_000L, "tb" to 1_000_000_000_000L,
    "kib" to 1_024L, "mib" to 1_048_576L, "gib" to 1_073_741_824L, "tib" to 1_099_511_627_776L,
)

/** The first size in `"1.2MB / 8GB"` as bytes, or null. Units are read case-insensitively; SI and IEC differ. */
internal fun parseUsedBytes(text: String?): Long? {
    val first = text?.substringBefore('/')?.trim() ?: return null
    val match = Regex("([0-9]+(?:\\.[0-9]+)?)\\s*([A-Za-z]*)").matchEntire(first) ?: return null
    val unit = UNITS[match.groupValues[2].ifEmpty { "b" }.lowercase()] ?: return null
    val bytes = match.groupValues[1].toDouble() * unit
    return if (bytes.isFinite() && bytes < Long.MAX_VALUE) bytes.toLong() else null
}

/** Parses `podman stats --no-stream --format json` for the enrolled Podman-family containers. */
internal fun parsePodmanStats(json: String, enrolled: List<Compartment>): List<WorkloadMetrics> {
    val array = Json.parseToJsonElement(json) as? JsonArray ?: throw IllegalArgumentException("Expected a JSON array")
    val byId = enrolled.filter { it.runtime.backend.isPodmanFamily }.associateBy { it.runtime.instanceId }
    return array.mapNotNull { element ->
        val obj = element as? JsonObject ?: return@mapNotNull null
        val id = obj["id"].text() ?: obj["ID"].text() ?: return@mapNotNull null
        // Podman prints a shortened ID unless asked not to, so match by prefix of at least 12 characters.
        val compartment = byId.entries.firstOrNull { id.length >= 12 && it.key.startsWith(id) }?.value ?: return@mapNotNull null
        WorkloadMetrics(
            compartment.id,
            cpuPercent = parsePercent(obj["cpu_percent"].text() ?: obj["CPU"].text()),
            memoryBytes = parseUsedBytes(obj["mem_usage"].text() ?: obj["MemUsage"].text()),
            pids = (obj["pids"].text() ?: obj["PIDs"].text())?.trim()?.toIntOrNull()?.takeIf { it >= 0 },
        )
    }
}

/** Parses the libvirt stats script's `uuid cpu_ns balloon_kib` lines. */
internal fun parseLibvirtStats(output: String, enrolled: List<Compartment>): List<WorkloadMetrics> {
    val byUuid = enrolled.filter { it.runtime.backend.isLibvirt }.associateBy { it.runtime.instanceId }
    return output.lineSequence().mapNotNull { line ->
        val f = line.trim().split(' ')
        if (f.size != 3) return@mapNotNull null
        val compartment = byUuid[f[0]] ?: return@mapNotNull null
        WorkloadMetrics(
            compartment.id,
            cpuTimeNs = f[1].toLongOrNull()?.takeIf { it >= 0 },
            memoryBytes = f[2].toLongOrNull()?.takeIf { it in 0..(Long.MAX_VALUE / 1024) }?.times(1024),
        )
    }.toList()
}

/** Parses `podman events --stream=false --format json` lines and keeps events for enrolled containers. */
internal fun parsePodmanEvents(output: String, enrolled: List<Compartment>): List<WorkloadEvent> {
    val byId = enrolled.filter { it.runtime.backend.isPodmanFamily }.associateBy { it.runtime.instanceId }
    return output.lineSequence().mapNotNull { line ->
        val obj = try {
            Json.parseToJsonElement(line) as? JsonObject
        } catch (_: RuntimeException) {
            null
        } ?: return@mapNotNull null
        if ((obj["Type"].text() ?: obj["type"].text()) != "container") return@mapNotNull null
        val id = obj["ID"].text() ?: obj["id"].text() ?: return@mapNotNull null
        val compartment = byId[id] ?: return@mapNotNull null
        val status = (obj["Status"].text() ?: obj["status"].text())?.takeIf { Regex("[a-z-]{1,32}").matches(it) } ?: return@mapNotNull null
        WorkloadEvent(compartment.id, id, status, obj["time"].text()?.toLongOrNull())
    }.toList()
}

internal class WorkloadObserver(
    private val run: (List<String>) -> ProviderOutput,
) {
    fun metrics(enrolled: List<Compartment>): MetricsReply {
        val readings = mutableListOf<WorkloadMetrics>()
        val missing = mutableListOf<String>()
        val podman = enrolled.filter { it.runtime.backend.isPodmanFamily }
        if (podman.isNotEmpty()) {
            val out = try {
                run(localPodmanImageCommand(listOf("stats", "--no-stream", "--format", "json", "--") + podman.map { it.runtime.instanceId }))
            } catch (_: IOException) {
                null
            }
            val parsed = if (out != null && out.exitCode == 0) runCatching { parsePodmanStats(out.stdout, enrolled) }.getOrNull() else null
            if (parsed == null) missing += podman.map { it.id } else readings += parsed
        }
        // One query per libvirt connection: the user session and the system daemon are asked separately.
        for ((connection, vms) in enrolled.filter { it.runtime.backend.isLibvirt }.groupBy { it.runtime.backend.libvirtConnection!! }) {
            val out = try {
                run(listOf("/usr/bin/python3", "-I", "-c", libvirtScript(STATS_SCRIPT, connection)) + vms.map { it.runtime.instanceId })
            } catch (_: IOException) {
                null
            }
            if (out == null || out.exitCode != 0) missing += vms.map { it.id } else readings += parseLibvirtStats(out.stdout, enrolled)
        }
        // Anything enrolled that produced no reading is listed, so a stopped workload is not shown as idle.
        missing += enrolled.map { it.id }.filter { id -> readings.none { it.compartmentId == id } && id !in missing }
        return MetricsReply.Metrics(readings.sortedBy { it.compartmentId }, missing.distinct().sorted())
    }

    fun events(enrolled: List<Compartment>, sinceSeconds: Int): MetricsReply {
        require(sinceSeconds in 1..86_400) { "Use 1 to 86400 seconds" }
        val out = try {
            run(localPodmanImageCommand(listOf("events", "--since", "${sinceSeconds}s", "--stream=false", "--format", "json")))
        } catch (error: IOException) {
            return MetricsReply.Failed(error.message ?: "Could not run Podman")
        }
        if (out.exitCode != 0) return MetricsReply.Failed("Podman could not read its events. Check the event log backend.")
        return MetricsReply.Events(
            parsePodmanEvents(out.stdout, enrolled),
            listOf("Container events only. VM lifecycle changes are not recorded retroactively; poll compartment-statuses for them."),
        )
    }

    private companion object {
        val STATS_SCRIPT = """
            import sys
            import libvirt

            expected = set(sys.argv[1:])
            connection = libvirt.openReadOnly("qemu:///session")
            try:
                if connection.getType() != "QEMU" or connection.getURI() != "qemu:///session":
                    raise RuntimeError("The local libvirt QEMU session is unavailable")
                flags = libvirt.VIR_CONNECT_GET_ALL_DOMAINS_STATS_ACTIVE | libvirt.VIR_CONNECT_GET_ALL_DOMAINS_STATS_NOWAIT
                stats = connection.getAllDomainStats(libvirt.VIR_DOMAIN_STATS_CPU_TOTAL | libvirt.VIR_DOMAIN_STATS_BALLOON, flags)
                for domain, values in stats:
                    try:
                        uuid = domain.UUIDString()
                    except libvirt.libvirtError:
                        continue
                    if uuid in expected and "cpu.time" in values and "balloon.current" in values:
                        print(uuid, values["cpu.time"], values["balloon.current"])
            finally:
                connection.close()
        """.trimIndent()
    }
}
