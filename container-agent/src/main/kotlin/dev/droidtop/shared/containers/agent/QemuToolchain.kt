package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.CapabilityStatus
import dev.droidtop.shared.containers.engine.GuestArch
import dev.droidtop.shared.containers.engine.HostCapability
import dev.droidtop.shared.containers.engine.HostCapabilityReport
import dev.droidtop.shared.containers.engine.LibvirtCapabilityReport
import dev.droidtop.shared.containers.engine.VmAcceleration
import dev.droidtop.shared.containers.engine.VmFirmware
import dev.droidtop.shared.containers.engine.VmSpec

/**
 * Where the QEMU programs come from. The daemon uses the distro's QEMU and libvirt; a custom optimized QEMU
 * replaces this one by supplying paths, with no change to the domain generator.
 */
internal interface QemuToolchain {
    /** The emulator to name in the domain, or null to let libvirt pick the one it finds for the architecture. */
    fun emulator(arch: GuestArch): String?

    /** The program that creates and converts disk images. */
    val imageTool: String
}

/** The distro's own QEMU: libvirt chooses the emulator and `qemu-img` is the packaged one. */
internal object SystemQemuToolchain : QemuToolchain {
    override fun emulator(arch: GuestArch): String? = null
    override val imageTool: String = "/usr/bin/qemu-img"
}

/** A QEMU installed elsewhere, such as an optimized build, named per architecture. */
internal class CustomQemuToolchain(
    private val emulators: Map<GuestArch, String>,
    override val imageTool: String,
) : QemuToolchain {
    init {
        require(imageTool.startsWith("/") && emulators.values.all { it.startsWith("/") }) { "Name the QEMU programs by absolute path" }
    }

    override fun emulator(arch: GuestArch): String? = emulators[arch]
}

/**
 * What the host can run for [spec], judged from libvirt's own capability report. Empty means the architecture and
 * accelerator are available; emulation is allowed only when the spec asked for TCG.
 */
internal fun unmetGuestRequirements(
    spec: VmSpec,
    report: LibvirtCapabilityReport,
    host: HostCapabilityReport? = null,
): List<String> {
    val guest = report.guest(spec.arch.libvirtName)
        ?: return listOf("${spec.arch.libvirtName}: libvirt reports no emulator for this architecture")
    val machine = spec.machine
    val problems = mutableListOf<String>()
    when (spec.acceleration) {
        VmAcceleration.KVM ->
            if (!guest.kvm) problems += "${spec.arch.libvirtName}: not available under KVM on this ${report.hostArch} host; ask for TCG emulation"
        VmAcceleration.TCG ->
            if (!guest.tcg) problems += "${spec.arch.libvirtName}: libvirt does not offer TCG emulation for it"
    }
    if (machine != null && guest.machines.isNotEmpty() && machine !in guest.machines) {
        problems += "${spec.arch.libvirtName}: machine '$machine' is not among the machines libvirt lists"
    }
    // Only an answer libvirt actually gave counts. A missing answer says nothing about firmware, so the host's
    // descriptor evidence decides instead (see unmetHostRequirements).
    if (spec.firmware != VmFirmware.BIOS && guest.domainCapabilitiesKnown && !guest.firmwareAutoselect && guest.firmwareLoaders.isEmpty()) {
        val descriptors = host?.evidence?.firstOrNull { it.capability == HostCapability.OVMF_UEFI }?.takeIf { it.status == CapabilityStatus.AVAILABLE }
        problems += "${spec.arch.libvirtName}: libvirt reports no UEFI firmware for it" +
            if (descriptors != null) " (the host lists firmware descriptors, which libvirt did not use)" else ""
    }
    // USB passthrough is checked only against an answer libvirt gave; no answer says nothing, and the host probe decides the rest.
    if ((spec.usbDevices.isNotEmpty() || spec.cameras.isNotEmpty()) && guest.domainCapabilitiesKnown && "usb" !in guest.hostdevSubsystems) {
        problems += "${spec.arch.libvirtName}: libvirt does not offer USB host devices on this connection"
    }
    return problems
}
