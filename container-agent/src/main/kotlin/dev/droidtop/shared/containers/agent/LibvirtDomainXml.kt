package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.CapabilityStatus
import dev.droidtop.shared.containers.engine.GuestArchCapability
import dev.droidtop.shared.containers.engine.HostCapability
import dev.droidtop.shared.containers.engine.HostCapabilityReport
import dev.droidtop.shared.containers.engine.LibvirtConnection
import dev.droidtop.shared.containers.engine.GuestArch
import dev.droidtop.shared.containers.engine.VmAcceleration
import dev.droidtop.shared.containers.engine.VmBus
import dev.droidtop.shared.containers.engine.VmDisk
import dev.droidtop.shared.containers.engine.VmDiskFormat
import dev.droidtop.shared.containers.engine.VmDisplay
import dev.droidtop.shared.containers.engine.VmFirmware
import dev.droidtop.shared.containers.engine.VmGuest
import dev.droidtop.shared.containers.engine.VmHomeAccess
import dev.droidtop.shared.containers.engine.VmNetwork
import dev.droidtop.shared.containers.engine.VmProvisioning
import dev.droidtop.shared.containers.engine.VmSpec
import dev.droidtop.shared.containers.engine.VmVideo

/** A minimal XML tree so every attribute and text value goes through one escaper. */
private class Node(val name: String, val attrs: List<Pair<String, String>> = emptyList(), val text: String? = null, val children: List<Node> = emptyList())

private fun node(name: String, vararg attrs: Pair<String, String>, text: String? = null, children: List<Node> = emptyList()) =
    Node(name, attrs.toList(), text, children)

private fun escape(value: String): String = buildString {
    for (c in value) when (c) {
        '&' -> append("&amp;")
        '<' -> append("&lt;")
        '>' -> append("&gt;")
        '"' -> append("&quot;")
        '\'' -> append("&apos;")
        else -> append(c)
    }
}

private fun render(node: Node, depth: Int, out: StringBuilder) {
    val pad = "  ".repeat(depth)
    out.append(pad).append('<').append(node.name)
    for ((k, v) in node.attrs) out.append(' ').append(k).append("=\"").append(escape(v)).append('"')
    when {
        node.children.isNotEmpty() -> {
            out.append(">\n")
            node.children.forEach { render(it, depth + 1, out) }
            out.append(pad).append("</").append(node.name).append(">\n")
        }
        node.text != null -> out.append('>').append(escape(node.text)).append("</").append(node.name).append(">\n")
        else -> out.append("/>\n")
    }
}

private const val QEMU_NS = "http://libvirt.org/schemas/domain/qemu/1.0"

