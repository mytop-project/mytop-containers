package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.Compartment
import dev.droidtop.shared.containers.engine.CompartmentBackend
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** The desktop surface's view of the daemon (apiVersion 1). See docs/lavender-containers-desktop-design.md. */
internal const val DESKTOP_API_VERSION = 1
internal const val DESKTOP_STATE_UNAVAILABLE = "unavailable"

/** The desktop API has its own encoder: it is new, so nothing strict and older reads it. */
internal val desktopJson = Json { encodeDefaults = true }

@Serializable
internal enum class DesktopAction { START, STOP, PAUSE, RESUME, FORCE_STOP }

/** One workload as the applet and the settings page show it. Everything here is derived from daemon state. */
@Serializable
internal data class DesktopWorkload(
    val id: String,
    val name: String,
    val kind: CompartmentBackend,
    /** The runtime ID the lifecycle verbs require to confirm they act on the enrolled workload. */
    val instanceId: String,
    val group: String?,
    /** The observed provider state, or unavailable if the provider could not confirm it. */
    val state: String?,
    /** Only the actions the daemon would accept in [state]. An unobserved or transitional state offers none. */
    val actions: Set<DesktopAction>,
    /** A viewer can be opened now: a VM that is running. */
    val display: Boolean,
    val console: Boolean,
    /** The daemon can export applications from this workload through a supported operation. */
    val exportable: Boolean,
)

@Serializable
internal data class DesktopSnapshot(
    /** Pass this back as SINCE. */
    val cursor: Long,
    /** The client's cursor was not usable (daemon restarted or events were dropped): rely on [workloads] only. */
    val reset: Boolean,
    val workloads: List<DesktopWorkload>,
    val events: List<DesktopEvent>,
)

internal fun actionsFor(state: String?): Set<DesktopAction> = when (state) {
    "running" -> setOf(DesktopAction.STOP, DesktopAction.PAUSE)
    // Podman refuses to stop a paused container, so a paused workload offers only Resume; stopping follows.
    "paused" -> setOf(DesktopAction.RESUME)
    "suspended" -> setOf(DesktopAction.RESUME, DesktopAction.STOP)
    "exited", "stopped", "shutoff", "created", "configured", "crashed" -> setOf(DesktopAction.START)
    // Unknown, blocked, stopping, shutting-down and any state we do not name: offer nothing rather than guess.
    else -> emptySet()
}

/** A VM can be powered off without the guest's help while it exists as a running or stuck domain. Containers have Stop. */
internal fun forceStopOffered(kind: CompartmentBackend, state: String?): Boolean =
    kind == CompartmentBackend.LIBVIRT_QEMU_SESSION && state in setOf("running", "paused", "shutting-down", "blocked", "suspended")

internal fun desktopWorkloads(entries: List<Compartment>, statuses: List<CompartmentStatus>): List<DesktopWorkload> {
    val byId = statuses.associateBy { it.id }
    return entries.map { compartment ->
        val state = byId[compartment.id]?.state ?: DESKTOP_STATE_UNAVAILABLE
        val vmRunning = compartment.runtime.backend == CompartmentBackend.LIBVIRT_QEMU_SESSION && state == "running"
        DesktopWorkload(
            id = compartment.id,
            name = compartment.name,
            kind = compartment.runtime.backend,
            instanceId = compartment.runtime.instanceId,
            group = compartment.group,
            state = state,
            actions = actionsFor(state) + (if (forceStopOffered(compartment.runtime.backend, state)) setOf(DesktopAction.FORCE_STOP) else emptySet()),
            display = vmRunning,
            console = vmRunning,
            // No native export/discovery operation or launch shim exists yet. Existing Distrobox-exported
            // desktop entries are read separately by the desktop and do not grant the daemon this capability.
            exportable = false,
        )
    }
}

@Serializable
internal data class DesktopOperationInfo(val name: String, val privileged: Boolean, val polkitAction: String?)

@Serializable
internal data class DesktopCapabilities(val apiVersion: Int, val operations: List<DesktopOperationInfo>, val authorization: String)

internal fun desktopCapabilities() = DesktopCapabilities(
    DESKTOP_API_VERSION,
    DesktopOperation.entries.filter { it.supported }.map { DesktopOperationInfo(it.wire, it.privileged, it.polkitAction) },
    "owner-only socket; privileged operations also require polkit",
)

@Serializable
internal data class DesktopError(val error: String)
