package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.Compartment
import dev.droidtop.shared.containers.engine.CompartmentBackend
import dev.droidtop.shared.containers.engine.CompartmentRuntime
import dev.droidtop.shared.containers.engine.HomeSharing
import dev.droidtop.shared.containers.engine.ImagePull
import dev.droidtop.shared.containers.engine.IntegratedGpu
import dev.droidtop.shared.containers.engine.IntegratedNetwork
import dev.droidtop.shared.containers.engine.IntegratedSpec
import dev.droidtop.shared.containers.engine.ManagedContainer.Companion.isContainerId
import java.io.IOException
import java.nio.file.Path
import kotlinx.serialization.Serializable

/** systemd expands `%` specifiers in every value, so a literal percent sign is doubled. */
private fun unitValue(value: String): String = value.replace("%", "%%")

/** One argument of an `Exec=` line: systemd quoting, with `$` doubled so no variable is expanded. */
private fun execArgument(argument: String): String {
    val escaped = unitValue(argument).replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "$$")
    return if (escaped.isEmpty() || escaped.any { it == ' ' || it == '\t' || it == '\'' || it == '"' || it == ';' }) "\"$escaped\"" else escaped
}

/** The Quadlet `.container` file for [spec]: the same sharing as `integrated-create`, started by the user's systemd. */
internal fun renderQuadletContainer(spec: IntegratedSpec, session: SessionFacts): Pair<String, List<String>> {
    val problems = mutableListOf<String>()
    val container = mutableListOf(
        "ContainerName=${spec.name}",
        "Image=${unitValue(spec.image)}",
        "Pull=${if (spec.pull == ImagePull.NEVER) "never" else "missing"}",
        "UserNS=keep-id",
        "Label=io.mytop.kind=integrated",
        "NoNewPrivileges=true",
    )
    when (spec.network) {
        IntegratedNetwork.DEFAULT -> Unit
        IntegratedNetwork.HOST -> container += "Network=host"
        IntegratedNetwork.NONE -> container += "Network=none"
    }
    when (spec.home) {
        HomeSharing.NONE -> Unit
        HomeSharing.READ_ONLY -> container += "Volume=${unitValue(session.home)}:${unitValue(session.home)}:ro"
        HomeSharing.READ_WRITE -> container += "Volume=${unitValue(session.home)}:${unitValue(session.home)}"
    }
    spec.folders.forEach {
        container += "Volume=${unitValue(it.hostPath)}:${unitValue(it.containerPath)}${if (it.readOnly) ":ro" else ""}"
    }
    if (spec.display) {
        val wayland = session.waylandDisplay
        if (wayland == null || !Regex("wayland-[0-9]+").matches(wayland)) {
            problems += "display: no Wayland socket name (WAYLAND_DISPLAY) is available in this session"
        } else {
            container += "Volume=${session.runtimeDir}/$wayland:${session.runtimeDir}/$wayland"
            container += "Volume=/tmp/.X11-unix:/tmp/.X11-unix"
            container += "Environment=WAYLAND_DISPLAY=$wayland"
            container += "Environment=XDG_RUNTIME_DIR=${session.runtimeDir}"
        }
    }
    if (spec.audio) {
        container += "Volume=${session.runtimeDir}/pipewire-0:${session.runtimeDir}/pipewire-0"
        if (!spec.display) container += "Environment=XDG_RUNTIME_DIR=${session.runtimeDir}"
    }
    if (spec.gpu == IntegratedGpu.DRI || spec.gpu == IntegratedGpu.DRI_AND_NVIDIA_CDI) container += "AddDevice=/dev/dri"
    if (spec.gpu == IntegratedGpu.NVIDIA_CDI || spec.gpu == IntegratedGpu.DRI_AND_NVIDIA_CDI) container += "AddDevice=nvidia.com/gpu=all"
    spec.devices.forEach { container += "AddDevice=$it" }
    spec.limits.memoryMiB?.let { container += "PodmanArgs=--memory ${it}m" }
    spec.limits.cpus?.let { container += "PodmanArgs=--cpus $it" }
    spec.limits.pidsLimit?.let { container += "PidsLimit=$it" }
    container += "Exec=" + spec.command.joinToString(" ") { execArgument(it) }

    val text = buildString {
        appendLine("# Written by mytop-container-agent. Edit the spec and generate again rather than changing this by hand.")
        appendLine("[Unit]")
        appendLine("Description=Mytop integrated container ${unitValue(spec.name)}")
        appendLine()
        appendLine("[Container]")
        container.forEach { appendLine(it) }
        appendLine()
        appendLine("[Service]")
        appendLine("Restart=on-failure")
        appendLine("TimeoutStartSec=300")
        appendLine()
        appendLine("[Install]")
        appendLine("WantedBy=default.target")
    }
    return text to problems
}

