package dev.droidtop.shared.containers.engine

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** A durable desktop identity whose runtime binding can change independently. */
@Serializable
data class Compartment(
    val id: String,
    val name: String,
    val runtime: CompartmentRuntime,
    val requiredGuarantees: Set<CompartmentGuarantee> = emptySet(),
) {
    init {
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
            CompartmentBackend.ROOTLESS_PODMAN ->
                require(ManagedContainer.isContainerId(instanceId)) { "Use a full Podman container ID" }
            CompartmentBackend.LIBVIRT_QEMU_SESSION ->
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
