package dev.droidtop.shared.containers.engine

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Replies to the container agent's read-only info command. */
@Serializable
sealed interface EngineInfoReply {
    @Serializable
    @SerialName("info")
    data class Info(
        val observations: EngineFeatures,
        val controllersRead: Boolean,
        /** The compartment kinds this daemon manages. Sent only to clients that declared support; null means not stated. */
        val compartmentKinds: List<CompartmentBackend>? = null,
    ) : EngineInfoReply

    @Serializable
    @SerialName("unavailable")
    data class Unavailable(val reason: String) : EngineInfoReply

    @Serializable
    @SerialName("invalid")
    data class Invalid(val reason: String) : EngineInfoReply
}
