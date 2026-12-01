package dev.droidtop.shared.containers.engine

import kotlinx.serialization.Serializable

/** The container configured for lifecycle management, if enabled by the service owner. */
@Serializable
data class ManagedContainer(val id: String? = null)
