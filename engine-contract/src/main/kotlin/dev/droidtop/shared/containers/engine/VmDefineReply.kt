package dev.droidtop.shared.containers.engine

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** The result of creating a VM from a [VmSpec]. Creation defines the domain but never starts or enrolls it. */
@Serializable
sealed interface VmDefineReply {
    /** The domain exists in the user's libvirt session under [uuid]; enroll it to manage it as a compartment. */
    @Serializable
    @SerialName("defined")
    data class Defined(val uuid: String, val createdDisks: List<String>, val notes: List<String> = emptyList()) : VmDefineReply

    /** Nothing was created. Each reason names a missing facility or an unsafe disk path. */
    @Serializable
    @SerialName("refused")
    data class Refused(val reasons: List<String>) : VmDefineReply

    /** Something was attempted and failed; images this attempt created were removed again. */
    @Serializable
    @SerialName("failed")
    data class Failed(val reason: String) : VmDefineReply
}
