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

    private val Whitespace = Regex("\\s+")
}
