package dev.droidtop.shared.containers.engine

import kotlinx.serialization.Serializable

/** A declarative description of a session VM. The agent turns it into libvirt domain XML; it never edits a live domain. */
@Serializable
data class VmSpec(
    val name: String,
    /**
     * Where the domain is defined. [LibvirtConnection.SYSTEM] is the root `libvirtd`, reached with the user's own libvirt
     * authorization; a VM there runs as libvirt's QEMU user, so it cannot use this user's PipeWire runtime directory.
     */
    val connection: LibvirtConnection = LibvirtConnection.SESSION,
    val guest: VmGuest = VmGuest.LINUX,
    val arch: GuestArch = GuestArch.X86_64,
    /** A libvirt machine type such as `q35` or `virt`. Null picks the architecture's usual one. */
    val machine: String? = null,
    val cpus: Int,
    val memoryMiB: Int,
    val acceleration: VmAcceleration = VmAcceleration.KVM,
    val firmware: VmFirmware = VmFirmware.UEFI,
    /** A software TPM 2.0 (swtpm). Windows 11 requires it. */
    val tpm: Boolean = false,
    val disks: List<VmDisk>,
    val provisioning: VmProvisioning? = null,
    val shares: List<VirtiofsShare> = emptyList(),
    /**
     * The desktop user's whole home folder. The spec carries only the access level; the agent resolves the real home
     * directory of the user it runs as when the VM is defined, so no path is ever written into a spec by a client. It
     * becomes the virtiofs share tagged [HOME_SHARE_TAG].
     */
    val home: VmHomeAccess = VmHomeAccess.NONE,
    val network: VmNetwork = VmNetwork.USER,
    /** The host bridge for [VmNetwork.BRIDGE], such as `virbr0`. Null for every other mode. */
    val bridge: String? = null,
    val display: VmDisplay = VmDisplay.SPICE,
    val video: VmVideo = VmVideo.VIRTIO,
    /** The PipeWire runtime directory for guest audio, such as `/run/user/1000`. Null gives the guest no sound device. */
    val pipewireRuntimeDir: String? = null,
    /** Host CPU numbers the guest's virtual CPUs run on, one per vCPU in order. Empty leaves placement to the host. */
    val cpuPinning: List<Int> = emptyList(),
    /** Host CPUs for QEMU's own emulator threads. Empty leaves them unpinned. */
    val emulatorCpus: List<Int> = emptyList(),
    /** Back guest memory with huge pages. Fails to start if the host has none reserved. */
    val hugepages: Boolean = false,
    /** Run virtio disk I/O in a dedicated thread. */
    val iothreads: Boolean = false,
    /** Route sound through the private SPICE display connection rather than the host's PipeWire socket. */
    val spiceAudio: Boolean = false,
    /** Discard writes to writable guest disks at power off, never to shared host paths. */
    val discardDiskChanges: Boolean = false,
    /**
     * Let the guest record from this desktop's microphone. Sound alone is playback only: the guest's sound codec is
     * output-only unless this is true. Needs an x86_64 guest (the HDA duplex codec) and one route: direct PipeWire sound on a
     * session VM, or [spiceAudio], where the guest's recording travels over the SPICE record channel and reaches this
     * desktop's microphone only while the VM viewer is open and the person's viewer was started with the microphone granted.
     */
    val microphone: Boolean = false,
    /**
     * Host USB device nodes (`/dev/bus/usb/BBB/DDD`) handed to the guest, each chosen by the person. A node names a bus
     * position, not a device identity, so the agent re-checks every one against a fresh probe before it attaches it.
     */
    val usbDevices: List<String> = emptyList(),
    /**
     * USB cameras handed to the guest, each chosen by the person as the `/dev/videoN` node they saw and the USB device the
     * probe mapped it to. The guest receives the whole USB device, so anything else it carries (a microphone, buttons) goes
     * too. The agent re-maps every camera against a fresh probe and refuses a changed or missing one.
     */
    val cameras: List<VmUsbCamera> = emptyList(),
) {
    init {
        require((network == VmNetwork.BRIDGE) == (bridge != null)) { "Name a bridge when, and only when, the network is BRIDGE" }
        require(bridge == null || BRIDGE_NAME.matches(bridge)) { "Use a bridge name of up to 15 letters, digits, dots, dashes or underscores" }
        require(machine == null || MACHINE.matches(machine)) { "Use a machine type of letters, digits, dots, dashes or underscores" }
        require(NAME.matches(name)) { "Use a VM name of 1 to 64 letters, digits, dots, dashes or underscores" }
        require(cpus in 1..256) { "Use 1 to 256 virtual CPUs" }
        require(memoryMiB in 256..4_194_304) { "Use 256 MiB to 4 TiB of memory" }
        require(disks.isNotEmpty() && disks.size <= 16) { "Attach 1 to 16 disks" }
        require(disks.map(VmDisk::path).toSet().size == disks.size) { "Each disk path must be used once" }
        require(shares.size <= 16 && shares.map(VirtiofsShare::tag).toSet().size == shares.size) {
            "Use up to 16 shares with distinct tags"
        }
        (provisioning as? VmProvisioning.CloudInit)?.let {
            require(!it.generated || guest == VmGuest.LINUX) { "Generated NoCloud seeds require Linux" }
            require(!it.mountFolders || shares.isNotEmpty()) { "Mounting folders requires at least one share" }
            require(disks.none { disk -> disk.path == it.seedIsoPath }) { "The seed must have a separate path" }
            require(!it.mountHome || (home != VmHomeAccess.NONE && guest == VmGuest.LINUX)) {
                "Mounting the home folder in the guest needs a Linux guest and home access"
            }
        }
        require(connection == LibvirtConnection.SESSION || pipewireRuntimeDir == null) {
            "A system VM runs as libvirt's QEMU user and cannot use your PipeWire sound; choose a session VM for sound"
        }
        pipewireRuntimeDir?.let { requireAbsolutePath(it, "PipeWire runtime directory") }
        require(!spiceAudio || (display == VmDisplay.SPICE && pipewireRuntimeDir == null)) {
            "SPICE sound needs a SPICE display and cannot be combined with a PipeWire runtime directory"
        }
        require(!microphone || pipewireRuntimeDir != null || spiceAudio) {
            "A microphone needs sound: PipeWire sound on a session VM, or SPICE sound with a SPICE display"
        }
        require(!microphone || arch == GuestArch.X86_64) { "A microphone is offered to x86_64 guests only" }
        val usbNodes = usbDevices + cameras.map(VmUsbCamera::usbNode)
        require(usbNodes.size <= 8 && usbNodes.toSet().size == usbNodes.size) {
            "Attach up to 8 different USB devices; a camera is one of them and cannot also be listed as a USB device"
        }
        require(cameras.map(VmUsbCamera::videoNode).toSet().size == cameras.size) { "Choose each camera once" }
        require(usbDevices.all { USB_NODE.matches(it) }) { "Name USB devices as /dev/bus/usb/BBB/DDD" }
        require(usbNodes.isEmpty() || arch.hasUsb) { "This machine has no USB bus" }
        require(cpuPinning.isEmpty() || cpuPinning.size == cpus) { "Pin every virtual CPU or none: ${cpuPinning.size} given for $cpus" }
        require(cpuPinning.toSet().size == cpuPinning.size) { "Pin each virtual CPU to a different host CPU" }
        require((cpuPinning + emulatorCpus).all { it in 0..4095 }) { "Use host CPU numbers from 0 to 4095" }
        require(emulatorCpus.toSet().size == emulatorCpus.size && emulatorCpus.size <= 256) { "List each emulator CPU once" }
        arch.validate(this)
        if (guest == VmGuest.WINDOWS_11) {
            require(arch == GuestArch.X86_64) { "Windows 11 guests are supported on x86_64 only" }
            require(firmware != VmFirmware.BIOS) { "Windows 11 needs UEFI firmware" }
            require(tpm) { "Windows 11 needs a TPM 2.0" }
            require(acceleration == VmAcceleration.KVM) { "Windows 11 needs KVM acceleration" }
            require(video != VmVideo.VIRTIO) { "Windows has no in-box virtio GPU driver; choose QXL or VGA until the driver ISO is attached" }
        }
        require(video != VmVideo.VIRTIO_3D || display == VmDisplay.SPICE) { "3D acceleration needs the SPICE display" }
    }

    companion object {
        /** The virtiofs tag of the home share; the guest mounts it by this name. */
        const val HOME_SHARE_TAG = "home"
        private val NAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
        private val USB_NODE = Regex("/dev/bus/usb/[0-9]{3}/[0-9]{3}")
        private val BRIDGE_NAME = Regex("[A-Za-z][A-Za-z0-9_.-]{0,14}")
        private val MACHINE = Regex("[a-z0-9][a-z0-9._-]{0,63}")
    }
}

