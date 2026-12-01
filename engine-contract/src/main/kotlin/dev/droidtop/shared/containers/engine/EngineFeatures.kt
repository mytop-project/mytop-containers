package dev.droidtop.shared.containers.engine

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
enum class EngineFeature(val title: String) {
    USER_NAMESPACES("user namespaces"),
    MOUNT_NAMESPACES("mount namespaces"),
    PID_NAMESPACES("PID namespaces"),
    NETWORK_NAMESPACES("network namespaces"),
    HOSTNAME_NAMESPACES("hostname namespaces"),
    CGROUPS("cgroups"),
    OVERLAYFS("overlayfs"),
}

/** Observed support. A null [app] or [root] means that execution identity was not probed. */
@Serializable
data class FeatureState(val kernel: Boolean, val app: Boolean? = null, val root: Boolean? = null) {
    /** At least one probe reported support. The host must check the selected workload and backend separately. */
    val usable: Boolean get() = kernel && (app == true || root == true)
}

/** A host probe snapshot for a particular boot. */
@Serializable
data class EngineFeatures(
    val bootId: String,
    val states: Map<EngineFeature, FeatureState>,
    /** The cgroup v2 controllers the root of the hierarchy offers, when it could be read. */
    val cgroupControllers: List<String> = emptyList(),
) {
    fun state(feature: EngineFeature): FeatureState = states[feature] ?: FeatureState(kernel = false)

    fun usable(feature: EngineFeature): Boolean = state(feature).usable

    fun encode(): String = json.encodeToString(EngineFeatures.serializer(), this)

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun decode(text: String): EngineFeatures? = runCatching {
            json.decodeFromString(EngineFeatures.serializer(), text)
        }.getOrNull()
    }
}