@Serializable
internal sealed interface QuadletReply {
    /** [unitPath] holds the unit. Start it with [startCommand]; then adopt the container to manage it as a compartment. */
    @Serializable
    data class Installed(val unitPath: String, val startCommand: String, val adoptCommand: String) : QuadletReply

    @Serializable
    data class Rendered(val unit: String) : QuadletReply

    @Serializable
    data class Refused(val reasons: List<String>) : QuadletReply
}

/**
 * Renders the unit and, with [install], writes it under the user's Quadlet directory without overwriting a different file
 * and reloads the user manager. It never starts the unit.
 */
internal fun quadletForSpec(
    spec: IntegratedSpec,
    session: SessionFacts,
    configHome: Path,
    install: Boolean,
    store: ContextStore = RealContextStore,
    run: (List<String>) -> ProviderOutput = { runProvider(it, null, 20, 4096) },
    hostReady: (IntegratedSpec) -> List<String> = { emptyList() },
): QuadletReply {
    val (unit, problems) = renderQuadletContainer(spec, session)
    val reasons = problems + hostReady(spec)
    if (reasons.isNotEmpty()) return QuadletReply.Refused(reasons)
    if (!install) return QuadletReply.Rendered(unit)
    val target = configHome.resolve("containers/systemd/${spec.name}.container")
    val existing = store.read(target)
    when {
        existing == unit -> Unit
        existing != null -> return QuadletReply.Refused(listOf("$target already exists with different content; it was not changed"))
        else -> try {
            store.createNew(target, unit)
        } catch (error: IOException) {
            return QuadletReply.Refused(listOf("Could not write $target: ${error.message}"))
        }
    }
    val reload = try {
        run(listOf("/usr/bin/systemctl", "--user", "daemon-reload"))
    } catch (error: IOException) {
        return QuadletReply.Refused(listOf("The unit was written but systemd could not be reloaded: ${error.message}"))
    }
    if (reload.exitCode != 0) return QuadletReply.Refused(listOf("The unit was written but `systemctl --user daemon-reload` failed"))
    return QuadletReply.Installed(
        target.toString(),
        "systemctl --user start ${spec.name}.service",
        "mytop-container-agent integrated-adopt ${spec.name} COMPARTMENT_ID",
    )
}

/** Looks up a started Quadlet container by name and enrolls it, only when it carries the integrated label. */
internal fun adoptIntegratedContainer(
    name: String,
    compartmentId: String,
    run: (List<String>) -> ProviderOutput,
    enroll: (Compartment) -> String?,
): IntegratedCreateReply {
    require(Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}").matches(name)) { "Use a container name of letters, digits, dots, dashes or underscores" }
    val output = try {
        run(localPodmanCommand(listOf("inspect", "--format", "{{.ID}} {{index .Config.Labels \"io.mytop.kind\"}}", "--", name)).command())
    } catch (error: IOException) {
        return IntegratedCreateReply.Failed(error.message ?: "Could not run Podman")
    }
    if (output.exitCode != 0) return IntegratedCreateReply.Failed("No container named $name. Start its unit first.")
    // A container with no such label prints just its ID followed by nothing.
    val line = output.stdout.trim().lines().firstOrNull().orEmpty()
    val containerId = line.substringBefore(' ')
    val label = line.substringAfter(' ', "").trim()
    if (!isContainerId(containerId)) return IntegratedCreateReply.Failed("Podman returned an unexpected reply")
    if (label != "integrated") {
        return IntegratedCreateReply.Refused(listOf("$name is not an integrated container made by Mytop; it was not enrolled"))
    }
    val compartment = try {
        Compartment(compartmentId, name, CompartmentRuntime(CompartmentBackend.INTEGRATED_CONTAINER, containerId))
    } catch (error: IllegalArgumentException) {
        return IntegratedCreateReply.Refused(listOf(error.message ?: "Invalid compartment"))
    }
    enroll(compartment)?.let { return IntegratedCreateReply.Failed(it) }
    return IntegratedCreateReply.Created(
        compartmentId, containerId, emptyList(),
        listOf("Adopted a container started by systemd. Read its isolation details for what it shares; none is claimed."),
    )
}
