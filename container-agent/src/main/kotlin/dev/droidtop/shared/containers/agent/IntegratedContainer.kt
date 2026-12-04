package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.CompartmentResidualAuthority
import dev.droidtop.shared.containers.engine.CompartmentResidualAuthority.*
import dev.droidtop.shared.containers.engine.ContainerLifecycleReply
import java.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull

/**
 * A distrobox-style container. Lifecycle is the rootless Podman provider's; what differs is the evidence: the
 * daemon reads the container's own configuration and reports each thing it shares with the host. It never reports
 * an effective guarantee, because nothing here enforces one.
 */
internal class IntegratedContainer(
    allowedId: String,
    private val inner: ManagedContainerBackend = RootlessPodman(allowedId),
    private val readConfiguration: (String) -> String? = ::readPodmanConfiguration,
    private val home: String = System.getProperty("user.home") ?: "/",
    private val runtimeDir: String? = System.getenv("XDG_RUNTIME_DIR")?.takeIf { it.startsWith("/") },
) : ManagedContainerBackend by inner {
    override fun inspectRuntime(): BackendInspection {
        val base = inner.inspectRuntime()
        val observation = base.observation ?: return base
        val shared = readConfiguration(allowedId)?.let {
            try {
                integratedResidualAuthority(it, home, runtimeDir)
            } catch (_: RuntimeException) {
                null
            }
        } ?: setOf(SHARED_HOST_KERNEL, HOST_INTEGRATION_UNVERIFIED)
        // The container's configuration holds from creation on, so it is both the plan and, when running, the fact.
        val running = observation.state == "running" || observation.state == "paused"
        return base.copy(
            observation = observation.copy(
                residualAuthority = if (running) observation.residualAuthority + shared else observation.residualAuthority,
                plannedResidualAuthority = observation.plannedResidualAuthority + shared,
            ),
        )
    }

    override fun resume(requirements: Set<dev.droidtop.shared.containers.engine.CompartmentGuarantee>): ContainerLifecycleReply =
        // An integrated container cannot enforce any guarantee, so a requirement is refused outright.
        if (requirements.isNotEmpty()) {
            ContainerLifecycleReply.Unavailable("An integrated container cannot enforce the required isolation guarantees")
        } else {
            inner.resume(requirements)
        }
}

internal fun readPodmanConfiguration(containerId: String): String? = try {
    val command = localPodmanCommand(listOf("inspect", "--format", "json", "--", containerId)).command()
    runProvider(command, null, 10, 1024 * 1024, listOf("CONTAINER_HOST", "CONTAINER_CONNECTION")).takeIf { it.exitCode == 0 }?.stdout
} catch (_: IOException) {
    null
}

private fun JsonElement?.obj() = this as? JsonObject
private fun JsonElement?.list(): List<JsonElement> = (this as? JsonArray).orEmpty()
private fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonElement?.flag(): Boolean = (this as? JsonPrimitive)?.booleanOrNull == true

/**
 * What the container shares with the host, from `podman inspect` JSON. [home] is the user's home directory and
 * [runtimeDir] their `/run/user/UID`. Pure; unknown shapes simply contribute nothing, and the caller adds
 * [HOST_INTEGRATION_UNVERIFIED] when no configuration could be read at all.
 */