/**
 * One camera the person chose for a VM: the video node they were shown and the USB device the agent's probe mapped it to.
 * Both are kept so a node that later maps to another device, or none, is refused instead of attaching something else.
 */
@Serializable
data class VmUsbCamera(val videoNode: String, val usbNode: String) {
    init {
        require(Regex("/dev/video[0-9]+").matches(videoNode)) { "Name a camera as /dev/videoN" }
        require(Regex("/dev/bus/usb/[0-9]{3}/[0-9]{3}").matches(usbNode)) { "Name the camera's USB device as /dev/bus/usb/BBB/DDD" }
    }
}

@Serializable
enum class VmGuest { LINUX, WINDOWS_11, ANDROID, OTHER }

/**
 * A guest architecture and what its usual machine can and cannot carry. A guest whose architecture differs from the
 * host's runs under TCG emulation; that is a property of the host, checked against the capability report, not here.
 */
@Serializable
enum class GuestArch(val libvirtName: String, val defaultMachine: String) {
    X86_64("x86_64", "q35"),
    AARCH64("aarch64", "virt"),
    RISCV64("riscv64", "virt"),
    PPC64LE("ppc64le", "pseries"),
    S390X("s390x", "s390-ccw-virtio");

    /** True for machines with a PCI bus and USB controller to host display, input and sound. */
    val hasUsb: Boolean get() = this != S390X

