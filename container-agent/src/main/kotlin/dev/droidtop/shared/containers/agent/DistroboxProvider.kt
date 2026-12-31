package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.Compartment
import dev.droidtop.shared.containers.engine.CompartmentBackend
import dev.droidtop.shared.containers.engine.CompartmentEnterReply
import dev.droidtop.shared.containers.engine.CompartmentRuntime
import dev.droidtop.shared.containers.engine.DistroboxSpec
import dev.droidtop.shared.containers.engine.ManagedContainer.Companion.isContainerId
import java.io.IOException
import java.util.concurrent.TimeUnit

/*
 * Distrobox as a provider (tracker #994, design comment 2026-12-22; tracker #1008 sections 5.2 and 5.4).
 *
 * A Distrobox box is a rootless Podman container that Distrobox labels `manager=distrobox` and wires into the host. It
 * stays an INTEGRATED_CONTAINER in the inventory; whether it is a Distrobox box is read from the container's own label
 * whenever it matters, never stored and never taken from a request. Everything here runs as the person.
 */

/** Where Distrobox is looked for, in order. The last entry is the curl installer's default, under the person's home. */
internal fun distroboxCandidates(host: HostView): List<String> = buildList {
    add("/usr/bin/distrobox")
    add("/usr/local/bin/distrobox")
    host.env("HOME")?.takeIf { it.startsWith("/") && ".." !in it }?.trimEnd('/')?.let { add("$it/.local/bin/distrobox") }
}

internal fun findDistrobox(host: HostView): String? = distroboxCandidates(host).firstOrNull(host::exists)

/** Reads `container_manager` from one Distrobox config file: shell syntax, `key="value"` or `key=value`. */
internal fun parseDistroboxContainerManager(text: String?): String? {
    if (text == null) return null
    var found: String? = null
    for (raw in text.lineSequence()) {
        val line = raw.trim()
        if (line.startsWith("#")) continue
        val match = CONFIG_LINE.matchEntire(line) ?: continue
        found = match.groupValues[1].ifEmpty { match.groupValues[2] }.ifEmpty { match.groupValues[3] }
    }
    return found?.trim()?.takeIf { it.isNotEmpty() }
}

private val CONFIG_LINE = Regex("""container_manager\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s#;]*))\s*(?:#.*)?""")

/** The engine Distrobox will use, and what decided it, in Distrobox's own order (config files, later wins; then the environment). */
internal data class DistroboxEngine(val manager: String?, val source: String, val rootless: Boolean = true)

private val ENGINE_DIRS = listOf("/usr/bin", "/usr/local/bin")

internal fun distroboxEngine(host: HostView): DistroboxEngine {
    val home = host.env("HOME")?.takeIf { it.startsWith("/") }?.trimEnd('/')
    val configHome = host.env("XDG_CONFIG_HOME")?.takeIf { it.startsWith("/") }?.trimEnd('/') ?: home?.let { "$it/.config" }
    val files = listOfNotNull(
        "/usr/share/distrobox/distrobox.conf",
        "/usr/etc/distrobox/distrobox.conf",
        "/etc/distrobox/distrobox.conf",
        configHome?.let { "$it/distrobox/distrobox.conf" },
        home?.let { "$it/.distroboxrc" },
    )
    var manager: String? = null
    var source = "autodetected"
    for (file in files) {
        val value = parseDistroboxContainerManager(host.readText(file)) ?: continue
        if (value != "autodetect") {
            manager = value
            source = file
        } else {
            manager = null
            source = "autodetected"
        }
    }
    host.env("DBX_CONTAINER_MANAGER")?.trim()?.takeIf { it.isNotEmpty() }?.let {
        if (it == "autodetect") {
            manager = null
            source = "autodetected"
        } else {
            manager = it
            source = "DBX_CONTAINER_MANAGER"
        }
    }
    if (manager == null) {
        manager = listOf("podman", "podman-launcher", "docker", "lilipod").firstOrNull { tool -> ENGINE_DIRS.any { host.exists("$it/$tool") } }
    }
    // `sudo podman` and similar settings mean a rootful engine, which this rootless daemon does not manage.
    return DistroboxEngine(manager?.substringAfterLast(' ')?.substringAfterLast('/'), source, manager?.none(Char::isWhitespace) != false)
}

/** The version from `distrobox version`, which prints `distrobox: 1.8.1.2`. */
internal fun parseDistroboxVersion(output: String): String? =
    output.lineSequence().map(String::trim).firstNotNullOfOrNull { line ->
        VERSION.find(line)?.value?.takeIf { line.startsWith("distrobox") || line.first().isDigit() }
    }

