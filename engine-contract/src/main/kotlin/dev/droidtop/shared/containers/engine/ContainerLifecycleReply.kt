package dev.droidtop.shared.containers.engine

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
sealed interface ContainerLifecycleReply {
    @Serializable
    @SerialName("completed")
    data class Completed(val operation: String, val containerId: String, val state: String? = null) : ContainerLifecycleReply

    @Serializable
    @SerialName("unavailable")
    data class Unavailable(val reason: String) : ContainerLifecycleReply

    @Serializable
    @SerialName("invalid")
    data class Invalid(val reason: String) : ContainerLifecycleReply

    @Serializable
    @SerialName("failed")
    data class Failed(val reason: String, val exitCode: Int? = null) : ContainerLifecycleReply
}
