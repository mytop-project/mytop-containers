package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.LinuxKernelFacts
import dev.droidtop.shared.containers.engine.ResourceCpuAccounting
import dev.droidtop.shared.containers.engine.ResourceMemoryEvents
import dev.droidtop.shared.containers.engine.ResourceObservationAuthority
import dev.droidtop.shared.containers.engine.ResourceObservationReport
import dev.droidtop.shared.containers.engine.ResourceObservationScope
import dev.droidtop.shared.containers.engine.ResourcePressureAccounting
import dev.droidtop.shared.containers.engine.ResourcePressureSample
import dev.droidtop.shared.containers.engine.ResourceReading
import dev.droidtop.shared.containers.engine.ResourceReadingReason
import dev.droidtop.shared.containers.engine.ResourceReadingState
import dev.droidtop.shared.containers.engine.ResourceScopeAvailability
import dev.droidtop.shared.containers.engine.ResourceWorkloadKind
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes

internal const val RESOURCE_OBSERVATIONS = "resource-observations"

private const val MAX_COUNTER_BYTES = 16 * 1024
private const val MAX_MOUNTINFO_BYTES = 1024 * 1024
private val whitespace = Regex("\\s+")

internal enum class CgroupCounter(val filename: String) {
    CPU("cpu.stat"), CPU_WEIGHT("cpu.weight"), MEMORY_EVENTS("memory.events"), MEMORY_CURRENT("memory.current"),
    MEMORY_MAX("memory.max"), MEMORY_SWAP_MAX("memory.swap.max"), MEMORY_SWAP_CURRENT("memory.swap.current"),
    CPU_PRESSURE("cpu.pressure"), MEMORY_PRESSURE("memory.pressure"), IO_PRESSURE("io.pressure"),
}

/** Only the provider constructs a reader for a scope it has established. No paths are accepted on the IPC. */
internal interface CgroupCounterReader {
    fun read(counter: CgroupCounter): ResourceReading<String>
    fun readInit(counter: CgroupCounter): ResourceReading<String> = ResourceReading.unavailable(ResourceReadingReason.EXECUTION_BINDING_UNVERIFIED)
    fun stillCurrent(): Boolean
}

internal sealed interface CurrentCgroup {
    data class Bound(val reader: CgroupCounterReader) : CurrentCgroup
    data class Missing(val reason: ResourceReadingReason, val unsupported: Boolean = false) : CurrentCgroup
}

private fun workloadScopes(): List<ResourceScopeAvailability> = ResourceWorkloadKind.entries.map { kind ->
    ResourceScopeAvailability(
        kind,
        ResourceReadingState.UNAVAILABLE,
        if (kind == ResourceWorkloadKind.SYSTEM_SERVICE) ResourceReadingReason.SYSTEM_AUTHORITY_REQUIRED
        else ResourceReadingReason.EXECUTION_BINDING_UNVERIFIED,
    )
}

private fun emptyResourceObservations(reason: ResourceReadingReason, unsupported: Boolean,
    scope: ResourceObservationScope = ResourceObservationScope.CURRENT_DAEMON_CGROUP_AGGREGATE): ResourceObservationReport {
    fun <T> absent(): ResourceReading<T> =
        if (unsupported) ResourceReading.unsupported(reason) else ResourceReading.unavailable(reason)
    return ResourceObservationReport(
        scope, ResourceObservationAuthority.READ_ONLY,
        absent(), absent(), absent(), absent(), absent(), absent(),
        if (scope == ResourceObservationScope.CURRENT_DAEMON_CGROUP_AGGREGATE) workloadScopes() else emptyList(),
    )
}

internal fun collectResourceObservations(cgroup: CurrentCgroup,
    scope: ResourceObservationScope = ResourceObservationScope.CURRENT_DAEMON_CGROUP_AGGREGATE): ResourceObservationReport {
    if (cgroup is CurrentCgroup.Missing) return emptyResourceObservations(cgroup.reason, cgroup.unsupported, scope)
    val reader = (cgroup as CurrentCgroup.Bound).reader
    if (!reader.stillCurrent()) return emptyResourceObservations(ResourceReadingReason.MEMBERSHIP_CHANGED, false, scope)
    val report = ResourceObservationReport(
        scope, ResourceObservationAuthority.READ_ONLY,
        reader.read(CgroupCounter.CPU).parse(::parseCpuAccounting),
        reader.read(CgroupCounter.MEMORY_EVENTS).parse(::parseMemoryEvents),
        reader.read(CgroupCounter.MEMORY_CURRENT).parse { it.trim().nonnegativeLong() },
        reader.read(CgroupCounter.CPU_PRESSURE).parse(::parsePressureAccounting),
        reader.read(CgroupCounter.MEMORY_PRESSURE).parse(::parsePressureAccounting),
        reader.read(CgroupCounter.IO_PRESSURE).parse(::parsePressureAccounting),
        if (scope == ResourceObservationScope.CURRENT_DAEMON_CGROUP_AGGREGATE) workloadScopes() else emptyList(),
    )
    // Membership and directory identity are checked before and after the batch.
    return if (reader.stillCurrent()) report else emptyResourceObservations(ResourceReadingReason.MEMBERSHIP_CHANGED, false, scope)
}