/** Renders libvirt domain XML for a guest on [VmSpec.connection]. Pure: it reads nothing from the host. */
internal fun renderDomainXml(spec: VmSpec, toolchain: QemuToolchain = SystemQemuToolchain): String {
    // Home access names no path; the agent must have turned it into the home share first. Never emit a domain that
    // quietly lacks the folder the person asked for.
    require(spec.home == VmHomeAccess.NONE || spec.shares.any { it.tag == VmSpec.HOME_SHARE_TAG }) {
        "The home folder share must be resolved before the domain is rendered"
    }
    val arch = spec.arch
    val x86 = arch == GuestArch.X86_64
    val kvm = spec.acceleration == VmAcceleration.KVM
    val windows = spec.guest == VmGuest.WINDOWS_11
    val uefi = spec.firmware != VmFirmware.BIOS
    val ignition = spec.provisioning as? VmProvisioning.Ignition
    val disks = spec.disks + listOfNotNull(
        (spec.provisioning as? VmProvisioning.CloudInit)?.let {
            // cloud-init finds its seed by the cidata label on any block device, so other machines get a plain
            // read-only virtio disk and avoid depending on an optical bus they may lack.
            if (x86) VmDisk(it.seedIsoPath, VmDiskFormat.RAW, VmBus.SATA, cdrom = true, readOnly = true)
            else VmDisk(it.seedIsoPath, VmDiskFormat.RAW, VmBus.VIRTIO, readOnly = true)
        },
    )

    val os = mutableListOf(node("type", "arch" to arch.libvirtName, "machine" to (spec.machine ?: arch.defaultMachine), text = "hvm"))
    if (uefi && x86) {
        val secure = if (spec.firmware == VmFirmware.UEFI_SECURE_BOOT) "yes" else "no"
        os += node(
            "firmware",
            children = listOf(
                node("feature", "enabled" to secure, "name" to "enrolled-keys"),
                node("feature", "enabled" to secure, "name" to "secure-boot"),
            ),
        )
        if (spec.firmware == VmFirmware.UEFI_SECURE_BOOT) os += node("loader", "secure" to "yes")
    }

    val features = when (arch) {
        GuestArch.X86_64 -> mutableListOf(node("acpi"), node("apic"))
        GuestArch.AARCH64 -> mutableListOf(node("acpi"), node("gic", "version" to "3"))
        else -> mutableListOf<Node>()
    }
    if (spec.firmware == VmFirmware.UEFI_SECURE_BOOT) features += node("smm", "state" to "on")
    if (windows) {
        features += node(
            "hyperv", "mode" to "custom",
            children = listOf(
                node("relaxed", "state" to "on"),
                node("vapic", "state" to "on"),
                node("spinlocks", "state" to "on", "retries" to "8191"),
            ),
        )
    }

    val devices = mutableListOf<Node>()
    toolchain.emulator(arch)?.let { devices += node("emulator", text = it) }
    if (arch.hasUsb) devices += node("controller", "type" to "usb", "model" to "qemu-xhci")
    // SATA and USB disks share libvirt's `sd` namespace, so they share one counter.
    val letters = mutableMapOf("vd" to 0, "sd" to 0)
    for (disk in disks) {
        val prefix = if (disk.bus == VmBus.VIRTIO) "vd" else "sd"
        val index = letters.getValue(prefix).also { letters[prefix] = it + 1 }
        require(index < 26) { "Too many disks on one bus" }
        val dev = prefix + ('a' + index)
        val children = mutableListOf(
            // Optical media is always raw, whatever format the spec carried.
            node(
                "driver", "name" to "qemu", "type" to if (disk.cdrom) "raw" else disk.format.name.lowercase(),
                // Only the virtio disks get the I/O thread; optical media and SATA do not support it.
                *(if (spec.iothreads && disk.bus == VmBus.VIRTIO) arrayOf("iothread" to "1") else emptyArray()),
            ),
            node("source", "file" to disk.path),
            node("target", "dev" to dev, "bus" to disk.bus.name.lowercase()),
        )
        if (disk.readOnly || disk.cdrom) children += node("readonly")
        disk.bootOrder?.let { children += node("boot", "order" to it.toString()) }
        devices += node("disk", "type" to "file", "device" to if (disk.cdrom) "cdrom" else "disk", children = children)
    }
    for (share in spec.shares) {
        val children = mutableListOf(
            node("driver", "type" to "virtiofs"),
            node("source", "dir" to share.hostDir),
            node("target", "dir" to share.tag),
        )
        if (share.readOnly) children += node("readonly")
        devices += node("filesystem", "type" to "mount", "accessmode" to "passthrough", children = children)
    }
    when (spec.network) {
        VmNetwork.USER -> devices += node("interface", "type" to "user", children = listOf(node("model", "type" to "virtio")))
        VmNetwork.BRIDGE -> devices += node(
            "interface", "type" to "bridge",
            children = listOf(node("source", "bridge" to requireNotNull(spec.bridge)), node("model", "type" to "virtio")),
        )
        VmNetwork.NONE -> Unit
    }
    if (spec.tpm) {
        devices += node(
            "tpm", "model" to "tpm-crb",
            children = listOf(node("backend", "type" to "emulator", "version" to "2.0")),
        )
    }
    // The serial console is the preview surface the agent already samples (LibvirtSerialConsole.kt).
    // s390x has no ISA serial port; its console is the SCLP line-mode terminal.
    if (arch == GuestArch.S390X) {
        devices += node("console", "type" to "pty", children = listOf(node("target", "type" to "sclp", "port" to "0")))
    } else {
        devices += node("serial", "type" to "pty", children = listOf(node("target", "port" to "0")))
        devices += node("console", "type" to "pty", children = listOf(node("target", "type" to "serial", "port" to "0")))
    }
    devices += node(
        "channel", "type" to "unix",
        children = listOf(node("target", "type" to "virtio", "name" to "org.qemu.guest_agent.0")),
    )
    if (arch.hasUsb) {
        devices += node("input", "type" to "tablet", "bus" to "usb")
        // x86 has a PS/2 keyboard by default; the other machines need a USB one.
        if (!x86) devices += node("input", "type" to "keyboard", "bus" to "usb")
    }
    if (spec.display != VmDisplay.NONE) {
        val spice = spec.display == VmDisplay.SPICE
        val gl = spec.video == VmVideo.VIRTIO_3D
        devices += node(
            "graphics", "type" to spec.display.name.lowercase(),
            children = buildList {
                add(node("listen", "type" to "none"))
                if (spice) {
                    add(node("image", "compression" to "off"))
                    add(node("gl", "enable" to if (gl) "yes" else "no"))
                }
            },
        )
        if (spice) {
            devices += node(
                "channel", "type" to "spicevmc",
                children = listOf(node("target", "type" to "virtio", "name" to "com.redhat.spice.0")),
            )
        }
        val model = when (spec.video) {
            VmVideo.VIRTIO, VmVideo.VIRTIO_3D -> "virtio"
            VmVideo.QXL -> "qxl"
            VmVideo.VGA -> "vga"
        }
        val modelChildren = if (gl) listOf(node("acceleration", "accel3d" to "yes")) else emptyList()
        devices += node(
            "video",
            children = listOf(node("model", "type" to model, "heads" to "1", "primary" to "yes", children = modelChildren)),
        )
    }
    spec.pipewireRuntimeDir?.let {
        devices += node("audio", "id" to "1", "type" to "pipewire", "runtimeDir" to it)
        devices += node("sound", "model" to if (x86) "ich9" else "usb", children = listOf(node("audio", "id" to "1")))
    }
    devices += node("rng", "model" to "virtio", children = listOf(node("backend", "model" to "random", text = "/dev/urandom")))
    devices += node("memballoon", "model" to "virtio")

    val top = mutableListOf(
        node("name", text = spec.name),
        node("memory", "unit" to "MiB", text = spec.memoryMiB.toString()),
        node("currentMemory", "unit" to "MiB", text = spec.memoryMiB.toString()),
    )
    if (spec.shares.isNotEmpty() || spec.hugepages) {
        val backing = mutableListOf<Node>()
        if (spec.hugepages) backing += node("hugepages")
        if (spec.shares.isNotEmpty()) {
            // virtiofs maps guest RAM from the host, so the memory must be shared.
            backing += node("source", "type" to "memfd")
            backing += node("access", "mode" to "shared")
        }
        top += node("memoryBacking", children = backing)
    }
    top += node("vcpu", "placement" to "static", text = spec.cpus.toString())
    if (spec.iothreads) top += node("iothreads", text = "1")
    if (spec.cpuPinning.isNotEmpty() || spec.emulatorCpus.isNotEmpty()) {
        top += node(
            "cputune",
            children = spec.cpuPinning.mapIndexed { vcpu, host -> node("vcpupin", "vcpu" to vcpu.toString(), "cpuset" to host.toString()) } +
                listOfNotNull(spec.emulatorCpus.takeIf { it.isNotEmpty() }?.let { node("emulatorpin", "cpuset" to it.joinToString(",")) }),
        )
    }
    // libvirt takes firmware="efi" for UEFI guests and no attribute for BIOS guests.
    top += if (uefi) node("os", "firmware" to "efi", children = os) else node("os", children = os)
    if (features.isNotEmpty()) top += node("features", children = features)
    when {
        kvm -> top += node("cpu", "mode" to "host-passthrough", "check" to "none")
        x86 -> top += node("cpu", "mode" to "custom", children = listOf(node("model", "fallback" to "allow", text = "qemu64")))
        arch == GuestArch.AARCH64 -> top += node("cpu", "mode" to "custom", children = listOf(node("model", "fallback" to "allow", text = "max")))
        // The other machines use QEMU's own default CPU under emulation.
    }
    top += node(
        "clock", "offset" to if (windows) "localtime" else "utc",
        children = if (windows) listOf(node("timer", "name" to "hypervclock", "present" to "yes")) else emptyList(),
    )
    top += node("on_poweroff", text = "destroy")
    top += node("on_reboot", text = "restart")
    top += node("on_crash", text = "destroy")
    top += node("devices", children = devices)
    if (ignition != null) {
        top += node(
            "qemu:commandline",
            children = listOf(
                node("qemu:arg", "value" to "-fw_cfg"),
                node("qemu:arg", "value" to "name=opt/com.coreos/config,file=${ignition.configPath}"),
            ),
        )
    }

    val root = Node(
        "domain",
        buildList {
            add("type" to if (kvm) "kvm" else "qemu")
            if (ignition != null) add("xmlns:qemu" to QEMU_NS)
        },
        children = top,
    )
    return buildString { render(root, 0, this) }
}

