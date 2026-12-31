package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.Compartment
import dev.droidtop.shared.containers.engine.CompartmentBackend
import dev.droidtop.shared.containers.engine.CapabilityStatus
import dev.droidtop.shared.containers.engine.CompartmentRuntime
import dev.droidtop.shared.containers.engine.HostCapability
import dev.droidtop.shared.containers.engine.HostCapabilityReport
import dev.droidtop.shared.containers.engine.HomeSharing
import dev.droidtop.shared.containers.engine.ImagePull
import dev.droidtop.shared.containers.engine.IntegratedGpu
import dev.droidtop.shared.containers.engine.IntegratedNetwork
import dev.droidtop.shared.containers.engine.IntegratedSpec
import dev.droidtop.shared.containers.engine.ManagedContainer.Companion.isContainerId
import java.io.IOException
import kotlinx.serialization.Serializable

/** The user's session facts the container is wired to. */
internal data class SessionFacts(val uid: Long, val home: String, val runtimeDir: String, val waylandDisplay: String?)

@Serializable
internal sealed interface IntegratedCreateReply {
    /** The container exists and is enrolled. [shares] lists what it was created to share, in the report's own terms. */
    @Serializable
    data class Created(val compartmentId: String, val containerId: String, val shares: List<String>, val notes: List<String>) : IntegratedCreateReply

    @Serializable
    data class Refused(val reasons: List<String>) : IntegratedCreateReply

    @Serializable
    data class Failed(val reason: String) : IntegratedCreateReply
}

/** The `podman container create` arguments for [spec], or the reasons the session cannot provide what it asks for. */
internal fun integratedCreateArguments(spec: IntegratedSpec, session: SessionFacts): Pair<List<String>, List<String>> {
    val problems = mutableListOf<String>()
    val args = mutableListOf("create", "--name", spec.name, "--pull=${if (spec.pull == ImagePull.NEVER) "never" else "missing"}")
    // keep-id maps the user's UID into the container so shared files keep their owner.
    args += listOf("--userns=keep-id", "--label", "io.mytop.kind=integrated", "--security-opt", "no-new-privileges")
    when (spec.network) {
        IntegratedNetwork.DEFAULT -> Unit
        IntegratedNetwork.HOST -> args += listOf("--network", "host")
        IntegratedNetwork.NONE -> args += listOf("--network", "none")
    }
    when (spec.home) {
        HomeSharing.NONE -> Unit
        HomeSharing.READ_ONLY -> args += listOf("-v", "${session.home}:${session.home}:ro")
        HomeSharing.READ_WRITE -> args += listOf("-v", "${session.home}:${session.home}")
    }
    spec.folders.forEach { args += listOf("-v", "${it.hostPath}:${it.containerPath}${if (it.readOnly) ":ro" else ""}") }
    if (spec.display) {
        val wayland = session.waylandDisplay
        if (wayland == null || !Regex("wayland-[0-9]+").matches(wayland)) {
            problems += "display: no Wayland socket name (WAYLAND_DISPLAY) is available in this session"
        } else {
            // One socket, not the runtime directory: the session bus and the engine socket stay out.
            args += listOf("-v", "${session.runtimeDir}/$wayland:${session.runtimeDir}/$wayland", "-e", "WAYLAND_DISPLAY=$wayland")
            args += listOf("-e", "XDG_RUNTIME_DIR=${session.runtimeDir}", "-v", "/tmp/.X11-unix:/tmp/.X11-unix")
        }
    }
    if (spec.audio) {
        args += listOf("-v", "${session.runtimeDir}/pipewire-0:${session.runtimeDir}/pipewire-0", "-e", "XDG_RUNTIME_DIR=${session.runtimeDir}")
    }
    if (spec.gpu == IntegratedGpu.DRI || spec.gpu == IntegratedGpu.DRI_AND_NVIDIA_CDI) args += listOf("--device", "/dev/dri")
    if (spec.gpu == IntegratedGpu.NVIDIA_CDI || spec.gpu == IntegratedGpu.DRI_AND_NVIDIA_CDI) args += listOf("--device", "nvidia.com/gpu=all")
    spec.devices.forEach { args += listOf("--device", it) }
    spec.limits.memoryMiB?.let { args += listOf("--memory", "${it}m") }
    spec.limits.cpus?.let { args += listOf("--cpus", it.toString()) }
    spec.limits.pidsLimit?.let { args += listOf("--pids-limit", it.toString()) }
    args += listOf("--", spec.image) + spec.command
    return args to problems
}

/** What a created container will share, named as the evidence will name it, for the reply. */
internal fun declaredShares(spec: IntegratedSpec): List<String> = buildList {
    add("SHARED_HOST_KERNEL")
    if (spec.home != HomeSharing.NONE) add("SHARED_HOME_DIRECTORY")
    if (spec.folders.isNotEmpty()) add("HOST_FILESYSTEM_PASSTHROUGH")
    if (spec.display) add("SHARED_DISPLAY_SOCKET")
    if (spec.audio) add("SHARED_AUDIO_SOCKET")
    if (spec.gpu == IntegratedGpu.DRI || spec.gpu == IntegratedGpu.DRI_AND_NVIDIA_CDI) add("HOST_GPU_DRI")
    if (spec.gpu == IntegratedGpu.NVIDIA_CDI || spec.gpu == IntegratedGpu.DRI_AND_NVIDIA_CDI) add("HOST_GPU_NVIDIA")
    if (spec.gpu != IntegratedGpu.NONE || spec.devices.isNotEmpty()) add("HOST_DEVICE_NODES")
    if (spec.network == IntegratedNetwork.HOST) add("HOST_NAMESPACES")
}.distinct()

