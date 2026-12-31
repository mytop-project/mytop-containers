package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.CapabilityStatus
import dev.droidtop.shared.containers.engine.Compartment
import dev.droidtop.shared.containers.engine.CompartmentBackend
import dev.droidtop.shared.containers.engine.HostCapability
import dev.droidtop.shared.containers.engine.HostCapabilityReport
import dev.droidtop.shared.containers.engine.LibvirtCapabilityReply
import dev.droidtop.shared.containers.engine.LibvirtConnection
import dev.droidtop.shared.containers.engine.ProviderFamily
import dev.droidtop.shared.containers.engine.ProviderRecord
import dev.droidtop.shared.containers.engine.ProviderStatus
import java.io.IOException

/*
 * The `providers` operation (tracker #1008 sections 5.4 and 9.2, Distrobox design on tracker #994).
 * Read-only. Equal rank: alphabetical by display name, nothing marked as default or recommended.
 */

private const val SYSTEM_SERVICE_REASON =
    "This environment service runs as you. System-wide providers come with the system service (tracker #1001)."

/** How to install packages on this host: rpm-ostree on an image-based Fedora such as Bazzite, dnf otherwise. */
internal fun installCommand(host: HostView, packages: String): String =
    if (host.exists("/run/ostree-booted")) "rpm-ostree install $packages (then restart)" else "sudo dnf install $packages"

/**
 * Builds every provider record. [run] executes short provider queries (bounded time and output); it is called for
 * `podman version`, `distrobox version` and one `podman ps` of Distrobox labels.
 */
internal fun providersReport(
    host: HostView,
    hostReport: HostCapabilityReport,
    inventory: List<Compartment>,
    run: (List<String>) -> ProviderOutput,
    /** Asks libvirt, as this user, whether `qemu:///system` opens. Null reports it as not asked. */
    systemProbe: (() -> LibvirtCapabilityReply)? = null,
): List<ProviderRecord> {
    val podmanPath = listOf("/usr/bin/podman").firstOrNull(host::exists)
    val boxes = if (podmanPath != null) distroboxContainerIds(run) else null
    val enrolledPodman = inventory.filter { it.runtime.backend.isPodmanFamily }
    val enrolledBoxes = enrolledPodman.count { it.runtime.backend == CompartmentBackend.INTEGRATED_CONTAINER && boxes?.contains(it.runtime.instanceId) == true }
    return listOf(
        distroboxRecord(host, run, podmanPath, boxes, enrolledBoxes),
        libvirtSessionRecord(host, hostReport, inventory.count { it.runtime.backend == CompartmentBackend.LIBVIRT_QEMU_SESSION }),
        libvirtSystemRecord(hostReport, inventory.count { it.runtime.backend == CompartmentBackend.LIBVIRT_QEMU_SYSTEM }, systemProbe),
        podmanSystemRecord(host),
        podmanUserRecord(host, run, podmanPath, enrolledPodman.size - enrolledBoxes),
    ).sortedBy { it.name.lowercase() }
}

private fun firstVersionLine(command: List<String>, run: (List<String>) -> ProviderOutput): Pair<String?, Boolean> = try {
    val out = run(command)
    if (out.exitCode == 0) out.stdout.lineSequence().map(String::trim).firstOrNull(String::isNotEmpty) to true else null to false
} catch (_: IOException) {
    null to false
}