private val VERSION = Regex("""[0-9]+(\.[0-9]+){1,3}""")

/** What a container's own `podman inspect` says, for deciding how to reach it. */
internal data class BoxFacts(val state: String, val name: String, val distrobox: Boolean)

internal const val BOX_FACTS_FORMAT = """{{.State.Status}}|{{.Name}}|{{index .Config.Labels "manager"}}"""

internal fun parseBoxFacts(output: String): BoxFacts? {
    val fields = output.trim().lines().lastOrNull()?.split('|') ?: return null
    if (fields.size != 3) return null
    val state = fields[0].trim()
    val name = fields[1].trim().removePrefix("/")
    if (!Regex("[a-z]+").matches(state) || name.isEmpty()) return null
    return BoxFacts(state, name, fields[2].trim() == "distrobox")
}

internal fun inspectBox(containerId: String, run: (List<String>) -> ProviderOutput): BoxFacts? {
    if (!isContainerId(containerId)) return null
    val out = try {
        run(localPodmanCommand(listOf("inspect", "--format", BOX_FACTS_FORMAT, "--", containerId)).command())
    } catch (_: IOException) {
        return null
    }
    return if (out.exitCode == 0) parseBoxFacts(out.stdout) else null
}

/** The same shell the Environment Manager has opened in running containers since 180.1. */
internal val PODMAN_SHELL = listOf("sh", "-c", "command -v bash >/dev/null 2>&1 && exec bash -l || exec sh")

/**
 * How to open a shell in [compartment]. A Distrobox box is entered with `distrobox enter`, which also starts a stopped
 * box and sets up the person's user, home and environment the way Distrobox does from a host terminal. Any other
 * Podman-family container gets `podman exec` while it runs. A VM has a console and a display instead.
 */
internal fun enterCommand(
    compartment: Compartment,
    distrobox: String?,
    run: (List<String>) -> ProviderOutput,
): CompartmentEnterReply {
    val runtime = compartment.runtime
    if (!runtime.backend.isPodmanFamily) {
        return CompartmentEnterReply.Unavailable("${compartment.name} has no terminal. A virtual machine has a console and a display instead.")
    }
    val facts = inspectBox(runtime.instanceId, run)
        ?: return CompartmentEnterReply.Unavailable("Podman cannot find ${compartment.name}. It may have been deleted outside this window.")
    if (facts.distrobox && distrobox != null && DistroboxSpec.validName(facts.name)) {
        return CompartmentEnterReply.Command(listOf(distrobox, "enter", "--name", facts.name), "distrobox")
    }
    if (facts.state != "running") {
        return CompartmentEnterReply.Unavailable("${compartment.name} is not running. Start it to open a terminal.")
    }
    return CompartmentEnterReply.Command(
        listOf("/usr/bin/podman", "exec", "-it", "--", runtime.instanceId) + PODMAN_SHELL,
        "podman",
    )
}

/** Ids of every Podman container labelled `manager=distrobox`, or null when Podman could not be asked. */
internal fun distroboxContainerIds(run: (List<String>) -> ProviderOutput): Set<String>? {
    val out = try {
        run(localPodmanCommand(listOf("ps", "--all", "--no-trunc", "--filter", "label=manager=distrobox", "--format", "{{.ID}}")).command())
    } catch (_: IOException) {
        return null
    }
    if (out.exitCode != 0) return null
    return out.stdout.lineSequence().map(String::trim).filter(::isContainerId).toSet()
}

/** Runs a long provider command whose output nobody reads, bounded only by time. Returns the exit code. */
internal fun runQuietly(command: List<String>, seconds: Long): Int {
    val process = try {
        ProcessBuilder(command).apply {
            environment().remove("CONTAINER_HOST")
            environment().remove("CONTAINER_CONNECTION")
        }.redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD)
            .redirectInput(ProcessBuilder.Redirect.from(java.io.File("/dev/null"))).start()
    } catch (error: IOException) {
        throw IOException("Could not launch ${command.first()}", error)
    }
    try {
        if (!process.waitFor(seconds, TimeUnit.SECONDS)) throw IOException("${command.first()} did not finish in time")
        return process.exitValue()
    } catch (error: InterruptedException) {
        Thread.currentThread().interrupt()
        throw IOException("${command.first()} was interrupted", error)
    } finally {
        if (process.isAlive) process.destroyForcibly()
    }
}

/** Fifteen minutes: Distrobox pulls the image and installs its host integration on first creation. */
internal const val DISTROBOX_CREATE_SECONDS = 15L * 60

