package dev.droidtop.shared.containers.agent

/**
 * Every desktop request, with the polkit action that guards it when it is privileged.
 *
 * The socket is owner-only, so a user-level request needs nothing more. A privileged request (system libvirt, rootful
 * engines) is a different trust level: it additionally needs a polkit check. [supported] is false for operations the
 * daemon declares but cannot perform yet; they are refused before any polkit prompt could appear.
 */
internal enum class DesktopOperation(val wire: String, val polkitAction: String?, val supported: Boolean) {
    CAPABILITIES("desktop-capabilities", null, true),
    SNAPSHOT("desktop-snapshot", null, true),
    ISOLATION("desktop-isolation", null, true),
    VALIDATE("desktop-validate", null, true),
    SYSTEM_VM("desktop-system-vm", "org.lavender.containers.system-vm", false),
    ROOTFUL_CONTAINER("desktop-rootful-container", "org.lavender.containers.rootful-container", false),
    ;

    val privileged: Boolean get() = polkitAction != null

    companion object {
        fun forCommand(command: String): DesktopOperation? = entries.firstOrNull { it.wire == command.substringBefore(' ') }
    }
}

internal sealed interface Authorization {
    data object Allowed : Authorization
    data class Denied(val reason: String) : Authorization
}

/** [checkPolkit] answers whether polkit authorizes the action for this process. */
internal class DesktopAuthorizer(private val checkPolkit: (String) -> Boolean) {
    fun authorize(operation: DesktopOperation): Authorization = when {
        !operation.supported -> Authorization.Denied("This daemon does not provide ${operation.wire}")
        !operation.privileged -> Authorization.Allowed
        checkPolkit(operation.polkitAction!!) -> Authorization.Allowed
        else -> Authorization.Denied("Authorization for ${operation.polkitAction} was not granted")
    }
}

/**
 * The JDK does not expose the peer's PID on a Unix socket, so polkit is asked about the daemon's own process, which is
 * the same user as the peer (the socket is owner-only). That makes polkit a confirmation and administrator gate for
 * privileged operations, not a caller identity check.
 */
internal fun pkcheckCommand(action: String, pid: Long, startTime: Long): List<String> =
    listOf("/usr/bin/pkcheck", "--action-id", action, "--process", "$pid,$startTime", "--allow-user-interaction")

/** Field 22 of /proc/PID/stat. The command name is in parentheses and may contain spaces, so count from the last one. */
internal fun processStartTime(stat: String): Long? {
    val rest = stat.substringAfterLast(')', "").trim().split(' ')
    return rest.getOrNull(19)?.toLongOrNull()
}