internal fun distroboxRecord(
    host: HostView,
    run: (List<String>) -> ProviderOutput,
    podmanPath: String?,
    boxes: Set<String>?,
    enrolled: Int,
): ProviderRecord {
    val base = ProviderRecord(
        id = "distrobox", name = "Distrobox", family = ProviderFamily.CONTAINER,
        status = ProviderStatus.AVAILABLE, isolation = "Integrated", environments = enrolled,
    )
    val binary = findDistrobox(host)
        ?: return base.copy(
            status = ProviderStatus.NOT_INSTALLED,
            evidence = listOf("No distrobox program in ${distroboxCandidates(host).joinToString(", ")}"),
            reason = "Distrobox is not installed.",
            setup = installCommand(host, "distrobox"),
        )
    val engine = distroboxEngine(host)
    val evidence = mutableListOf("Found $binary", "Container engine: ${engine.manager ?: "none found"} (${engine.source})")
    when {
        engine.manager == null -> return base.copy(
            status = ProviderStatus.NOT_INSTALLED, evidence = evidence,
            reason = "Distrobox is installed but no container engine is. It needs Podman here.",
            setup = installCommand(host, "podman"),
        )
        engine.manager != "podman" || !engine.rootless -> return base.copy(
            status = ProviderStatus.UNSUPPORTED_HERE, backing = engine.manager, evidence = evidence,
            reason = "Distrobox uses ${engine.manager} here. This service manages rootless Podman only, so those boxes cannot be listed or started from here.",
        )
        podmanPath == null -> return base.copy(
            status = ProviderStatus.NOT_INSTALLED, backing = "podman", evidence = evidence,
            reason = "Distrobox is set to use Podman, which is not installed.",
            setup = installCommand(host, "podman"),
        )
    }
    val (versionLine, answered) = firstVersionLine(listOf(binary, "version"), run)
    val version = versionLine?.let(::parseDistroboxVersion)
    if (!answered) {
        evidence += "distrobox version did not answer"
        return base.copy(
            status = ProviderStatus.UNREACHABLE, backing = "podman", evidence = evidence,
            reason = "Distrobox is installed but did not answer. Try it in a terminal to see why.",
        )
    }
    evidence += "distrobox version: ${version ?: versionLine ?: "not reported"}"
    if (boxes == null) return base.copy(
        status = ProviderStatus.UNREACHABLE, backing = "podman", evidence = evidence,
        reason = "Podman could not list Distrobox boxes. Check rootless Podman and refresh providers.",
    )
    evidence += "${boxes.size} boxes found, $enrolled in the list"
    return base.copy(
        version = version, backing = "podman", evidence = evidence,
        capabilities = listOf("Create", "Delete", "Start and stop", "Terminal", "Upgrade", "Export and remove menu applications"),
    )
}

internal fun podmanUserRecord(host: HostView, run: (List<String>) -> ProviderOutput, podmanPath: String?, count: Int): ProviderRecord {
    val base = ProviderRecord(
        id = "podman-user", name = "Podman (you)", family = ProviderFamily.CONTAINER,
        status = ProviderStatus.AVAILABLE, isolation = "Contained", environments = count,
    )
    if (podmanPath == null) {
        return base.copy(
            status = ProviderStatus.NOT_INSTALLED, evidence = listOf("No /usr/bin/podman"),
            reason = "Podman is not installed.", setup = installCommand(host, "podman"),
        )
    }
    val (version, answered) = firstVersionLine(listOf(podmanPath, "--remote=false", "version", "--format", "{{.Client.Version}}"), run)
    if (!answered) {
        return base.copy(
            status = ProviderStatus.UNREACHABLE, evidence = listOf("Found $podmanPath", "podman version did not answer"),
            reason = "Podman is installed but did not answer for your user.",
        )
    }
    return base.copy(
        version = version,
        evidence = listOf("Found $podmanPath", "podman version: ${version ?: "not reported"}"),
        capabilities = listOf("Create", "Delete", "Start and stop", "Pause", "Terminal", "Share chosen folders, display, sound and devices"),
    )
}

/** New services report the tools the VM implementation actually invokes. Older fixture reports have no tool list. */
private fun missingVmTool(report: HostCapabilityReport) = report.tools.firstOrNull {
    it.id in setOf("QEMU_IMG", "LIBVIRT_PYTHON") && it.status != CapabilityStatus.AVAILABLE
}

private val LIBVIRT_CAPABILITY_WORDS = listOf(
    HostCapability.KVM_DEVICE to "KVM acceleration",
    HostCapability.OVMF_UEFI to "UEFI firmware",
    HostCapability.OVMF_SECURE_BOOT to "Secure boot",
    HostCapability.SWTPM to "TPM",
    HostCapability.VIRTIOFS to "Shared folders (virtiofs)",
    HostCapability.VIRTIOFS_TRANSLATE_IDS to "System shared-folder ID translation",
    HostCapability.VIRTIOFS_READONLY to "Read-only shared folders",
    HostCapability.SPICE to "SPICE display",
    HostCapability.VNC to "VNC display",
    HostCapability.USB_REDIRECT to "USB redirection",
)

