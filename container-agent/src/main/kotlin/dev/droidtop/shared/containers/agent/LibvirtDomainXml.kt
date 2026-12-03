package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.CapabilityStatus
import dev.droidtop.shared.containers.engine.HostCapability
import dev.droidtop.shared.containers.engine.HostCapabilityReport
import dev.droidtop.shared.containers.engine.VmAcceleration
import dev.droidtop.shared.containers.engine.VmBus
import dev.droidtop.shared.containers.engine.VmDisk
import dev.droidtop.shared.containers.engine.VmDiskFormat
import dev.droidtop.shared.containers.engine.VmDisplay
import dev.droidtop.shared.containers.engine.VmFirmware
import dev.droidtop.shared.containers.engine.VmGuest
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

/** Renders libvirt domain XML for a `qemu:///session` guest. Pure: it reads nothing from the host. */
internal fun renderDomainXml(spec: VmSpec): String {
    val kvm = spec.acceleration == VmAcceleration.KVM
    val windows = spec.guest == VmGuest.WINDOWS_11
    val uefi = spec.firmware != VmFirmware.BIOS
    val ignition = spec.provisioning as? VmProvisioning.Ignition
    val disks = spec.disks + listOfNotNull(
        (spec.provisioning as? VmProvisioning.CloudInit)?.let {
            VmDisk(it.seedIsoPath, VmDiskFormat.RAW, VmBus.SATA, cdrom = true, readOnly = true)
        },
    )

    val os = mutableListOf(node("type", "arch" to "x86_64", "machine" to "q35", text = "hvm"))
    if (uefi) {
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

    val features = mutableListOf(node("acpi"), node("apic"))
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
    devices += node("controller", "type" to "usb", "model" to "qemu-xhci")
    val letters = mutableMapOf(VmBus.VIRTIO to 0, VmBus.SATA to 0)
    for (disk in disks) {
        val index = letters.getValue(disk.bus).also { letters[disk.bus] = it + 1 }
        require(index < 26) { "Too many disks on one bus" }
        val dev = (if (disk.bus == VmBus.VIRTIO) "vd" else "sd") + ('a' + index)
        val children = mutableListOf(
            // Optical media is always raw, whatever format the spec carried.
            node("driver", "name" to "qemu", "type" to if (disk.cdrom) "raw" else disk.format.name.lowercase()),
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
    if (spec.network == VmNetwork.USER) {
        devices += node("interface", "type" to "user", children = listOf(node("model", "type" to "virtio")))
    }
    if (spec.tpm) {
        devices += node(
            "tpm", "model" to "tpm-crb",
            children = listOf(node("backend", "type" to "emulator", "version" to "2.0")),
        )
    }
    // The serial console is the preview surface the agent already samples (LibvirtSerialConsole.kt).
    devices += node("serial", "type" to "pty", children = listOf(node("target", "port" to "0")))
    devices += node("console", "type" to "pty", children = listOf(node("target", "type" to "serial", "port" to "0")))
    devices += node(
        "channel", "type" to "unix",
        children = listOf(node("target", "type" to "virtio", "name" to "org.qemu.guest_agent.0")),
    )
    devices += node("input", "type" to "tablet", "bus" to "usb")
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
        devices += node("sound", "model" to "ich9", children = listOf(node("audio", "id" to "1")))
    }
    devices += node("rng", "model" to "virtio", children = listOf(node("backend", "model" to "random", text = "/dev/urandom")))
    devices += node("memballoon", "model" to "virtio")

    val top = mutableListOf(
        node("name", text = spec.name),
        node("memory", "unit" to "MiB", text = spec.memoryMiB.toString()),
        node("currentMemory", "unit" to "MiB", text = spec.memoryMiB.toString()),
    )
    if (spec.shares.isNotEmpty()) {
        // virtiofs maps guest RAM from the host, so the memory must be shared.
        top += node("memoryBacking", children = listOf(node("source", "type" to "memfd"), node("access", "mode" to "shared")))
    }
    top += node("vcpu", "placement" to "static", text = spec.cpus.toString())
    // libvirt takes firmware="efi" for UEFI guests and no attribute for BIOS guests.
    top += if (uefi) node("os", "firmware" to "efi", children = os) else node("os", children = os)
    top += node("features", children = features)
    top += if (kvm) node("cpu", "mode" to "host-passthrough", "check" to "none") else node("cpu", "mode" to "custom", children = listOf(node("model", "fallback" to "allow", text = "qemu64")))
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

/** The host capabilities [spec] cannot run without. */
internal fun requiredHostCapabilities(spec: VmSpec): Set<HostCapability> = buildSet {
    add(HostCapability.QEMU_SYSTEM)
    add(HostCapability.LIBVIRT_SESSION)
    if (spec.acceleration == VmAcceleration.KVM) add(HostCapability.KVM_DEVICE)
    if (spec.firmware != VmFirmware.BIOS) add(HostCapability.OVMF_UEFI)
    if (spec.firmware == VmFirmware.UEFI_SECURE_BOOT) add(HostCapability.OVMF_SECURE_BOOT)
    if (spec.tpm) add(HostCapability.SWTPM)
    if (spec.shares.isNotEmpty()) add(HostCapability.VIRTIOFS)
    when (spec.display) {
        VmDisplay.SPICE -> add(HostCapability.SPICE)
        VmDisplay.VNC -> add(HostCapability.VNC)
        VmDisplay.NONE -> Unit
    }
}

/** What stops [spec] from running here: each missing capability with the probe's own explanation. Empty means ready. */
internal fun unmetHostRequirements(spec: VmSpec, report: HostCapabilityReport): List<String> =
    requiredHostCapabilities(spec).sorted().mapNotNull { capability ->
        val evidence = report.evidence.firstOrNull { it.capability == capability }
        // LIBVIRT_SESSION is socket-activated, so an unconfirmed session socket is not a blocker on its own.
        val acceptable = evidence?.status == CapabilityStatus.AVAILABLE ||
            (capability == HostCapability.LIBVIRT_SESSION && evidence?.status == CapabilityStatus.UNKNOWN)
        if (acceptable) null else "$capability: ${evidence?.detail ?: "not probed"}"
    }

/** `qemu-img create` arguments for each disk that does not exist yet. */
internal fun diskCreationCommands(spec: VmSpec): List<List<String>> =
    spec.disks.filter { it.createSizeGiB != null }.map { disk ->
        listOf("/usr/bin/qemu-img", "create", "-f", disk.format.name.lowercase(), "--", disk.path, "${disk.createSizeGiB}G")
    }
