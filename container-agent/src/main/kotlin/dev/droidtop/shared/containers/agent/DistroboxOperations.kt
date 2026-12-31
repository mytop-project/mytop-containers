package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.Compartment
import dev.droidtop.shared.containers.engine.CompartmentBackend
import dev.droidtop.shared.containers.engine.CompartmentDistroboxReply
import dev.droidtop.shared.containers.engine.DistroboxExportedApp
import dev.droidtop.shared.containers.engine.DistroboxSpec
import java.io.IOException

/** Only strict literal guest desktop paths. Distrobox's name search is fuzzy and can affect several launchers. */
internal fun validDistroboxDesktopPath(path: String): Boolean =
    path.length <= 4096 && Regex("/[A-Za-z0-9_./-]+\\.desktop").matches(path) &&
        path.split('/').none { it == "." || it == ".." }

internal fun distroboxExportedApps(output: String, name: String, host: HostView): List<DistroboxExportedApp> =
    output.lineSequence().mapNotNull { line ->
        val split = line.lastIndexOf(" | ")
        if (split < 0) return@mapNotNull null
        val label = line.substring(0, split).trim()
        val file = line.substring(split + 3).trim()
        val home = host.env("HOME")?.trimEnd('/') ?: return@mapNotNull null
        val basename = file.substringAfterLast('/')
        if (file != "/run/host$home/.local/share/applications/$basename") return@mapNotNull null
        if (!file.startsWith("/run/host/") || "/.local/share/applications/" !in file ||
            !basename.startsWith("$name-") || !basename.endsWith(".desktop") ||
            label.isBlank() || label.any(Char::isISOControl)) return@mapNotNull null
        val id = basename.removePrefix("$name-")
        if (!Regex("[A-Za-z0-9_.-]+\\.desktop").matches(id)) return@mapNotNull null
        // Native list-apps filters by substring and can include another box with the same prefix.
        // Validate the actual generated Exec launcher before presenting a row under this selected box.
        val entry = host.readText(file.removePrefix("/run/host")) ?: return@mapNotNull null
        val exec = entry.lineSequence().firstOrNull { it.startsWith("Exec=") } ?: return@mapNotNull null
        val owner = Regex("""(?:^|\s)(?:\S*/)?distrobox-enter\s+(?:[^\s]+\s+)*?(?:-n|--name)\s+([A-Za-z0-9_.-]+)(?:\s|$)""")
            .find(exec.removePrefix("Exec="))?.groupValues?.get(1)
        if (owner != name) return@mapNotNull null
        DistroboxExportedApp(label, id)
    }.distinctBy { it.desktopId }.toList()

internal fun distroboxOperation(
    compartment: Compartment,
    expectedId: String,
    operation: String,
    app: String?,
    distrobox: String?,
    engine: DistroboxEngine,
    host: HostView = RealHost,
    run: (List<String>) -> ProviderOutput,
): CompartmentDistroboxReply {
    fun unavailable(reason: String) = CompartmentDistroboxReply.Unavailable(reason)
    if (expectedId != compartment.runtime.instanceId) return unavailable("The selected workload changed. Refresh the compartment list.")
    if (compartment.runtime.backend != CompartmentBackend.INTEGRATED_CONTAINER ||
        distrobox == null || engine.manager != "podman" || !engine.rootless) return unavailable("This workload is not managed by rootless Distrobox here.")
    val needsApp = operation in setOf("export-app", "unexport-app")
    if (operation !in setOf("check", "upgrade", "list-apps", "export-app", "unexport-app") ||
        (needsApp && (app == null || !validDistroboxDesktopPath(app))) ||
        (!needsApp && app != null)) return unavailable("Choose a supported Distrobox operation and, for export or removal, an exact guest desktop file.")
    val facts = inspectBox(expectedId, run)
        ?: return unavailable("Podman cannot find the selected Distrobox. Refresh the compartment list.")
    if (!facts.distrobox || !DistroboxSpec.validName(facts.name)) return unavailable("The selected workload is not a Distrobox box.")
    // Distrobox operates by name. Verify the name still resolves to the exact enrolled full runtime ID.
    val identity = try {
        run(localPodmanCommand(listOf("inspect", "--format", "{{.Id}}", "--", facts.name)).command())
    } catch (_: IOException) { return unavailable("Could not verify the current Distrobox identity.") }
    if (identity.exitCode != 0 || identity.stdout.trim() != expectedId) return unavailable("The Distrobox name no longer identifies the selected runtime. Refresh the list.")
    if (operation == "check") return CompartmentDistroboxReply.Completed(operation)
    if (operation == "unexport-app") {
        val home = host.env("HOME")?.takeIf { it.startsWith("/") }?.trimEnd('/')
            ?: return unavailable("Cannot verify the host applications folder.")
        // Distrobox upstream --delete also removes an unprefixed launcher of the same basename.
        // Never remove an unrelated host launcher when the user selected this box.
        if (host.exists("$home/.local/share/applications/${app!!.substringAfterLast('/')}")) {
            return unavailable("A separate host launcher has the same filename. Distrobox would remove it too.")
        }
    }
    if (operation == "upgrade") return CompartmentDistroboxReply.Command(listOf(distrobox, "upgrade", facts.name))
    val enter = listOf(distrobox, "enter", "--no-tty", "--name", facts.name, "--")
    if (needsApp) {
        // The native tool falls back from a missing file to a fuzzy name search. Check it exists first.
        val exists = try { run(enter + listOf("test", "-f", app!!)) } catch (_: IOException) {
            return unavailable("Could not verify the application's guest desktop file.")
        }
        if (exists.exitCode != 0) return unavailable("The application's guest desktop file was not found.")
    }
    val argv = enter + listOf("distrobox-export") +
        when (operation) {
            "list-apps" -> listOf("--list-apps")
            "unexport-app" -> listOf("--app", app!!, "--delete")
            else -> listOf("--app", app!!)
        }
    val output = try { run(argv) } catch (_: IOException) {
        return unavailable("Distrobox did not confirm the operation. Refresh before retrying.")
    }
    if (output.exitCode != 0) return unavailable("Distrobox returned exit code ${output.exitCode}.")
    return if (operation == "list-apps") CompartmentDistroboxReply.Apps(distroboxExportedApps(output.stdout, facts.name, host))
    else CompartmentDistroboxReply.Completed(operation)
}
