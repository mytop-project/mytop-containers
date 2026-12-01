package dev.droidtop.shared.containers.engine

/** Interprets entries a host already read from procfs and cgroupfs. */
object LinuxKernelFacts {
    fun supports(feature: EngineFeature, namespaces: Set<String>, filesystems: String): Boolean = when (feature) {
        EngineFeature.USER_NAMESPACES -> "user" in namespaces
        EngineFeature.MOUNT_NAMESPACES -> "mnt" in namespaces
        EngineFeature.PID_NAMESPACES -> "pid" in namespaces
        EngineFeature.NETWORK_NAMESPACES -> "net" in namespaces
        EngineFeature.HOSTNAME_NAMESPACES -> "uts" in namespaces
        EngineFeature.CGROUPS -> "cgroup2" in filesystemNames(filesystems)
        EngineFeature.OVERLAYFS -> "overlay" in filesystemNames(filesystems)
    }

    /** Names listed in /proc/filesystems. */
    fun filesystemNames(text: String): Set<String> =
        text.lineSequence().mapNotNull { line -> line.trim().split(Whitespace).lastOrNull()?.takeIf { it.isNotEmpty() } }.toSet()

    /** The controllers listed in a cgroup.controllers file. */
    fun parseControllers(text: String): List<String> = text.trim().split(Whitespace).filter { it.isNotEmpty() }

    /** Candidate controller files for this process's unified cgroup, most specific mount first. */
    fun cgroup2ControllerPaths(membership: String, mountInfo: String): List<String> {
        val group = membership.lineSequence().firstOrNull { it.startsWith("0::") }
            ?.removePrefix("0::")?.takeIf(::isAbsoluteCleanPath) ?: return emptyList()
        return mountInfo.lineSequence().mapNotNull { line ->
            val separator = line.indexOf(" - ")
            if (separator < 0 || line.substring(separator + 3).substringBefore(' ') != "cgroup2") {
                return@mapNotNull null
            }
            val fields = line.substring(0, separator).split(' ')
            val root = fields.getOrNull(3)?.let(::decodeMountPath)
                ?.takeIf(::isAbsoluteCleanPath) ?: return@mapNotNull null
            val mount = fields.getOrNull(4)?.let(::decodeMountPath)
                ?.takeIf(::isAbsoluteCleanPath) ?: return@mapNotNull null
            val suffix = when {
                root == "/" -> group
                group == root -> ""
                group.startsWith("$root/") -> group.removePrefix(root)
                else -> return@mapNotNull null
            }
            root.length to (mount.trimEnd('/') + suffix.trimEnd('/') + "/cgroup.controllers")
        }.sortedByDescending { it.first }.map { it.second }.distinct().toList()
    }

    private fun isAbsoluteCleanPath(path: String): Boolean =
        path.startsWith('/') && path.split('/').none { it == "." || it == ".." }

    private fun decodeMountPath(path: String): String = MountEscape.replace(path) {
        it.value.substring(1).toInt(8).toChar().toString()
    }

    private val Whitespace = Regex("\\s+")
    private val MountEscape = Regex("""\\(?:040|011|012|134)""")
}