private fun <T : Any> ResourceReading<String>.parse(parser: (String) -> T?): ResourceReading<T> =
    when (state) {
        ResourceReadingState.OBSERVED -> value?.let(parser)?.let { ResourceReading.observed(it) }
            ?: ResourceReading.unavailable(ResourceReadingReason.MALFORMED_COUNTER)
        ResourceReadingState.UNAVAILABLE -> ResourceReading.unavailable(checkNotNull(reason))
        ResourceReadingState.UNSUPPORTED -> ResourceReading.unsupported(checkNotNull(reason))
    }

private fun String.nonnegativeLong(): Long? = takeIf { it.isNotEmpty() && it.all { c -> c in '0'..'9' } }?.toLongOrNull()

/** Ignore unrecognized future kernel keys; a duplicate or malformed recognized field refuses the reading. */
private fun parseCounters(text: String, expected: Set<String>): Map<String, Long>? {
    val result = mutableMapOf<String, Long>()
    for (line in text.lineSequence().filter { it.isNotBlank() }) {
        val fields = line.trim().split(whitespace)
        val key = fields[0]
        if (key !in expected) continue
        if (fields.size != 2 || key in result) return null
        result[key] = fields[1].nonnegativeLong() ?: return null
    }
    return result.takeIf { it.isNotEmpty() }
}

internal fun parseCpuAccounting(text: String): ResourceCpuAccounting? {
    val values = parseCounters(text, setOf("usage_usec", "user_usec", "system_usec", "nr_periods", "nr_throttled", "throttled_usec")) ?: return null
    return ResourceCpuAccounting(values["usage_usec"] ?: return null, values["user_usec"], values["system_usec"], values["nr_periods"],
        values["nr_throttled"], values["throttled_usec"])
}

internal fun parseMemoryEvents(text: String): ResourceMemoryEvents? {
    val values = parseCounters(text, setOf("low", "high", "max", "oom", "oom_kill", "oom_group_kill")) ?: return null
    return ResourceMemoryEvents(values["low"], values["high"], values["max"], values["oom"], values["oom_kill"], values["oom_group_kill"])
}

internal fun parsePressureAccounting(text: String): ResourcePressureAccounting? {
    val samples = mutableMapOf<String, ResourcePressureSample>()
    for (line in text.lineSequence().filter { it.isNotBlank() }) {
        val fields = line.trim().split(whitespace)
        val kind = fields[0]
        if (kind !in setOf("some", "full")) continue
        if (kind in samples) return null
        val values = mutableMapOf<String, String>()
        for (field in fields.drop(1)) {
            val key = field.substringBefore('=')
            if (key !in setOf("avg10", "avg60", "avg300", "total")) continue
            if ('=' !in field || key in values) return null
            values[key] = field.substringAfter('=')
        }
        fun percent(key: String): Double? = values[key]?.toDoubleOrNull()?.takeIf { it.isFinite() && it in 0.0..100.0 }
        samples[kind] = ResourcePressureSample(
            percent("avg10") ?: return null, percent("avg60") ?: return null, percent("avg300") ?: return null,
            values["total"]?.nonnegativeLong() ?: return null,
        )
    }
    return if (samples.isEmpty()) null else ResourcePressureAccounting(samples["some"], samples["full"])
}

private fun readBounded(path: Path, cap: Int): String =
    Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use {
        val bytes = it.readNBytes(cap + 1)
        if (bytes.size > cap) throw IOException("The kernel reading exceeded its expected size")
        bytes.toString(Charsets.UTF_8)
    }

private val membershipPath = Path.of("/proc/self/cgroup")
private val mountInfoPath = Path.of("/proc/self/mountinfo")