/**
 * Why host folders (the home folder included) are refused on `qemu:///system`. The device is rendered with
 * accessmode='passthrough', which on the root daemon lets guest root create files owned by host root, setuid included.
 * libvirt's `<idmap>` could narrow that to the desktop user's UID/GID, but its guarantees for the root daemon's
 * virtiofsd are not established here, and `<readonly/>` for virtiofs needs libvirt 11 and virtiofsd 1.13, which nothing
 * here verifies. Until both are proven, the share is refused rather than defined with a claim it cannot keep.
 */
internal const val SYSTEM_SHARE_REFUSAL =
    "Shared folders and home access are not offered on qemu:///system: libvirt's root-run virtiofsd would let the guest's root create " +
        "files owned by host root, and mapping the guest to your own user, or making the share read-only (which needs libvirt 11 and virtiofsd 1.13), " +
        "cannot be verified here. Use a session VM for shared folders. Nothing was created or changed."

/** The host capabilities [spec] cannot run without. */
internal fun requiredHostCapabilities(spec: VmSpec): Set<HostCapability> = buildSet {
    add(HostCapability.QEMU_SYSTEM)
    add(if (spec.connection == LibvirtConnection.SYSTEM) HostCapability.LIBVIRT_SYSTEM else HostCapability.LIBVIRT_SESSION)
    if (spec.acceleration == VmAcceleration.KVM) add(HostCapability.KVM_DEVICE)
    if (spec.firmware != VmFirmware.BIOS) add(HostCapability.OVMF_UEFI)
    if (spec.firmware == VmFirmware.UEFI_SECURE_BOOT) add(HostCapability.OVMF_SECURE_BOOT)
    if (spec.tpm) add(HostCapability.SWTPM)
    if (spec.shares.isNotEmpty() || spec.home != VmHomeAccess.NONE) add(HostCapability.VIRTIOFS)
    // Only a session QEMU needs the setuid bridge helper; the system daemon attaches bridges itself, as root.
    if (spec.network == VmNetwork.BRIDGE && spec.connection == LibvirtConnection.SESSION) add(HostCapability.QEMU_BRIDGE_HELPER)
    when (spec.display) {
        VmDisplay.SPICE -> add(HostCapability.SPICE)
        VmDisplay.VNC -> add(HostCapability.VNC)
        VmDisplay.NONE -> Unit
    }
}

