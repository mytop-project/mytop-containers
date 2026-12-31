package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.CapabilityEvidence
import dev.droidtop.shared.containers.engine.CapabilityStatus
import dev.droidtop.shared.containers.engine.EvidenceBasis
import dev.droidtop.shared.containers.engine.HostCapability
import dev.droidtop.shared.containers.engine.HostCapabilityReport
import dev.droidtop.shared.containers.engine.LibvirtConnection
import dev.droidtop.shared.containers.engine.VirtiofsdFacts
import dev.droidtop.shared.containers.engine.VmHomeAccess
import dev.droidtop.shared.containers.engine.VmSpec
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/*
 * Shared folders and the home folder on `qemu:///system`.
 *
 * libvirt runs virtiofsd as root there, and upstream virtiofsd refuses --uid-map and --gid-map when it is root. What a root
 * virtiofsd does accept is --translate-uid and --translate-gid. libvirt hands a filesystem device's own
 * `<qemu:commandline>` arguments to its virtiofsd, so the domain carries them per share. Every guest user and group is
 * squashed to the desktop service's own account, and that account maps back to itself, so files in a home folder keep their
 * ordinary owner. The account is read from /proc/self/status, never from a spec.
 */

/** The largest value virtiofsd takes as an ID count: every ID from 0 to 4294967294. */
private const val ALL_IDS = 4294967295L
private const val LARGEST_ID = 4294967294L

/** libvirt's version number for 11.0.0, from which `<readonly/>` on a virtiofs filesystem is passed to virtiofsd. */
internal const val LIBVIRT_READONLY_VIRTIOFS = 11_000_000L

/** The one ordinary account the service runs as. */
internal data class ServiceIdentity(val uid: Long, val gid: Long) {
    init {
        require(uid in 1..LARGEST_ID && gid in 1..LARGEST_ID) { "Use a non-root user and group" }
    }
}

private val ID_FIELD = Regex("[0-9]{1,10}")

/**
 * Reads the service's identity from the text of /proc/self/status. A `Uid:` or `Gid:` line has the real, effective, saved
 * and filesystem IDs; all four must be present, equal, nonzero and a valid ID, for both users and groups. Anything else
 * (root, a setuid helper, a changed filesystem ID, a malformed or repeated line) gives null, which refuses sharing.
 */
internal fun parseServiceIdentity(status: String): ServiceIdentity? {
    fun single(label: String): Long? {
        val lines = status.lineSequence().filter { it.startsWith("$label:") }.toList()
        if (lines.size != 1) return null
        val fields = lines.single().substringAfter(':').trim().split(Regex("\\s+"))
        if (fields.size != 4 || fields.any { !ID_FIELD.matches(it) }) return null
        val values = fields.map { it.toLong() }
        return values.first().takeIf { id -> values.all { it == id } && id in 1..LARGEST_ID }
    }
    val uid = single("Uid") ?: return null
    val gid = single("Gid") ?: return null
    return ServiceIdentity(uid, gid)
}

internal fun readServiceIdentity(read: () -> String? = {
    try {
        Files.readString(Path.of("/proc/self/status"))
    } catch (_: IOException) {
        null
    }
}): ServiceIdentity? = read()?.let(::parseServiceIdentity)

/**
 * The virtiofsd arguments for one share: every guest ID squashes to the service account, and that account maps back to
 * itself. The forms are virtiofsd's `squash-guest:GUEST:HOST:COUNT` and `host:HOST:GUEST:COUNT`.
 */
internal fun virtiofsdTranslateArgs(identity: ServiceIdentity): List<String> = listOf(
    "--translate-uid", "squash-guest:0:${identity.uid}:$ALL_IDS",
    "--translate-uid", "host:${identity.uid}:${identity.uid}:1",
    "--translate-gid", "squash-guest:0:${identity.gid}:$ALL_IDS",
    "--translate-gid", "host:${identity.gid}:${identity.gid}:1",
)

