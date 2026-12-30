package dev.droidtop.shared.containers.engine

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

private val PROVIDER_ID = Regex("[a-z][a-z0-9-]{0,63}")
private val COMPARTMENT_ID = Regex("[a-z][a-z0-9-]{0,63}")
private fun opaque(value: String): Boolean = value.length in 1..256 && value.isNotBlank() && value.none(Char::isISOControl)

/** An exact execution binding, issued and validated by the environment authority. */
@Serializable
sealed interface PackageEnvironment {
    @Serializable
    @SerialName("compartment")
    data class Compartment(
        val id: String,
        val runtime: CompartmentRuntime,
        val activation: String,
    ) : PackageEnvironment {
        init { require(COMPARTMENT_ID.matches(id) && opaque(activation)) }
    }

    /** A verified local execution binding, never inferred from a launcher or display name. */
    @Serializable
    @SerialName("local")
    data class Local(val environmentId: String, val executionBinding: String) : PackageEnvironment {
        init { require(opaque(environmentId) && opaque(executionBinding)) }
    }
}

/** Scope is not authority on its own. The provider registry must resolve every field. */
@Serializable
data class PackageScope(
    val environment: PackageEnvironment,
    val providerId: String,
    val providerInstanceId: String,
    val installationId: String,
) {
    init { require(PROVIDER_ID.matches(providerId) && opaque(providerInstanceId) && opaque(installationId)) }
}

/** Provider-issued package or offer ID. It is never a command, URL, filesystem path or display label. */
@Serializable
data class PackageTarget(val scope: PackageScope, val packageId: String) {
    init { require(opaque(packageId)) }
}

@Serializable
enum class PackageAction { INSTALL, UPDATE, REMOVE }

@Serializable
data class PackageRequest(
    val target: PackageTarget,
    val action: PackageAction,
    val reviewedRevision: String,
) {
    init { require(opaque(reviewedRevision)) }
}

@Serializable
enum class PackageDataEffect { PRESERVED, MAY_CHANGE, REMOVED, UNKNOWN }

/** Each affected package, including dependencies, is named in the actual provider plan. */
@Serializable
data class PackageChange(
    val target: PackageTarget,
    val action: PackageAction,
    val dataEffect: PackageDataEffect,
    val downloadBytes: Long? = null,
) {
    init { require(downloadBytes == null || downloadBytes >= 0) }
}

@Serializable
data class PackagePlan(
    val id: String,
    val request: PackageRequest,
    val changes: List<PackageChange>,
    val expiresInMillis: Long,
    val requiresConfirmation: Boolean,
) {
    init {
        require(opaque(id) && expiresInMillis in 1..300_000 && requiresConfirmation)
        require(changes.size in 1..32 && changes.all { it.target.scope == request.target.scope })
    }
}

@Serializable
enum class PackageRefusal {
    NOT_AUTHORIZED, SCOPE_UNAVAILABLE, STALE_SELECTION, PROVIDER_REFUSED,
    INVALID_PLAN, LIMIT_REACHED, CONFIRMATION_REQUIRED, EXPIRED_OR_UNKNOWN,
    BUSY, CLOSED, TIMEOUT, SCOPE_NEEDS_RECONCILIATION,
}

@Serializable
sealed interface PackagePlanReply {
    @Serializable @SerialName("ready")
    data class Ready(val plan: PackagePlan) : PackagePlanReply
    @Serializable @SerialName("refused")
    data class Refused(val reason: PackageRefusal) : PackagePlanReply
}

@Serializable
enum class PackageOperationState {
    QUEUED, RUNNING, CANCEL_REQUESTED, SUCCEEDED, REFUSED, FAILED, CANCELED, OUTCOME_UNKNOWN,
}

/** Report only confirmed terminal outcomes; an interrupted provider may have changed packages. */
@Serializable
data class PackageOperationStatus(
    val id: String,
    val request: PackageRequest,
    val state: PackageOperationState,
    val progressPercent: Int? = null,
) {
    init { require(opaque(id) && (progressPercent == null || progressPercent in 0..100)) }
}

@Serializable
sealed interface PackageOperationReply {
    @Serializable @SerialName("status")
    data class Status(val operation: PackageOperationStatus) : PackageOperationReply
    @Serializable @SerialName("refused")
    data class Refused(val reason: PackageRefusal) : PackageOperationReply
}
