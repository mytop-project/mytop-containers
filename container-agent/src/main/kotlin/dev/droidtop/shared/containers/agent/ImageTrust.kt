package dev.droidtop.shared.containers.agent

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** What the user's container signature policy says about fetching an image. */
@Serializable
internal enum class ImageVerdict {
    /** Every matching requirement checks a signature (GPG key, sigstore or a signed-by rule). */
    SIGNATURE_REQUIRED,
    /** The policy accepts the image without any check. */
    ACCEPT_ANYTHING,
    /** The policy refuses the image. */
    REJECTED,
    /** The policy could not be read or uses a requirement this code does not understand. */
    UNKNOWN,
}

@Serializable
internal data class ImageTrust(val reference: String, val verdict: ImageVerdict, val matchedScope: String?, val detail: String)

private val signatureTypes = setOf("signedBy", "sigstoreSigned")

/** `registry.example/ns/repo:tag@sha256:...` becomes the transport scopes the policy may name, most specific first. */
internal fun policyScopes(reference: String): List<String> {
    val noDigest = reference.substringBefore('@')
    val slash = noDigest.lastIndexOf('/')
    val colon = noDigest.lastIndexOf(':')
    val withoutTag = if (colon > slash) noDigest.substring(0, colon) else noDigest
    val scopes = mutableListOf<String>()
    if (reference != withoutTag) scopes += reference
    if (noDigest != withoutTag && noDigest != reference) scopes += noDigest
    var current = withoutTag
    while (true) {
        scopes += current
        val cut = current.lastIndexOf('/')
        if (cut < 0) break
        current = current.substring(0, cut)
    }
    return scopes.distinct()
}

/**
 * Evaluates containers-policy.json for a docker-transport [reference]: the most specific scope that names it wins,
 * otherwise the policy's default. Pure; the caller supplies the policy text.
 */
internal fun imageTrust(reference: String, policyJson: String?): ImageTrust {
    if (policyJson == null) return ImageTrust(reference, ImageVerdict.UNKNOWN, null, "No containers policy.json could be read")
    val root = try {
        Json.parseToJsonElement(policyJson) as? JsonObject
    } catch (_: RuntimeException) {
        null
    } ?: return ImageTrust(reference, ImageVerdict.UNKNOWN, null, "The containers policy.json is not valid")
    val docker = (root["transports"] as? JsonObject)?.get("docker") as? JsonObject
    val scope = policyScopes(reference).firstOrNull { docker?.containsKey(it) == true }
    val requirements = (if (scope != null) docker?.get(scope) else root["default"]) as? JsonArray
        ?: return ImageTrust(reference, ImageVerdict.UNKNOWN, scope, "The policy has no usable rule for this image")
    val types = requirements.map { ((it as? JsonObject)?.get("type") as? JsonPrimitive)?.content }
    val where = scope ?: "default"
    return when {
        types.isEmpty() -> ImageTrust(reference, ImageVerdict.UNKNOWN, scope, "The rule for $where lists no requirements")
        "reject" in types -> ImageTrust(reference, ImageVerdict.REJECTED, scope, "The policy rejects $where")
        types.all { it == "insecureAcceptAnything" } -> ImageTrust(reference, ImageVerdict.ACCEPT_ANYTHING, scope, "The policy for $where accepts any image without a check")
        types.all { it in signatureTypes } -> ImageTrust(reference, ImageVerdict.SIGNATURE_REQUIRED, scope, "The policy for $where requires a signature: ${types.distinct().joinToString()}")
        else -> ImageTrust(reference, ImageVerdict.UNKNOWN, scope, "The policy for $where mixes requirements this check does not evaluate")
    }
}

/** The policy file Podman would read for the user: their own first, then the system's. */
internal fun readContainersPolicy(host: HostView): String? {
    val home = host.env("HOME")?.takeIf { it.startsWith("/") }
    val candidates = listOfNotNull(
        host.env("XDG_CONFIG_HOME")?.takeIf { it.startsWith("/") }?.let { "$it/containers/policy.json" },
        home?.let { "$it/.config/containers/policy.json" },
        "/etc/containers/policy.json",
    )
    return candidates.firstNotNullOfOrNull { host.readText(it) }
}

/** The verdict that lets an image be fetched without the caller accepting an unchecked one. */
internal fun mayFetch(trust: ImageTrust, acceptUnverified: Boolean): Boolean =
    trust.verdict == ImageVerdict.SIGNATURE_REQUIRED || (acceptUnverified && trust.verdict != ImageVerdict.REJECTED)