internal fun integratedResidualAuthority(inspectJson: String, home: String, runtimeDir: String?): Set<CompartmentResidualAuthority> {
    val root = Json.parseToJsonElement(inspectJson).let { if (it is JsonArray) it.firstOrNull() else it }.obj()
        ?: throw IllegalArgumentException("Expected a container object")
    val found = mutableSetOf(SHARED_HOST_KERNEL)
    val host = root["HostConfig"].obj()

    for (mount in root["Mounts"].list()) {
        val m = mount.obj() ?: continue
        if (m["Type"].text() != "bind") continue
        val source = m["Source"].text() ?: continue
        found += classifyBind(source, home, runtimeDir)
    }
    for (device in host?.get("Devices").list()) {
        val path = device.obj()?.get("PathOnHost").text() ?: continue
        found += classifyDevice(path)
    }
    // Podman keeps the command line it was created with, which is where CDI device names and --gpus survive.
    val create = root["Config"].obj()?.get("CreateCommand").list().mapNotNull { it.text() }
    create.forEachIndexed { i, arg ->
        val value = when {
            arg == "--device" -> create.getOrNull(i + 1)
            arg.startsWith("--device=") -> arg.removePrefix("--device=")
            arg.startsWith("--gpus") -> "nvidia.com/gpu"
            else -> null
        } ?: return@forEachIndexed
        found += classifyDevice(value.substringBefore(':'))
    }
    if (host?.get("Privileged").flag()) found += PRIVILEGED_CONTAINER
    if (listOf("NetworkMode", "PidMode", "IpcMode", "UTSMode", "CgroupMode").any { host?.get(it).text() == "host" }) found += HOST_NAMESPACES
    val security = host?.get("SecurityOpt").list().mapNotNull { it.text() }
    if (security.any { it == "label=disable" || it.endsWith("=unconfined") }) found += RELAXED_CONFINEMENT
    if (host?.get("CapAdd").list().mapNotNull { it.text() }.any { it.removePrefix("CAP_") in setOf("SYS_ADMIN", "ALL") }) found += RELAXED_CONFINEMENT
    return found
}

private fun classifyDevice(path: String): Set<CompartmentResidualAuthority> = when {
    path.startsWith("nvidia.com/") -> setOf(HOST_GPU_NVIDIA, HOST_DEVICE_NODES)
    path.startsWith("/dev/nvidia") -> setOf(HOST_GPU_NVIDIA, HOST_DEVICE_NODES)
    path == "/dev/dri" || path.startsWith("/dev/dri/") -> setOf(HOST_GPU_DRI, HOST_DEVICE_NODES)
    else -> setOf(HOST_DEVICE_NODES)
}

private fun classifyBind(source: String, home: String, runtimeDir: String?): Set<CompartmentResidualAuthority> {
    fun under(dir: String) = source == dir || source.startsWith("${dir.trimEnd('/')}/")
    val found = mutableSetOf<CompartmentResidualAuthority>()
    val runtime = runtimeDir?.trimEnd('/')
    when {
        // The whole runtime directory carries the display, audio, the session bus and the engine socket.
        runtime != null && source.trimEnd('/') == runtime ->
            found += setOf(SHARED_USER_RUNTIME_DIR, SHARED_DISPLAY_SOCKET, SHARED_AUDIO_SOCKET, CONTAINER_ENGINE_SOCKET)
        runtime != null && under(runtime) -> {
            val name = source.removePrefix("$runtime/").substringBefore('/')
            when {
                name.startsWith("wayland-") -> found += SHARED_DISPLAY_SOCKET
                name.startsWith("pipewire-") || name == "pulse" -> found += SHARED_AUDIO_SOCKET
                name == "podman" || name == "docker.sock" -> found += CONTAINER_ENGINE_SOCKET
                else -> found += HOST_FILESYSTEM_PASSTHROUGH
            }
        }
        under("/tmp/.X11-unix") -> found += SHARED_DISPLAY_SOCKET
        source == "/dev" || source.startsWith("/dev/") -> found += classifyDevice(source)
        source == "/run/podman/podman.sock" || source == "/var/run/docker.sock" || source == "/run/docker.sock" ->
            found += CONTAINER_ENGINE_SOCKET
        // The home directory itself, or a parent of it, hands over every dotfile and credential in it.
        source.trimEnd('/').let { it.isEmpty() || it == home.trimEnd('/') || home.startsWith("$it/") } -> found += setOf(SHARED_HOME_DIRECTORY, HOST_FILESYSTEM_PASSTHROUGH)
        else -> found += HOST_FILESYSTEM_PASSTHROUGH
    }
    return found
}
