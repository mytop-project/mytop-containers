package dev.droidtop.shared.containers.engine

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The providers this daemon can drive, for the Environment Manager's Providers page and Create's "Run with" list
 * (tracker #1008 sections 5.4, 6.4.2, 6.11 and 9.2; Distrobox provider design on tracker #994).
 *
 * Providers are equal: the list is in alphabetical order of [ProviderRecord.name] and nothing marks one as a default or
 * as recommended. Isolation is a word describing what the provider's environments are, not a rank.
 */
@Serializable
enum class ProviderFamily { CONTAINER, VM }

@Serializable
enum class ProviderStatus {
    /** It can create and run environments here now. */
    AVAILABLE,

    /** Its program is not installed. [ProviderRecord.setup] says what to install. */
    NOT_INSTALLED,

    /** Installed, but it did not answer (a daemon not running, a probe that failed or timed out). */
    UNREACHABLE,

    /** It exists on this host but this daemon cannot manage it, with [ProviderRecord.reason] saying why. */
    UNSUPPORTED_HERE,
}

@Serializable
data class ProviderRecord(
    /** Stable id: `distrobox`, `libvirt-session`, `libvirt-system`, `podman-system`, `podman-user`. */
    val id: String,
    /** Display name, the sort key. */
    val name: String,
    val family: ProviderFamily,
    val status: ProviderStatus,
    /** The provider program's version as it reported it, when it was asked. */
    val version: String? = null,
    /** For a provider built on another engine (Distrobox on Podman), that engine's name. */
    val backing: String? = null,
    /** The isolation class word its environments have: "Integrated", "Contained" or "Separate computer". */
    val isolation: String,
    /** What it can do here, in words, for the checklist. Only things it can do are listed. */
    val capabilities: List<String> = emptyList(),
    /** The probe lines behind [status], verbatim. */
    val evidence: List<String> = emptyList(),
    /** Environments in the list that this provider runs. */
    val environments: Int = 0,
    /** Why it is not available, in plain words. Null when [status] is [ProviderStatus.AVAILABLE]. */
    val reason: String? = null,
    /** For [ProviderStatus.NOT_INSTALLED]: the packages and the command for this system. The daemon never installs. */
    val setup: String? = null,
)

@Serializable
sealed interface ProvidersReply {
    @Serializable
    @SerialName("report")
    data class Report(val providers: List<ProviderRecord>) : ProvidersReply

    @Serializable
    @SerialName("unavailable")
    data class Unavailable(val reason: String) : ProvidersReply
}

/**
 * How to open a shell in an environment. The daemon decides the command; the session (the Environment Manager) chooses
 * the terminal and starts it in its own user scope, so the shell never inherits the manager's cgroup (tracker #994).
 */
@Serializable
sealed interface CompartmentEnterReply {
    /** Run [argv] inside a terminal. [via] names the provider tool: `distrobox` or `podman`. */
    @Serializable
    @SerialName("command")
    data class Command(val argv: List<String>, val via: String) : CompartmentEnterReply

    @Serializable
    @SerialName("unavailable")
    data class Unavailable(val reason: String) : CompartmentEnterReply
}

/**
 * A new Distrobox box. It shares the person's home folder unless [home] names a separate one, and it is always an
 * Integrated environment: never a template, never disposable (tracker #1008 section 5.2).
 */
@Serializable
data class DistroboxSpec(
    val name: String,
    val image: String,
    /** A separate home folder for the box, as an absolute path. Null shares the person's own home folder. */
    val home: String? = null,
    /** Allow fetching an image the user's signature policy does not require a signature for. */
    val acceptUnverifiedImage: Boolean = false,
) {
    init {
        require(NAME.matches(name)) { "Use a box name of 1 to 64 letters, digits, dots, dashes or underscores, starting with a letter or digit" }
        require(IMAGE.matches(image) && image.length <= 255) { "Use a plain image reference" }
        require(home == null || (home.startsWith("/") && home.length <= 4096 && home.none(Char::isISOControl) && "/../" !in "$home/" && !home.endsWith("/.."))) {
            "A separate home folder must be an absolute path without control characters or .. segments"
        }
    }

    companion object {
        private val NAME = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}")
        private val IMAGE = Regex("[a-z0-9][a-zA-Z0-9._/@:-]*")

        /** True for a name Distrobox and this daemon both accept. */
        fun validName(name: String): Boolean = NAME.matches(name)
    }
}

/** Native Distrobox operations. An upgrade command is an interactive handoff, not a completion receipt. */
@Serializable
data class DistroboxExportedApp(val name: String, val desktopId: String)

@Serializable
sealed interface CompartmentDistroboxReply {
    @Serializable
    @SerialName("command")
    data class Command(val argv: List<String>, val via: String = "distrobox") : CompartmentDistroboxReply
    @Serializable
    @SerialName("apps")
    data class Apps(val apps: List<DistroboxExportedApp>) : CompartmentDistroboxReply
    @Serializable
    @SerialName("completed")
    data class Completed(val operation: String) : CompartmentDistroboxReply
    @Serializable
    @SerialName("unavailable")
    data class Unavailable(val reason: String) : CompartmentDistroboxReply
}
