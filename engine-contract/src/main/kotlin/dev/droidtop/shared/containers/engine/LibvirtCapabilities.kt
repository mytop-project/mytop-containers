package dev.droidtop.shared.containers.engine

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Which libvirt connection the evidence came from. They differ in who runs QEMU and which devices a guest can reach. */
@Serializable
enum class LibvirtConnection(val uri: String) {
    /** The desktop user's own QEMU. No privileged devices, no host bridges without a helper. */
    SESSION("qemu:///session"),
    /** The root `libvirtd`. Reaching it is root-equivalent over the host's VM devices. */
    SYSTEM("qemu:///system"),
}

/** How a guest architecture runs on this host. A foreign architecture is emulated and slower; it is never native. */
@Serializable
enum class GuestExecution { NATIVE_KVM, EMULATED_TCG, UNAVAILABLE }

/**
 * What libvirt reports for one guest architecture, with the devices of its default machine.
 * [kvm] and [tcg] are the accelerators libvirt itself lists for the architecture on this host.
 */
@Serializable
data class GuestArchCapability(
    val arch: String,
    val emulator: String,
    val machines: List<String>,
    val defaultMachine: String?,
    val kvm: Boolean,
    val tcg: Boolean,
    /** Firmware loader files libvirt can use, such as OVMF or AAVMF code images. */
    val firmwareLoaders: List<String> = emptyList(),
    /** Whether libvirt can pick firmware itself (`firmware='efi'`). */
    val firmwareAutoselect: Boolean = false,
    val graphics: List<String> = emptyList(),
    val video: List<String> = emptyList(),
    val diskBuses: List<String> = emptyList(),
    val hostdevSubsystems: List<String> = emptyList(),
    val tpmModels: List<String> = emptyList(),
    val filesystemDrivers: List<String> = emptyList(),
) {
    val execution: GuestExecution
        get() = when {
            kvm -> GuestExecution.NATIVE_KVM
            tcg -> GuestExecution.EMULATED_TCG
            else -> GuestExecution.UNAVAILABLE
        }
}

@Serializable
data class LibvirtCapabilityReport(
    val connection: LibvirtConnection,
    val hostArch: String,
    val libvirtVersion: Long?,
    val guests: List<GuestArchCapability>,
) {
    fun guest(arch: String): GuestArchCapability? = guests.firstOrNull { it.arch == arch }

    /** Architectures that run under KVM, then those that only run emulated, each sorted. */
    val nativeArches: List<String> get() = guests.filter { it.kvm }.map { it.arch }.sorted()
    val emulatedArches: List<String> get() = guests.filter { !it.kvm && it.tcg }.map { it.arch }.sorted()
}

@Serializable
sealed interface LibvirtCapabilityReply {
    @Serializable
    @SerialName("report")
    data class Report(val report: LibvirtCapabilityReport) : LibvirtCapabilityReply

    @Serializable
    @SerialName("unavailable")
    data class Unavailable(val reason: String) : LibvirtCapabilityReply
}
