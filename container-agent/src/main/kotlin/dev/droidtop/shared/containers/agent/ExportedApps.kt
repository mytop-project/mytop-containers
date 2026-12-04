package dev.droidtop.shared.containers.agent

private val SAFE_PART = Regex("[a-z0-9][a-z0-9._-]{0,63}")

/** An application of an integrated container that the user chose to show in the launcher. */
internal data class ExportedApp(val compartmentId: String, val appId: String, val name: String, val icon: String?)

internal fun exportedDesktopFileName(app: ExportedApp): String = "lavender-containers-${app.compartmentId}-${app.appId}.desktop"

/**
 * The launcher entry. Identity rules: the file name carries the compartment, so two containers with the same app do
 * not collide; StartupWMClass is the app's own so the launcher groups its windows; X-Lavender-Compartment lets the
 * shell mark the origin. The entry starts the app through the daemon's launch shim, never a raw engine command.
 */
internal fun exportedDesktopEntry(app: ExportedApp): String {
    require(SAFE_PART.matches(app.compartmentId) && SAFE_PART.matches(app.appId)) { "Use plain lowercase IDs" }
    require(app.name.isNotBlank() && app.name.none(Char::isISOControl) && app.name.length <= 128) { "Use a printable name" }
    require(app.icon == null || SAFE_PART.matches(app.icon)) { "Use an icon name, not a path" }
    return """
        [Desktop Entry]
        Type=Application
        Name=${app.name}
        Exec=lavender-containers-launch ${app.compartmentId} ${app.appId}
        Icon=${app.icon ?: "lavender-containers-app"}
        StartupWMClass=${app.appId}
        X-Lavender-Compartment=${app.compartmentId}
        Categories=System;
    """.trimIndent() + "\n"
}
