package dev.droidtop.shared.containers.engine

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** A durable desktop identity whose runtime binding can change independently. */
@Serializable
data class Compartment(
    val id: String,
    val name: String,
    val runtime: CompartmentRuntime,
    val requiredGuarantees: Set<CompartmentGuarantee> = emptySet(),
    /** A named set this compartment belongs to, such as a Compose project. It orders and names; it grants nothing. */
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val group: String? = null,
) {
    init {
        require(group == null || ID.matches(group)) { "Use a lowercase group name of up to 64 characters" }
        require(ID.matches(id)) { "Use a lowercase compartment ID of up to 64 characters" }
        require(name.isNotBlank() && name.length <= 128 && name.none(Char::isISOControl)) {
            "Provide a compartment name of up to 128 printable characters"
        }
    }

    /** Missing evidence is treated as an unmet requirement. */
    fun unmetRequirements(report: CompartmentCapabilities): Set<CompartmentGuarantee> =
        if (report.runtime == runtime) requiredGuarantees - report.effectiveGuarantees else requiredGuarantees

    private companion object {
        val ID = Regex("[a-z][a-z0-9-]{0,63}")
    }
}

@Serializable
data class CompartmentRuntime(val backend: CompartmentBackend, val instanceId: String) {
    init {
        when (backend) {
            CompartmentBackend.ROOTLESS_PODMAN, CompartmentBackend.INTEGRATED_CONTAINER ->
                require(ManagedContainer.isContainerId(instanceId)) { "Use a full Podman container ID" }
            CompartmentBackend.LIBVIRT_QEMU_SESSION, CompartmentBackend.LIBVIRT_QEMU_SYSTEM ->
                require(UUID.matches(instanceId)) { "Use a canonical lowercase libvirt domain UUID" }
        }
    }

    private companion object {
        val UUID = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
    }
}

@Serializable
enum class CompartmentBackend {
    ROOTLESS_PODMAN,
    LIBVIRT_QEMU_SESSION,

    /**
     * A domain of the root `libvirtd` (`qemu:///system`), reached only through the connection libvirt's own authorization
     * (polkit or the socket's group) lets the desktop user open: no sudo, no helper. A different trust level from the
     * user session, so a different kind: a domain here is never enrolled as, or confused with, a session domain.
     */
    LIBVIRT_QEMU_SYSTEM,

    /**
     * A distrobox-style container: a rootless Podman container made to share the host's home, display, audio, GPU
     * and devices. It is the same engine as [ROOTLESS_PODMAN] but a different trust level, so it is a different kind.
     * Clients that did not declare support for it never see it (see `ClientNegotiation.kt`).
     */
    INTEGRATED_CONTAINER;

    /** Kinds that run in rootless Podman. One Podman container can be enrolled as only one of them. */
    val isPodmanFamily: Boolean get() = this == ROOTLESS_PODMAN || this == INTEGRATED_CONTAINER

    /** The libvirt connection a VM kind lives on; null for the container kinds. */
    val libvirtConnection: LibvirtConnection?
        get() = when (this) {
            LIBVIRT_QEMU_SESSION -> LibvirtConnection.SESSION
            LIBVIRT_QEMU_SYSTEM -> LibvirtConnection.SYSTEM
            else -> null
        }

    val isLibvirt: Boolean get() = libvirtConnection != null
}

@Serializable
enum class CompartmentGuarantee {
    SEPARATE_KERNEL,
    MEDIATED_CLIPBOARD,
    MEDIATED_FILES,
    MEDIATED_SERVICES,
    TRUSTED_WINDOW_ORIGIN,
}

@Serializable
enum class CompartmentResidualAuthority {
    SHARED_HOST_KERNEL,
    HOST_FILESYSTEM_PASSTHROUGH,
    EXTERNAL_FILESYSTEM_SERVICE,

    // What an integrated container can reach, each read from the container's own configuration.
    SHARED_HOME_DIRECTORY,
    SHARED_USER_RUNTIME_DIR,
    SHARED_DISPLAY_SOCKET,
    SHARED_AUDIO_SOCKET,
    HOST_DEVICE_NODES,
    HOST_GPU_DRI,
    HOST_GPU_NVIDIA,
    /** A container engine socket: whoever holds it can start containers with any access the engine has. */
    CONTAINER_ENGINE_SOCKET,
    HOST_NAMESPACES,
    PRIVILEGED_CONTAINER,
    RELAXED_CONFINEMENT,
    /** The container's configuration could not be read, so none of the above can be ruled out. */
    HOST_INTEGRATION_UNVERIFIED,
}

/** Evidence for one runtime instance. The backend reports effective guarantees after checking them. */
@Serializable
data class CompartmentCapabilities(
    val runtime: CompartmentRuntime,
    val effectiveGuarantees: Set<CompartmentGuarantee>,
    val residualAuthority: Set<CompartmentResidualAuthority>,
)

/** Isolation evidence and a separate point-in-time runtime observation. */
@Serializable
sealed interface CompartmentCapabilitiesReply {
    @Serializable
    @SerialName("report")
    data class Report(
        val compartmentId: String,
        val capabilities: CompartmentCapabilities,
        val requiredGuarantees: Set<CompartmentGuarantee>,
        val unmetGuarantees: Set<CompartmentGuarantee>,
        val runtimeState: String?,
        val runtimeUnavailableReason: String?,
        val plannedGuarantees: Set<CompartmentGuarantee> = emptySet(),
        val plannedResidualAuthority: Set<CompartmentResidualAuthority> = emptySet(),
        val executionId: String? = null,
    ) : CompartmentCapabilitiesReply

    @Serializable
    @SerialName("unavailable")
    data class Unavailable(val reason: String) : CompartmentCapabilitiesReply
}