private fun hasCgroup2Mount(text: String): Boolean =
    text.lineSequence().any { it.substringAfter(" - ", "").substringBefore(' ') == "cgroup2" }

/** Do not follow aliases out of the mount or mistake a different filesystem for cgroup v2. */
private fun cgroupIdentity(directory: Path): Any? = runCatching {
    if (!directory.isAbsolute || directory.normalize() != directory || directory.toRealPath() != directory ||
        Files.getFileStore(directory).type() != "cgroup2") return null
    val attrs = Files.readAttributes(directory, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    if (attrs.isDirectory) attrs.fileKey() else null
}.getOrNull()

/** Only the kernel's own membership and mountinfo can select a live scope. */
internal fun observeCurrentCgroup(): CurrentCgroup {
    val membership: String
    val mounts: String
    try {
        membership = readBounded(membershipPath, MAX_COUNTER_BYTES)
        mounts = readBounded(mountInfoPath, MAX_MOUNTINFO_BYTES)
    } catch (_: IOException) {
        return CurrentCgroup.Missing(ResourceReadingReason.CURRENT_CGROUP_NOT_VISIBLE)
    } catch (_: SecurityException) {
        return CurrentCgroup.Missing(ResourceReadingReason.CURRENT_CGROUP_NOT_VISIBLE)
    }
    if (!hasCgroup2Mount(mounts)) return CurrentCgroup.Missing(ResourceReadingReason.CGROUP_V2_NOT_MOUNTED, unsupported = true)
    // Existing parser rejects relative traversal and decodes kernel mount escapes.
    // A namespace whose membership is outside its visible mounts must not fall back to the root.
    val candidates = LinuxKernelFacts.cgroup2ControllerPaths(membership, mounts)
    val bound = candidates.firstNotNullOfOrNull { candidate ->
        val directory = runCatching { Path.of(candidate).parent }.getOrNull() ?: return@firstNotNullOfOrNull null
        cgroupIdentity(directory)?.let { directory to it }
    } ?: return CurrentCgroup.Missing(ResourceReadingReason.CURRENT_CGROUP_NOT_VISIBLE)
    return CurrentCgroup.Bound(object : CgroupCounterReader {
        override fun stillCurrent(): Boolean = runCatching {
            readBounded(membershipPath, MAX_COUNTER_BYTES) == membership &&
                LinuxKernelFacts.cgroup2ControllerPaths(membership, readBounded(mountInfoPath, MAX_MOUNTINFO_BYTES)) == candidates &&
                cgroupIdentity(bound.first) == bound.second
        }.getOrDefault(false)

        override fun read(counter: CgroupCounter): ResourceReading<String> = try {
            ResourceReading.observed(readBounded(bound.first.resolve(counter.filename), MAX_COUNTER_BYTES))
        } catch (_: NoSuchFileException) {
            ResourceReading.unsupported(ResourceReadingReason.COUNTER_NOT_EXPOSED)
        } catch (_: IOException) {
            ResourceReading.unavailable(ResourceReadingReason.COUNTER_UNREADABLE)
        } catch (_: SecurityException) {
            ResourceReading.unavailable(ResourceReadingReason.COUNTER_UNREADABLE)
        }
    })
}


private fun unifiedMembership(text: String): String? {
    val lines = text.lineSequence().filter { it.startsWith("0::") }.toList()
    return lines.singleOrNull()?.removePrefix("0::")?.takeIf(::cleanAbsoluteCgroupPath)
}

internal fun cleanAbsoluteCgroupPath(path: String): Boolean =
    path == "/" || (path.startsWith('/') && path.length <= 4096 &&
        path.drop(1).split('/').all { it.isNotEmpty() && it != "." && it != ".." &&
            it.none { c -> c.isWhitespace() || c.isISOControl() } })

/** A provider scope must name this exact container. Shared or custom parent groups are not proof. */
internal fun validPodmanCgroupPath(containerId: String, path: String): Boolean =
    dev.droidtop.shared.containers.engine.ManagedContainer.isContainerId(containerId) &&
        cleanAbsoluteCgroupPath(path) &&
        path.substringAfterLast('/') in setOf("libpod-$containerId.scope", "libpod-$containerId", containerId)

internal fun membershipWithinPodmanScope(scope: String, membership: String): Boolean =
    cleanAbsoluteCgroupPath(scope) && scope != "/" && cleanAbsoluteCgroupPath(membership) &&
        (membership == scope || membership.startsWith("$scope/"))

/** Read the provider's dedicated cgroup aggregate, never the daemon's or an arbitrary client's path. */
internal fun bindPodmanCgroup(containerId: String, execution: PodmanResourceIdentity): CurrentCgroup {
    val cgroup = execution.cgroupPath
    if (!validPodmanCgroupPath(containerId, cgroup) || execution.pid <= 0) {
        return CurrentCgroup.Missing(ResourceReadingReason.EXECUTION_BINDING_UNVERIFIED)
    }
    val proc = Path.of("/proc", execution.pid.toString(), "cgroup")
    val membership: String
    val daemonMembership: String
    val mounts: String
    try {
        membership = readBounded(proc, MAX_COUNTER_BYTES)
        daemonMembership = readBounded(membershipPath, MAX_COUNTER_BYTES)
        mounts = readBounded(mountInfoPath, MAX_MOUNTINFO_BYTES)
    } catch (_: IOException) {
        return CurrentCgroup.Missing(ResourceReadingReason.EXECUTION_BINDING_UNVERIFIED)
    } catch (_: SecurityException) {
        return CurrentCgroup.Missing(ResourceReadingReason.EXECUTION_BINDING_UNVERIFIED)
    }
    val actual = unifiedMembership(membership)
    val daemon = unifiedMembership(daemonMembership)
    if (actual == null || !membershipWithinPodmanScope(cgroup, actual) ||
        daemon == null || membershipWithinPodmanScope(cgroup, daemon)) {
        return CurrentCgroup.Missing(ResourceReadingReason.EXECUTION_BINDING_UNVERIFIED)
    }
    if (!hasCgroup2Mount(mounts)) return CurrentCgroup.Missing(ResourceReadingReason.CGROUP_V2_NOT_MOUNTED, true)
    // The init process can live in the scope's /container subgroup. Read its provider-owned aggregate.
    val candidates = LinuxKernelFacts.cgroup2ControllerPaths("0::$cgroup", mounts)
    val matched = candidates.mapNotNull { candidate ->
        val directory = runCatching { Path.of(candidate).parent }.getOrNull() ?: return@mapNotNull null
        cgroupIdentity(directory)?.let { directory to it }
    }
    // Multiple views may represent the exact same directory. Refuse conflicting identities.
    val bound = matched.firstOrNull()
        ?: return CurrentCgroup.Missing(ResourceReadingReason.CURRENT_CGROUP_NOT_VISIBLE)
    if (matched.any { it.second != bound.second }) {
        return CurrentCgroup.Missing(ResourceReadingReason.EXECUTION_BINDING_UNVERIFIED)
    }
    // Resolve the init's independently reported subgroup inside the proven provider scope.
    val initDirectory = bound.first.resolve(actual.removePrefix(cgroup).trimStart('/'))
    val initIdentity = cgroupIdentity(initDirectory)
    return CurrentCgroup.Bound(object : CgroupCounterReader {
        override fun stillCurrent(): Boolean = runCatching {
            readBounded(proc, MAX_COUNTER_BYTES) == membership &&
                readBounded(membershipPath, MAX_COUNTER_BYTES) == daemonMembership &&
                LinuxKernelFacts.cgroup2ControllerPaths("0::$cgroup", readBounded(mountInfoPath, MAX_MOUNTINFO_BYTES)) == candidates &&
                cgroupIdentity(bound.first) == bound.second &&
                (initIdentity == null || cgroupIdentity(initDirectory) == initIdentity)
        }.getOrDefault(false)

        override fun read(counter: CgroupCounter): ResourceReading<String> = readCounter(bound.first, counter)
        override fun readInit(counter: CgroupCounter): ResourceReading<String> =
            if (initIdentity == null) ResourceReading.unavailable(ResourceReadingReason.CURRENT_CGROUP_NOT_VISIBLE)
            else readCounter(initDirectory, counter)

        private fun readCounter(directory: Path, counter: CgroupCounter): ResourceReading<String> = try {
            ResourceReading.observed(readBounded(directory.resolve(counter.filename), MAX_COUNTER_BYTES))
        } catch (_: NoSuchFileException) {
            ResourceReading.unsupported(ResourceReadingReason.COUNTER_NOT_EXPOSED)
        } catch (_: IOException) {
            ResourceReading.unavailable(ResourceReadingReason.COUNTER_UNREADABLE)
        } catch (_: SecurityException) {
            ResourceReading.unavailable(ResourceReadingReason.COUNTER_UNREADABLE)
        }
    })
}