internal fun libvirtSessionRecord(host: HostView, report: HostCapabilityReport, count: Int): ProviderRecord {
    val session = report.evidence.firstOrNull { it.capability == HostCapability.LIBVIRT_SESSION }
    val qemu = report.evidence.firstOrNull { it.capability == HostCapability.QEMU_SYSTEM }
    val evidence = listOfNotNull(session?.detail, qemu?.detail)
    val base = ProviderRecord(
        id = "libvirt-session", name = "libvirt (session)", family = ProviderFamily.VM,
        status = ProviderStatus.AVAILABLE, isolation = "Separate computer", environments = count, evidence = evidence,
    )
    // libvirt starts its user daemon on first use, so "installed, no socket yet" counts as available.
    val installed = session?.status == CapabilityStatus.AVAILABLE || session?.status == CapabilityStatus.UNKNOWN
    if (!installed || qemu?.status != CapabilityStatus.AVAILABLE) {
        return base.copy(
            status = ProviderStatus.NOT_INSTALLED,
            reason = if (!installed) "libvirt is not installed." else "No QEMU system emulator is installed.",
            setup = installCommand(host, "libvirt-daemon-kvm qemu-kvm python3-libvirt"),
        )
    }
    missingVmTool(report)?.let {
        return base.copy(status = if (it.status == CapabilityStatus.UNKNOWN) ProviderStatus.UNREACHABLE else ProviderStatus.NOT_INSTALLED,
            reason = it.detail, setup = if (it.status == CapabilityStatus.UNKNOWN) null else installCommand(host, "qemu-img python3-libvirt"))
    }
    return base.copy(
        capabilities = listOf("Create", "Start and stop", "Pause", "Console", "Display") +
            LIBVIRT_CAPABILITY_WORDS.filter { (capability, _) -> report.usable(capability) }.map { it.second },
    )
}

/**
 * `qemu:///system`: [probe] opens the connection as the desktop user, so polkit or group authorization decides what is
 * reported, not the socket's presence. It is AVAILABLE only when libvirt actually let this user open it; a refusal is
 * reported as UNREACHABLE with libvirt's own words, and nothing is retried with more authority.
 */
internal fun libvirtSystemRecord(
    report: HostCapabilityReport,
    count: Int = 0,
    probe: (() -> LibvirtCapabilityReply)? = null,
): ProviderRecord {
    val socket = report.evidence.firstOrNull { it.capability == HostCapability.LIBVIRT_SYSTEM }
    val base = ProviderRecord(
        id = "libvirt-system", name = "libvirt (system)", family = ProviderFamily.VM,
        status = ProviderStatus.UNSUPPORTED_HERE, isolation = "Separate computer", environments = count,
        evidence = listOfNotNull(socket?.detail),
        reason = "This report did not ask libvirt whether you may open qemu:///system.",
    )
    if (probe == null) return base
    missingVmTool(report)?.let {
        return base.copy(status = if (it.status == CapabilityStatus.UNKNOWN) ProviderStatus.UNREACHABLE else ProviderStatus.NOT_INSTALLED,
            reason = it.detail)
    }
    if (socket?.detail?.startsWith("No qemu:///system socket") == true) {
        return base.copy(status = ProviderStatus.NOT_INSTALLED, reason = "libvirt's system daemon is not running or not installed: there is no socket under /run/libvirt.",
            setup = "sudo dnf install libvirt-daemon-kvm qemu-kvm python3-libvirt (then enable the libvirt socket)")
    }
    return when (val answer = probe()) {
        is LibvirtCapabilityReply.Report ->
            if (answer.report.connection != LibvirtConnection.SYSTEM) {
                // Never report the session's answer as the system's.
                base.copy(status = ProviderStatus.UNREACHABLE, reason = "The probe answered for ${answer.report.connection.uri}, not qemu:///system.")
            } else {
                base.copy(
                    status = ProviderStatus.AVAILABLE,
                    evidence = base.evidence + "libvirt let this user open qemu:///system and listed ${answer.report.guests.size} guest architecture(s)",
                    reason = null,
                    capabilities = listOf("Create", "Start and stop", "Pause", "Console", "Display"),
                )
            }
        is LibvirtCapabilityReply.Unavailable -> base.copy(status = ProviderStatus.UNREACHABLE, reason = answer.reason)
    }
}

internal fun podmanSystemRecord(host: HostView): ProviderRecord = ProviderRecord(
    id = "podman-system", name = "Podman (system)", family = ProviderFamily.CONTAINER,
    status = ProviderStatus.UNSUPPORTED_HERE, isolation = "Contained",
    evidence = listOf(
        if (host.exists("/run/podman/podman.sock")) "/run/podman/podman.sock exists" else "No system Podman socket at /run/podman/podman.sock",
    ),
    reason = SYSTEM_SERVICE_REASON,
)