    internal fun validate(spec: VmSpec) {
        val x86 = this == X86_64
        require(x86 || spec.firmware != VmFirmware.UEFI_SECURE_BOOT) { "Secure boot is offered on x86_64 only" }
        require(this != AARCH64 || spec.firmware != VmFirmware.BIOS) { "aarch64 guests boot through UEFI" }
        require(x86 || !spec.tpm) { "A TPM is offered on x86_64 only" }
        require(x86 || spec.disks.none { it.bus == VmBus.SATA }) { "SATA exists on x86_64 only; use virtio or USB" }
        require(hasUsb || spec.disks.none { it.bus == VmBus.USB }) { "This machine has no USB bus" }
        require(x86 || spec.video != VmVideo.QXL) { "QXL exists on x86_64 only" }
        require(x86 || this == PPC64LE || spec.video != VmVideo.VGA) { "VGA exists on x86_64 and ppc64le only" }
        require(spec.provisioning !is VmProvisioning.Ignition || this == X86_64 || this == AARCH64 || this == RISCV64) {
            "Ignition uses fw_cfg, which this machine does not offer"
        }
        if (this == S390X) {
            require(spec.display == VmDisplay.NONE) { "s390x guests have no graphics; use the serial console" }
            require(spec.pipewireRuntimeDir == null) { "s390x guests have no sound device" }
        }
    }
}

@Serializable
enum class VmAcceleration { KVM, TCG }

