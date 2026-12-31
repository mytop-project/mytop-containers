package dev.droidtop.shared.containers.engine

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Definition only; no live accounting, source paths, MAC addresses or raw provider XML. */
@Serializable
data class VmDiskSummary(
    val target: String?,
    val device: String?,
    val bus: String?,
    val format: String?,
    val readOnly: Boolean,
)

@Serializable
data class VmInterfaceSummary(val type: String?, val model: String?)

@Serializable
sealed interface CompartmentVmConfigurationReply {
    /** Null means unreported; a reported empty device list really contains no devices of that kind. */
    @Serializable
    @SerialName("report")
    data class Report(
        val compartmentId: String,
        val instanceId: String,
        val vcpus: Int?,
        val maxVcpus: Int?,
        val memoryBytes: Long?,
        val maxMemoryBytes: Long?,
        val disks: List<VmDiskSummary>?,
        val interfaces: List<VmInterfaceSummary>?,
    ) : CompartmentVmConfigurationReply

    @Serializable
    @SerialName("unavailable")
    data class Unavailable(val reason: String) : CompartmentVmConfigurationReply
}
