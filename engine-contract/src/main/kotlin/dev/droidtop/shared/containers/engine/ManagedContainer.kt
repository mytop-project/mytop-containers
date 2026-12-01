package dev.droidtop.shared.containers.engine

import kotlinx.serialization.Required
import kotlinx.serialization.Serializable

/** The container configured for lifecycle management, if enabled by the service owner. */
@Serializable
data class ManagedContainer(@Required val id: String? = null) {
    companion object {
        private val fullId = Regex("[a-f0-9]{64}")

        /** The managed-container protocol accepts complete lowercase hex IDs. */
        fun isContainerId(id: String): Boolean = fullId.matches(id)
    }
}
