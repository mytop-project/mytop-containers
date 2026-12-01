package dev.droidtop.shared.containers.engine

/** Shared Docker and Podman option syntax and the kernel prerequisites those options may need. */
object EngineOptionRules {
    fun validWorkdir(dir: String): Boolean = dir.startsWith("/") && dir.none { it == '\n' || it == '\r' || it == '\u0000' }

    private val environmentName = Regex("[A-Za-z_][A-Za-z0-9_]*")

    /** Parse one process environment assignment, retaining empty values and any later equals signs. */
    fun environmentAssignment(argument: String): Pair<String, String>? {
        val equals = argument.indexOf('=')
        if (equals < 1 || '\u0000' in argument) return null
        val name = argument.substring(0, equals)
        if (!environmentName.matches(name)) return null
        return name to argument.substring(equals + 1)
    }

    private val needs = mapOf(
        "-m" to EngineFeature.CGROUPS,
        "--memory" to EngineFeature.CGROUPS,
        "--memory-swap" to EngineFeature.CGROUPS,
        "--memory-reservation" to EngineFeature.CGROUPS,
        "--cpus" to EngineFeature.CGROUPS,
        "-c" to EngineFeature.CGROUPS,
        "--cpu-shares" to EngineFeature.CGROUPS,
        "--cpuset-cpus" to EngineFeature.CGROUPS,
        "--pids-limit" to EngineFeature.CGROUPS,
        // Remapping ports requires a separate network.
        "-p" to EngineFeature.NETWORK_NAMESPACES,
        "--publish" to EngineFeature.NETWORK_NAMESPACES,
        "--network" to EngineFeature.NETWORK_NAMESPACES,
        "--net" to EngineFeature.NETWORK_NAMESPACES,
        "--pid" to EngineFeature.PID_NAMESPACES,
        "-h" to EngineFeature.HOSTNAME_NAMESPACES,
        "--hostname" to EngineFeature.HOSTNAME_NAMESPACES,
        "--tmpfs" to EngineFeature.MOUNT_NAMESPACES,
        "--read-only" to EngineFeature.MOUNT_NAMESPACES,
    )

    fun option(argument: String): String? = argument.substringBefore('=').takeIf { it in needs }

    fun takesValue(option: String): Boolean = option != "--read-only"

    fun mentioned(arguments: List<String>): Boolean = arguments.any { option(it) != null }

    /** Classify observed host support without claiming a backend implements or permits the option. */
    fun inspect(option: String, features: EngineFeatures?): Prerequisite? {
        val feature = needs[option] ?: return null
        val state = features?.state(feature) ?: return null
        val support = when {
            !state.kernel -> ObservedSupport.MissingInKernel
            state.usable -> ObservedSupport.ReportedUsable
            state.root == null -> ObservedSupport.PrivilegedProbeNotRun
            else -> ObservedSupport.NotUsableByProbedIdentities
        }
        return Prerequisite(feature, support)
    }

    data class Prerequisite(val feature: EngineFeature, val support: ObservedSupport)

    enum class ObservedSupport {
        MissingInKernel,
        ReportedUsable,
        PrivilegedProbeNotRun,
        NotUsableByProbedIdentities,
    }
}