/**
 * Creates the container, then enrolls it as an integrated container. A container whose enrollment fails is removed,
 * because the daemon made it only a moment ago and nothing else knows it.
 */
internal class IntegratedProvisioner(
    private val run: (List<String>) -> ProviderOutput,
    private val enroll: (Compartment) -> String?,
) {
    fun create(spec: IntegratedSpec, compartmentId: String, session: SessionFacts, hostReady: (IntegratedSpec) -> List<String>): IntegratedCreateReply {
        val (args, problems) = integratedCreateArguments(spec, session)
        val reasons = problems + hostReady(spec)
        if (reasons.isNotEmpty()) return IntegratedCreateReply.Refused(reasons)
        val command = localPodmanCommand(args).command()
        val containerId = try {
            val out = run(command)
            if (out.exitCode != 0) return IntegratedCreateReply.Failed("Podman could not create the container. Check the image, its name and your rootless Podman setup.")
            out.stdout.trim().lines().last().trim()
        } catch (error: IOException) {
            return IntegratedCreateReply.Failed(error.message ?: "Could not run Podman")
        }
        if (!isContainerId(containerId)) return IntegratedCreateReply.Failed("Podman did not return a container ID")
        val compartment = try {
            Compartment(compartmentId, spec.name, CompartmentRuntime(CompartmentBackend.INTEGRATED_CONTAINER, containerId))
        } catch (error: IllegalArgumentException) {
            remove(containerId)
            return IntegratedCreateReply.Refused(listOf(error.message ?: "Invalid compartment"))
        }
        val failure = enroll(compartment)
        if (failure != null) {
            remove(containerId)
            return IntegratedCreateReply.Failed("$failure The new container was removed.")
        }
        val notes = buildList {
            if (spec.limits != dev.droidtop.shared.containers.engine.ResourceLimits()) {
                add("Limits bind only if your user cgroup has those controllers delegated; check `info`.")
            }
            add("Isolation: shares the host kernel and what the report lists; no guarantee is claimed.")
        }
        return IntegratedCreateReply.Created(compartmentId, containerId, declaredShares(spec), notes)
    }

    private fun remove(containerId: String) {
        try {
            run(localPodmanCommand(listOf("rm", "--force", "--", containerId)).command())
        } catch (_: IOException) {
            // Nothing more can be done; the reply already says the creation failed.
        }
    }
}

/** Host facilities the spec relies on, from the probe: a missing one refuses creation with its reason. */
internal fun integratedHostRequirements(
    report: dev.droidtop.shared.containers.engine.HostCapabilityReport,
    policyJson: String? = null,
): (IntegratedSpec) -> List<String> = { spec ->
    buildList {
        if (spec.pull == ImagePull.MISSING) {
            val trust = imageTrust(spec.image, policyJson)
            if (!mayFetch(trust, spec.acceptUnverifiedImage)) {
                add("Image ${spec.image}: ${trust.detail}. Set acceptUnverifiedImage to fetch it anyway, or pull a signed image first.")
            }
        }
        addAll(integratedDeviceProblems(report, spec))
    }
}

private val VIDEO_NODE = Regex("/dev/video[0-9]+")
private val USB_NODE = Regex("/dev/bus/usb/[0-9]{3}/[0-9]{3}")

/**
 * What stops the devices [spec] names from being attached now, judged against a fresh probe. A camera or USB node must be
 * one the probe saw open for the service user; a stale or never-granted node is refused, never dropped. Sound and
 * graphics need their own evidence. Creates nothing, so validation and creation share it.
 */
internal fun integratedDeviceProblems(report: HostCapabilityReport, spec: IntegratedSpec): List<String> = buildList {
    fun need(capability: HostCapability) {
        val e = report.evidence.firstOrNull { it.capability == capability }
        if (e?.status != CapabilityStatus.AVAILABLE) add("$capability: ${e?.detail ?: "not probed"}")
    }
    for (path in spec.devices) {
        when {
            VIDEO_NODE.matches(path) -> if (path !in report.videoNodes) add("Video device no longer accessible: $path")
            USB_NODE.matches(path) -> if (path !in report.usbNodes) add("USB device no longer accessible: $path")
            // Nodes that look like a camera or USB device but are not the exact observed forms are never passed through.
            path.startsWith("/dev/video") || path.startsWith("/dev/bus/usb") -> add("Device is not an observed camera or USB node: $path")
        }
    }
    if (spec.audio) need(HostCapability.PIPEWIRE_SOCKET)
    if (spec.gpu == IntegratedGpu.DRI || spec.gpu == IntegratedGpu.DRI_AND_NVIDIA_CDI) need(HostCapability.DRI_RENDER_NODE)
    if (spec.gpu == IntegratedGpu.NVIDIA_CDI || spec.gpu == IntegratedGpu.DRI_AND_NVIDIA_CDI) {
        need(HostCapability.NVIDIA_CDI)
        need(HostCapability.NVIDIA_DEVICE_NODES)
    }
}
