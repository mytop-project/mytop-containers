package dev.droidtop.shared.containers.engine

import kotlinx.serialization.Serializable

/** CPU, memory and process limits. Rootless limits bind only when the user's cgroup has those controllers delegated. */
@Serializable
data class ResourceLimits(val memoryMiB: Int? = null, val cpus: Double? = null, val pidsLimit: Int? = null) {
    init {
        require(memoryMiB == null || memoryMiB in 16..4_194_304) { "Use 16 MiB to 4 TiB of memory" }
        require(cpus == null || (cpus > 0.0 && cpus <= 1024.0)) { "Use more than 0 and at most 1024 CPUs" }
        require(pidsLimit == null || pidsLimit in 1..4_194_304) { "Use a process limit of 1 to 4194304" }
    }
}

@Serializable
enum class ImagePull {
    /** The image must already be in the user's store; nothing is fetched. */
    NEVER,
    /** Fetch it only when it is missing. */
    MISSING,
}

@Serializable
enum class HomeSharing { NONE, READ_ONLY, READ_WRITE }

@Serializable
enum class IntegratedGpu { NONE, DRI, NVIDIA_CDI, DRI_AND_NVIDIA_CDI }

@Serializable
enum class IntegratedNetwork {
    /** Podman's rootless default (pasta or slirp4netns): the container has its own network namespace. */
    DEFAULT,
    /** The host's network namespace. Reported as shared host namespaces. */
    HOST,
    NONE,
}

@Serializable
data class SharedFolder(val hostPath: String, val containerPath: String, val readOnly: Boolean = true) {
    init {
        requireSafeMountPath(hostPath, "Host folder")
        requireSafeMountPath(containerPath, "Container folder")
    }
}

/**
 * A distrobox-style container, described by what it shares with the host. Each sharing is explicit and is what the
 * daemon later reports as residual authority. There is deliberately no way to ask for privileged mode, host PID,
 * an engine socket or the whole runtime directory.
 */
@Serializable
data class IntegratedSpec(
    val name: String,
    val image: String,
    val pull: ImagePull = ImagePull.NEVER,
    val home: HomeSharing = HomeSharing.NONE,
    val folders: List<SharedFolder> = emptyList(),
    /** Share the Wayland socket and the X11 socket directory. */
    val display: Boolean = false,
    /** Share the PipeWire socket. */
    val audio: Boolean = false,
    val gpu: IntegratedGpu = IntegratedGpu.NONE,
    /** Further host device nodes under /dev. */
    val devices: List<String> = emptyList(),
    val network: IntegratedNetwork = IntegratedNetwork.DEFAULT,
    val limits: ResourceLimits = ResourceLimits(),
    val command: List<String> = listOf("sleep", "infinity"),
    /** Allow fetching an image the user's signature policy does not require a signature for. Only matters with [ImagePull.MISSING]. */
    val acceptUnverifiedImage: Boolean = false,
) {
    init {
        require(NAME.matches(name)) { "Use a container name of 1 to 64 letters, digits, dots, dashes or underscores" }
        require(IMAGE.matches(image) && image.length <= 255) { "Use a plain image reference" }
        require(folders.size <= 16 && devices.size <= 16) { "Share at most 16 folders and 16 devices" }
        require(devices.all { it.startsWith("/dev/") && it.length <= 128 && SAFE.matches(it) && ".." !in it }) {
            "Use device nodes under /dev"
        }
        require(command.isNotEmpty() && command.size <= 64 && command.all { it.length <= 1024 && it.none(Char::isISOControl) }) {
            "Use a command of up to 64 arguments"
        }
    }

    // Public so the generated serializer stays reachable; the patterns themselves are private.
    companion object {
        private val NAME = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}")
        // Registry host, path, tag and digest; no spaces, quotes or option-like starts.
        private val IMAGE = Regex("[a-z0-9][a-zA-Z0-9._/@:-]*")
        private val SAFE = Regex("[A-Za-z0-9_./-]+")
    }
}

/** Mount paths are joined into `-v SRC:DST:opts`, so a colon or comma would add options. */
private fun requireSafeMountPath(path: String, what: String) {
    require(path.startsWith("/") && path.length <= 4096 && path.none { it.isISOControl() || it == ':' || it == ',' } && "/../" !in "$path/") {
        "$what must be an absolute path without colons, commas, control characters or .. segments"
    }
}