/** What a `virtiofsd --help` listing offers. */
internal data class VirtiofsdHelp(val translateIds: Boolean, val readOnly: Boolean)

private fun lists(help: String, option: String): Boolean =
    Regex("(?<![\\w-])" + Regex.escape(option) + "(?![\\w-])").containsMatchIn(help)

internal fun parseVirtiofsdHelp(help: String): VirtiofsdHelp =
    VirtiofsdHelp(translateIds = lists(help, "--translate-uid") && lists(help, "--translate-gid"), readOnly = lists(help, "--readonly"))

/** The verified daemon, or why there is none. */
internal class VirtiofsdFindings(val facts: VirtiofsdFacts?, val problem: String?)

/**
 * Finds the first known virtiofsd path that exists, requires it to be trusted as an exact file, and reads its own help
 * with the bounded provider runner. It never searches PATH, and a daemon that cannot be verified is reported as none.
 */
internal fun probeVirtiofsd(host: HostView): VirtiofsdFindings {
    val path = VIRTIOFSD.firstOrNull(host::exists) ?: return VirtiofsdFindings(null, "virtiofsd is not installed")
    if (!host.trustedExecutable(path)) {
        return VirtiofsdFindings(null, "$path is not an exact executable owned by root that only root can write, so it was not run or trusted")
    }
    val help = host.helpText(path) ?: return VirtiofsdFindings(null, "$path --help did not answer, so what it supports is not known")
    val found = parseVirtiofsdHelp(help)
    return VirtiofsdFindings(VirtiofsdFacts(path, found.translateIds, found.readOnly), null)
}

internal fun daemonEvidence(
    capability: HostCapability,
    findings: VirtiofsdFindings,
    options: String,
    detailTail: String = "",
    supports: (VirtiofsdFacts) -> Boolean,
): CapabilityEvidence {
    val facts = findings.facts
    return when {
        facts == null -> CapabilityEvidence(capability, CapabilityStatus.UNAVAILABLE, EvidenceBasis.OBSERVED, findings.problem ?: "virtiofsd was not verified")
        supports(facts) -> CapabilityEvidence(capability, CapabilityStatus.AVAILABLE, EvidenceBasis.OBSERVED, "${facts.path} lists $options$detailTail")
        else -> CapabilityEvidence(capability, CapabilityStatus.UNAVAILABLE, EvidenceBasis.OBSERVED, "${facts.path} does not list $options")
    }
}

/** The agent-resolved facts a system domain's shares are rendered from. A spec carries none of them. */
internal data class SystemSharing(val identity: ServiceIdentity, val virtiofsdPath: String, val readOnlyAllowed: Boolean)

internal fun usesHostFolders(spec: VmSpec): Boolean = spec.shares.isNotEmpty() || spec.home != VmHomeAccess.NONE

internal fun needsReadOnlyShare(spec: VmSpec): Boolean = spec.shares.any { it.readOnly } || spec.home == VmHomeAccess.READ_ONLY

/**
 * The facts to render system shares with, or null when they cannot be had: no identity, no verified daemon, or a daemon
 * without both translate options. Read-only is allowed only for a daemon that lists --readonly under libvirt 11 or newer.
 */
internal fun systemSharing(report: HostCapabilityReport, libvirtVersion: Long?, identity: ServiceIdentity?): SystemSharing? {
    val facts = report.virtiofsd ?: return null
    if (identity == null || !facts.translateIds) return null
    return SystemSharing(identity, facts.path, readOnlyAllowed = facts.readOnly && (libvirtVersion ?: 0L) >= LIBVIRT_READONLY_VIRTIOFS)
}

internal const val SYSTEM_SHARE_IDENTITY_REFUSAL =
    "Shared folders and home access on qemu:///system need the service to run as one ordinary account: its real, effective, saved and " +
        "filesystem user IDs, and its group IDs, must each be equal and not root. They are not here, so nothing was created or changed."