/**
 * Creates a Distrobox box with Distrobox itself, then enrolls it as an integrated container. A box whose enrollment
 * fails is removed again, because the daemon made it a moment ago and nothing else knows it.
 */
internal class DistroboxProvisioner(
    private val distrobox: String?,
    private val engine: DistroboxEngine,
    /** Short Podman queries with their output. */
    private val query: (List<String>) -> ProviderOutput,
    /** Long commands whose output is discarded: returns the exit code. */
    private val runLong: (List<String>, Long) -> Int,
    private val enroll: (Compartment) -> String?,
) {
    fun create(spec: DistroboxSpec, compartmentId: String, imageAllowed: (DistroboxSpec) -> String?): IntegratedCreateReply {
        val reasons = buildList {
            if (distrobox == null) add("Distrobox is not installed.")
            else if (engine.manager != "podman" || !engine.rootless) {
                add("Distrobox uses ${engine.manager ?: "no container engine"} here (${engine.source}). This service manages rootless Podman only.")
            }
            imageAllowed(spec)?.let(::add)
        }
        if (reasons.isNotEmpty()) return IntegratedCreateReply.Refused(reasons)
        val tool = distrobox!!
        try {
            val existing = query(localPodmanCommand(listOf("inspect", "--format", "{{.Id}}", "--", spec.name)).command())
            if (existing.exitCode == 0) return IntegratedCreateReply.Refused(listOf("A container named ${spec.name} already exists. Choose another name."))
        } catch (error: IOException) {
            return IntegratedCreateReply.Failed(error.message ?: "Could not ask Podman whether the name is free")
        }
        val command = buildList {
            addAll(listOf(tool, "create", "--yes", "--no-entry", "--name", spec.name, "--image", spec.image))
            spec.home?.let { addAll(listOf("--home", it)) }
        }
        val exit = try {
            runLong(command, DISTROBOX_CREATE_SECONDS)
        } catch (error: IOException) {
            remove(tool, spec.name)
            return IntegratedCreateReply.Failed("${error.message ?: "Distrobox did not finish"}. Anything it had made was removed.")
        }
        if (exit != 0) {
            return IntegratedCreateReply.Failed("Distrobox could not create ${spec.name}. Check the image name and your network, then try again.")
        }
        val containerId = try {
            query(localPodmanCommand(listOf("inspect", "--format", "{{.Id}}", "--", spec.name)).command())
                .takeIf { it.exitCode == 0 }?.stdout?.trim()?.lines()?.lastOrNull()?.trim()
        } catch (_: IOException) {
            null
        }
        if (containerId == null || !isContainerId(containerId) || inspectBox(containerId, query)?.distrobox != true) {
            remove(tool, spec.name)
            return IntegratedCreateReply.Failed("Distrobox reported success but the box could not be found in Podman. It was removed.")
        }
        val compartment = try {
            Compartment(compartmentId, spec.name, CompartmentRuntime(CompartmentBackend.INTEGRATED_CONTAINER, containerId))
        } catch (error: IllegalArgumentException) {
            remove(tool, spec.name)
            return IntegratedCreateReply.Refused(listOf(error.message ?: "Invalid compartment"))
        }
        enroll(compartment)?.let {
            remove(tool, spec.name)
            return IntegratedCreateReply.Failed("$it The new box was removed.")
        }
        return IntegratedCreateReply.Created(compartmentId, containerId, distroboxShares(spec), distroboxNotes(spec))
    }

    private fun remove(tool: String, name: String) {
        try {
            runLong(listOf(tool, "rm", "--force", "--yes", name), 120)
        } catch (_: IOException) {
            // The reply already says the creation failed.
        }
    }
}

/** What every Distrobox box shares with the host, in the isolation report's own terms. */
internal fun distroboxShares(spec: DistroboxSpec): List<String> = buildList {
    add("SHARED_HOST_KERNEL")
    if (spec.home == null) add("SHARED_HOME_DIRECTORY")
    add("HOST_FILESYSTEM_PASSTHROUGH")
    add("SHARED_USER_RUNTIME_DIR")
    add("SHARED_DISPLAY_SOCKET")
    add("SHARED_AUDIO_SOCKET")
    add("HOST_DEVICE_NODES")
    add("HOST_NAMESPACES")
    add("RELAXED_CONFINEMENT")
}

internal fun distroboxNotes(spec: DistroboxSpec): List<String> = buildList {
    add(
        if (spec.home == null) "It shares your home folder, so programs in it can read and change your files."
        else "It has its own home folder at ${spec.home}; the rest of the host is still shared.",
    )
    add("Distrobox shares the host's network, processes, devices and root folder (at /run/host). It is not a boundary like a virtual machine.")
}