@Serializable
enum class VmFirmware { BIOS, UEFI, UEFI_SECURE_BOOT }

@Serializable
enum class VmBus { VIRTIO, SATA, USB }

@Serializable
enum class VmDiskFormat { QCOW2, RAW }

/**
 * A disk. When [createSizeGiB] is set the image does not exist yet and the agent creates it; otherwise it must
 * already exist. A [cdrom] is read-only installation or provisioning media.
 */
@Serializable
data class VmDisk(
    val path: String,
    val format: VmDiskFormat = VmDiskFormat.QCOW2,
    val bus: VmBus = VmBus.VIRTIO,
    val cdrom: Boolean = false,
    val readOnly: Boolean = false,
    val createSizeGiB: Int? = null,
    val bootOrder: Int? = null,
) {
    init {
        requireAbsolutePath(path, "Disk path")
        require(createSizeGiB == null || createSizeGiB in 1..65_536) { "Create a disk of 1 to 65536 GiB" }
        require(!cdrom || (createSizeGiB == null && bus != VmBus.VIRTIO)) { "A CD-ROM is existing media on the SATA or USB bus" }
        require(bootOrder == null || bootOrder in 1..16) { "Use a boot order from 1 to 16" }
    }
}

@Serializable
sealed interface VmProvisioning {
    /**
     * A cloud-init NoCloud seed ISO (volume label `cidata`) attached as a read-only CD-ROM. With [mountHome] the agent
     * writes the seed itself (the file must not exist yet) so a guest that runs cloud-init mounts the home share
     * by tag at boot; without it the seed is existing media the caller made.
     */
    @Serializable
    data class CloudInit(
        val seedIsoPath: String,
        val mountHome: Boolean = false,
        val mountFolders: Boolean = false,
        val installGuestAgent: Boolean = false,
    ) : VmProvisioning {
        val generated: Boolean get() = mountHome || mountFolders || installGuestAgent
        init { requireAbsolutePath(seedIsoPath, "Seed ISO path") }
    }

    /** An Ignition config file handed to the guest through QEMU fw_cfg. */
    @Serializable
    data class Ignition(val configPath: String) : VmProvisioning {
        init {
            requireAbsolutePath(configPath, "Ignition config path")
            // QEMU option values split on commas, so a comma would smuggle in another option.
            require(',' !in configPath) { "The Ignition config path cannot contain a comma" }
        }
    }
}

/** A host directory the guest mounts by [tag]. It is residual host-filesystem authority, never mediated files. */
@Serializable
data class VirtiofsShare(val hostDir: String, val tag: String, val readOnly: Boolean = false) {
    init {
        requireAbsolutePath(hostDir, "Share directory")
        require(TAG.matches(tag)) { "Use a share tag of 1 to 36 letters, digits, dashes or underscores" }
    }

    private companion object {
        val TAG = Regex("[A-Za-z0-9_-]{1,36}")
    }
}

/** How much of the desktop user's home folder the guest gets. */
@Serializable
enum class VmHomeAccess { NONE, READ_ONLY, READ_WRITE }

@Serializable
enum class VmNetwork {
    /** QEMU's user-mode network: the guest reaches out through the host, nothing reaches in. Works in a user session. */
    USER,
    /** No network device at all. */
    NONE,
    /**
     * A host bridge through QEMU's setuid bridge helper. The guest is on the same layer 2 network as the host's
     * bridge, so it is reachable and can reach what the bridge reaches. Needs the helper to allow the bridge.
     */
    BRIDGE,
}

@Serializable
enum class VmDisplay { SPICE, VNC, NONE }

@Serializable
enum class VmVideo { VIRTIO, VIRTIO_3D, QXL, VGA }

private fun requireAbsolutePath(path: String, what: String) {
    require(path.length <= 4096 && path.startsWith("/") && path.none(Char::isISOControl) && "/../" !in "$path/") {
        "$what must be an absolute path without control characters or .. segments"
    }
}