internal const val SYSTEM_SHARE_NO_DAEMON_REFUSAL =
    "Shared folders and home access on qemu:///system need one exact virtiofsd that was found as a plain file owned by root that only root " +
        "can write, and whose own help lists --translate-uid and --translate-gid. None was verified, so nothing was created or changed."

private fun libvirtVersionText(version: Long?): String =
    if (version == null) "an unknown version" else "${version / 1_000_000}.${version / 1_000 % 1_000}.${version % 1_000}"

/**
 * What stops [spec]'s host folders on `qemu:///system`, in words. The capability evidence names the missing daemon options
 * itself ([requiredHostCapabilities]); this adds what evidence cannot say: the service identity, the libvirt version for
 * read-only, and a daemon that evidence and facts disagree about. [unmet] is what evidence already reported.
 */
internal fun systemShareProblems(
    spec: VmSpec,
    report: HostCapabilityReport,
    libvirtVersion: Long?,
    identity: ServiceIdentity?,
    unmet: Set<HostCapability>,
): List<String> {
    if (spec.connection != LibvirtConnection.SYSTEM || !usesHostFolders(spec)) return emptyList()
    return buildList {
        if (identity == null) add(SYSTEM_SHARE_IDENTITY_REFUSAL)
        val facts = report.virtiofsd
        val readOnly = needsReadOnlyShare(spec)
        if (facts == null) {
            if (HostCapability.VIRTIOFS !in unmet && HostCapability.VIRTIOFS_TRANSLATE_IDS !in unmet) add(SYSTEM_SHARE_NO_DAEMON_REFUSAL)
        } else {
            if (!facts.translateIds && HostCapability.VIRTIOFS_TRANSLATE_IDS !in unmet) {
                add("${facts.path} does not list --translate-uid and --translate-gid, so its shares cannot be mapped to your account on qemu:///system. Nothing was created or changed.")
            }
            if (readOnly && !facts.readOnly && HostCapability.VIRTIOFS_READONLY !in unmet) {
                add("${facts.path} does not list --readonly, so a read-only share on qemu:///system cannot be enforced. The share was not made writable instead; nothing was created or changed.")
            }
        }
        if (readOnly && (libvirtVersion ?: 0L) < LIBVIRT_READONLY_VIRTIOFS) {
            add(
                "A read-only share on qemu:///system needs libvirt 11 or newer to pass --readonly to virtiofsd, and this libvirt is ${libvirtVersionText(libvirtVersion)}. " +
                    "The share was not made writable instead; nothing was created or changed.",
            )
        }
    }
}

/** What the person is told after a system VM with host folders is defined: what the mapping does, and nothing it does not. */
internal fun systemShareNotes(spec: VmSpec, sharing: SystemSharing?): List<String> {
    if (spec.connection != LibvirtConnection.SYSTEM || !usesHostFolders(spec) || sharing == null) return emptyList()
    val mapped = "Shared folders on qemu:///system are served by libvirt's root-run virtiofsd, started with --translate-uid and --translate-gid. " +
        "Every user and group in the guest, root included, is squashed to your own account on this computer (user ID ${sharing.identity.uid}, " +
        "group ID ${sharing.identity.gid}), and that account appears in the guest under the same IDs. Files made from the guest are owned by you here, " +
        "and the guest cannot tell its own users apart in the share: file permissions inside the guest are not a boundary between guest users."
    val readOnly = spec.shares.filter { it.readOnly }.map { it.tag }
    val access = when {
        readOnly.isEmpty() -> "These shares are writable."
        readOnly.size == spec.shares.size -> "These shares are read-only: libvirt's <readonly/> asks virtiofsd for --readonly."
        else -> "Read-only: ${readOnly.joinToString()}, by libvirt's <readonly/>. The other shares are writable."
    }
    return listOf("$mapped $access")
}
