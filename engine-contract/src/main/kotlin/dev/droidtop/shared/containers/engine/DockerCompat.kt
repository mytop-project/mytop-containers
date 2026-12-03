package dev.droidtop.shared.containers.engine

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Who answers on a Docker-compatible socket, which decides how much a client that can reach it can do to the host. */
@Serializable
enum class DockerSocketProvider(val rootEquivalent: Boolean) {
    /** `podman system service` in the desktop user's session: the user's own rootless Podman. */
    ROOTLESS_PODMAN(false),
    /** `podman system service` as root. Reaching its socket is root on the host. */
    ROOTFUL_PODMAN(true),
    /** A real Docker daemon running as root. Reaching its socket is root on the host. */
    ROOTFUL_DOCKER(true),
    /** Docker in rootless mode: the user's own daemon, a different engine from Podman. */
    ROOTLESS_DOCKER(false),
}

/** One Docker-compatible socket found on the host, with the provider that really serves it. */
@Serializable
data class DockerSocketEvidence(
    val path: String,
    val provider: DockerSocketProvider,
    val present: Boolean,
    val detail: String,
)

/** What the host offers for running Docker tooling, and what the daemon would have to set up. */
@Serializable
data class DockerCompatReport(
    val sockets: List<DockerSocketEvidence>,
    val dockerCliPresent: Boolean,
    val composePresent: Boolean,
    /** The socket the daemon would point a Docker context at: only ever a rootless one. */
    val preferredSocket: String?,
    val steps: List<String>,
)

@Serializable
sealed interface DockerCompatReply {
    @Serializable
    @SerialName("report")
    data class Report(val report: DockerCompatReport) : DockerCompatReply

    @Serializable
    @SerialName("unavailable")
    data class Unavailable(val reason: String) : DockerCompatReply
}

/** One service of a Compose project, with the containers that belong to it. */
@Serializable
data class ComposeService(
    val service: String,
    val containerIds: List<String>,
    val dependsOn: List<String>,
)

/**
 * A Compose project seen through its container labels. The project is a group of compartments: each container
 * is enrolled on its own, and the group only orders them and names them together.
 */
@Serializable
data class ComposeProject(
    val name: String,
    val services: List<ComposeService>,
    /** Services in an order that starts each after those it depends on. Empty when the dependencies loop. */
    val startOrder: List<String>,
    val problems: List<String>,
)

@Serializable
sealed interface ComposeProjectsReply {
    @Serializable
    @SerialName("projects")
    data class Projects(val projects: List<ComposeProject>) : ComposeProjectsReply

    @Serializable
    @SerialName("unavailable")
    data class Unavailable(val reason: String) : ComposeProjectsReply
}
