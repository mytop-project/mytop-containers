package dev.droidtop.shared.containers.engine

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Host facilities a VM or integrated-container workload may depend on. */
@Serializable
enum class HostCapability {
    /** `/dev/kvm` opens read-write for the service user. */
    KVM_DEVICE,
    /** The KVM module accepts nested guests. */
    NESTED_VIRTUALIZATION,
    /** A QEMU system emulator is installed. */
    QEMU_SYSTEM,
    /** A libvirt daemon socket for `qemu:///session` exists. */
    LIBVIRT_SESSION,
    /** A libvirt daemon socket for `qemu:///system` exists and the user can reach it. */
    LIBVIRT_SYSTEM,
    /** `swtpm` and `swtpm_setup` are installed, as a Windows 11 guest's TPM 2.0 needs. */
    SWTPM,
    /** A UEFI firmware descriptor for x86_64 exists. */
    OVMF_UEFI,
    /** A UEFI firmware descriptor offers secure boot with enrolled keys. */
    OVMF_SECURE_BOOT,
    /** `virtiofsd` is installed for shared folders. */
    VIRTIOFS,
    /** The exact trusted `virtiofsd` accepts `--translate-uid` and `--translate-gid`, which a root-run daemon needs to map guest IDs. */
    VIRTIOFS_TRANSLATE_IDS,
    /** The exact trusted `virtiofsd` accepts `--readonly`. A read-only share on `qemu:///system` also needs libvirt 11. */
    VIRTIOFS_READONLY,
    /** QEMU's SPICE display module is installed. */
    SPICE,
    /** QEMU's VNC display server, built into the emulator. */
    VNC,
    /** QEMU's USB redirection device module is installed. */
    USB_REDIRECT,
    /** A CDI spec for NVIDIA GPUs exists, so `--device nvidia.com/gpu=all` can name them. */
    NVIDIA_CDI,
    /** The NVIDIA control and device nodes open for the service user. */
    NVIDIA_DEVICE_NODES,
    /** QEMU's bridge helper exists and its policy file allows at least one bridge. */
    QEMU_BRIDGE_HELPER,
    /** A DRM render node opens for the service user, for GL and Vulkan without a display server. */
    DRI_RENDER_NODE,
    /** A local executable can build NoCloud cidata media. */
    SEED_ISO,
    VIDEO_DEVICE,
    USB_DEVICE,
    PIPEWIRE_SOCKET,
    VIRTIO_GL,
}

@Serializable
enum class CapabilityStatus { AVAILABLE, UNAVAILABLE, UNKNOWN }

/** How a status was reached: seen directly on the host, or inferred from something else that was seen. */
@Serializable
enum class EvidenceBasis { OBSERVED, INFERRED }

@Serializable
data class CapabilityEvidence(
    val capability: HostCapability,
    val status: CapabilityStatus,
    val basis: EvidenceBasis,
    /** What was checked and what was found, for the person reading the report. */
    val detail: String,
)

/**
 * One `virtiofsd` executable that was found at an exact path, checked as a plain root-owned file only root can write, and
 * asked for its own `--help`. A VM on `qemu:///system` is bound to exactly this [path].
 */
@Serializable
data class VirtiofsdFacts(val path: String, val translateIds: Boolean, val readOnly: Boolean)

/**
 * What the probe observed about one `/dev/videoN` node and whether a VM could be given it. A VM has no libvirt route for a
 * video node, only for a USB device, so a camera is offered to a VM when its node is read from sysfs as belonging to one USB
 * device the service can open. [usbNode] is that device, or null when the camera is not USB (built-in MIPI, PCI, virtual) or the
 * USB device is not one the service may open; [reason] then says which. [alsoCarries] names the other functions of the same
 * USB device (such as audio or a button), because the guest receives the whole device, not only its video.
 */
@Serializable
data class CameraRoute(
    val videoNode: String,
    val usbNode: String? = null,
    val product: String? = null,
    val alsoCarries: List<String> = emptyList(),
    val reason: String? = null,
)

/** A separately probed host tool. Presence is not proof that a guest can use it. */
@Serializable
data class HostToolEvidence(val id: String, val status: CapabilityStatus, val detail: String)

/** The host distribution, when its os-release identifies it. */
@Serializable
data class HostDistribution(val id: String, val imageBased: Boolean)

/** A point-in-time probe. It reports facilities only; it does not grant a workload any guarantee. */
@Serializable
data class HostCapabilityReport(
    val evidence: List<CapabilityEvidence>,
    /** Additional tooling checked by newer services; absent on older services. */
    val tools: List<HostToolEvidence> = emptyList(),
    val distribution: HostDistribution? = null,
    /** Bridges QEMU's bridge helper will attach a guest to, from its policy file. */
    val bridges: List<String> = emptyList(),
    /** The trusted `virtiofsd` the probe verified, or null when none was. Never filled from a spec. */
    val virtiofsd: VirtiofsdFacts? = null,
    val videoNodes: List<String> = emptyList(),
    val usbNodes: List<String> = emptyList(),
    /** One entry per node in [videoNodes], saying which USB device (if any) it belongs to. */
    val cameras: List<CameraRoute> = emptyList(),
) {
    fun status(capability: HostCapability): CapabilityStatus =
        evidence.firstOrNull { it.capability == capability }?.status ?: CapabilityStatus.UNKNOWN

    /** Only a directly observed positive counts as usable. */
    fun usable(capability: HostCapability): Boolean =
        evidence.any { it.capability == capability && it.status == CapabilityStatus.AVAILABLE }
}

@Serializable
sealed interface HostCapabilityReply {
    @Serializable
    @SerialName("report")
    data class Report(val report: HostCapabilityReport) : HostCapabilityReply

    @Serializable
    @SerialName("unavailable")
    data class Unavailable(val reason: String) : HostCapabilityReply
}
