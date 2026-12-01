package dev.droidtop.shared.containers.engine

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Replies to the container agent's read-only info command. */
@Serializable
sealed interface EngineInfoReply {
    @Serializable
    @SerialName("info")
    data class Info(val observations: EngineFeatures, val controllersRead: Boolean) : EngineInfoReply

    @Serializable
    @SerialName("unavailable")
    data class Unavailable(val reason: String) : EngineInfoReply

    @Serializable
    @SerialName("invalid")
    data class Invalid(val reason: String) : EngineInfoReply
}