/**
 * What stops [spec] from running here: each missing capability with the probe's own explanation. Empty means ready.
 *
 * UEFI has two witnesses: the firmware descriptor files and libvirt's domain capabilities. When libvirt answered for
 * this architecture ([guest] is known), it is the one that will define the domain, so it decides and
 * [unmetGuestRequirements] reports it. Otherwise the descriptors decide here. The two never both refuse, and a
 * disagreement is reported once, in words.
 */
internal fun unmetHostRequirements(spec: VmSpec, report: HostCapabilityReport, guest: GuestArchCapability? = null): List<String> =
    requiredHostCapabilities(spec).sorted().filterNot { it == HostCapability.OVMF_UEFI && guest?.domainCapabilitiesKnown == true }.mapNotNull { capability ->
        val evidence = report.evidence.firstOrNull { it.capability == capability }
        // LIBVIRT_SESSION is socket-activated, so an unconfirmed session socket is not a blocker on its own. The system
        // socket has no such grace: it is there and reachable, or the request is refused with the probe's reason.
        val acceptable = evidence?.status == CapabilityStatus.AVAILABLE ||
            (capability == HostCapability.LIBVIRT_SESSION && evidence?.status == CapabilityStatus.UNKNOWN)
        if (acceptable) null else "$capability: ${evidence?.detail ?: "not probed"}"
    } + listOfNotNull(
        SYSTEM_SHARE_REFUSAL.takeIf { spec.connection == LibvirtConnection.SYSTEM && (spec.shares.isNotEmpty() || spec.home != VmHomeAccess.NONE) },
        spec.bridge?.takeIf { spec.connection == LibvirtConnection.SESSION && !bridgeAllowed(it, report.bridges) }?.let { "Bridge $it is not allowed by QEMU's bridge helper policy (allowed: ${report.bridges.joinToString().ifEmpty { "none" }})" },
    )

/** `qemu-img create` arguments for each disk that does not exist yet. */
internal fun diskCreationCommands(spec: VmSpec, toolchain: QemuToolchain = SystemQemuToolchain): List<List<String>> =
    spec.disks.filter { it.createSizeGiB != null }.map { disk ->
        listOf(toolchain.imageTool, "create", "-f", disk.format.name.lowercase(), "--", disk.path, "${disk.createSizeGiB}G")
    }

/** Whether a bridge list from the probe permits [bridge]: named, or `all` without a `!NAME` denial. */
internal fun bridgeAllowed(bridge: String, bridges: List<String>): Boolean =
    bridge in bridges || ("all" in bridges && "!$bridge" !in bridges)
