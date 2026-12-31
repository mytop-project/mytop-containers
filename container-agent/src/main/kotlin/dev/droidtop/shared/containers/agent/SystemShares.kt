package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.LibvirtConnection
import dev.droidtop.shared.containers.engine.VmHomeAccess
import dev.droidtop.shared.containers.engine.VmSpec

/**
 * The one host identity a `qemu:///system` share maps the guest's root onto: the desktop user this service runs as.
 * It is never read from a spec or a path, and never root.
 */
internal data class ShareIdentity(val uid: Long, val gid: Long) {
    init {
        require(uid in 1..MAX_ID && gid in 1..MAX_ID) { "A share maps the guest to a non-root user and group" }
    }

    private companion object {
        /** 4294967295 is (uid_t)-1, which no account has. */
        const val MAX_ID = 4_294_967_294L
    }
}

/**
 * Reads the service's own identity from the text of `/proc/self/status`. The real, effective, saved and filesystem IDs
 * must all be the same non-root number for both user and group; anything else (root, a setuid mix, a missing or odd
 * line) is unknown, and unknown means the share is refused.
 */
internal fun parseShareIdentity(status: String?): ShareIdentity? {
    if (status == null) return null
    fun ids(label: String): Long? {
        val fields = status.lineSequence().firstOrNull { it.startsWith("$label:") }
            ?.substringAfter(':')?.trim()?.split(Regex("\\s+")) ?: return null
        val numbers = fields.mapNotNull(String::toLongOrNull)
        return if (numbers.size == fields.size && numbers.size >= 2 && numbers.distinct().size == 1) numbers.first() else null
    }
    val uid = ids("Uid") ?: return null
    val gid = ids("Gid") ?: return null
    return try {
        ShareIdentity(uid, gid)
    } catch (_: IllegalArgumentException) {
        null
    }
}

/** The identity of this process, from the kernel's own account of it. */
internal fun localShareIdentity(host: HostView = RealHost): ShareIdentity? = parseShareIdentity(host.readText("/proc/self/status"))

/** True when [spec] puts a host folder, the home folder included, on the system connection. */
internal fun systemSharesRequested(spec: VmSpec): Boolean =
    spec.connection == LibvirtConnection.SYSTEM && (spec.shares.isNotEmpty() || spec.home != VmHomeAccess.NONE)

/** The identity a system share needs, asked for only when a system share was requested. */
internal fun systemShareIdentity(spec: VmSpec, identity: () -> ShareIdentity?): ShareIdentity? =
    if (systemSharesRequested(spec)) identity() else null

internal const val SYSTEM_SHARE_IDENTITY_REFUSAL =
    "Shared folders and home access on qemu:///system need one mapping from the guest's root to your own user, and the service could not " +
        "determine a usable non-root user and group for itself (it must run as the desktop user, not root, with the same real, effective " +
        "and saved IDs). Nothing was created or changed."

internal const val SYSTEM_READONLY_REFUSAL =
    "Read-only shared folders and read-only home access are not offered on qemu:///system: libvirt's documentation says a read-only " +
        "virtiofs share needs libvirt 11 and virtiofsd 1.13, and this service does not verify the version of the exact virtiofsd binary " +
        "libvirt would run. Use read and change, or a session VM. Nothing was created or changed."

/**
 * What stops a system share. Empty when no system share was asked for. A share is refused, never weakened, when the
 * service's identity is unknown, and read-only is refused because it cannot be verified here.
 */
internal fun systemShareProblems(spec: VmSpec, identity: ShareIdentity?): List<String> {
    if (!systemSharesRequested(spec)) return emptyList()
    return listOfNotNull(
        SYSTEM_SHARE_IDENTITY_REFUSAL.takeIf { identity == null },
        SYSTEM_READONLY_REFUSAL.takeIf { spec.home == VmHomeAccess.READ_ONLY || spec.shares.any { it.readOnly } },
    )
}

/** What the person is told after a system share is defined. It states what was asked of libvirt, not that it was tested. */
internal fun systemShareNotes(spec: VmSpec, identity: ShareIdentity?): List<String> {
    if (!systemSharesRequested(spec) || identity == null) return emptyList()
    return listOf(
        "On qemu:///system the share's definition maps only the guest's root user (uid 0, gid 0) to your desktop account " +
            "(uid ${identity.uid}, gid ${identity.gid}). Other guest users are not mapped and may be unable to read or write the shared " +
            "folders. libvirt and virtiofsd carry out the mapping; it was defined here but not tested with a running guest. " +
            "Permissions, ACLs and labels were not changed, so libvirt's own account must still be able to reach what it needs.",
    )
}
