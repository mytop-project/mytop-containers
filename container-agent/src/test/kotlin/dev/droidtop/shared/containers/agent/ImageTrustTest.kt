package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.CapabilityEvidence
import dev.droidtop.shared.containers.engine.CapabilityStatus
import dev.droidtop.shared.containers.engine.EvidenceBasis
import dev.droidtop.shared.containers.engine.HostCapability
import dev.droidtop.shared.containers.engine.HostCapabilityReport
import dev.droidtop.shared.containers.engine.ImagePull
import dev.droidtop.shared.containers.engine.IntegratedSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class PolicyHost(val files: Map<String, String>, val environment: Map<String, String> = emptyMap()) : HostView {
    override fun exists(path: String) = path in files
    override fun readText(path: String) = files[path]
    override fun accessible(path: String, write: Boolean) = path in files
    override fun list(dir: String) = emptyList<String>()
    override fun env(name: String) = environment[name]
}

class ImageTrustTest {
    private val fedoraLike = """
        {
          "default": [{"type": "insecureAcceptAnything"}],
          "transports": {
            "docker": {
              "registry.fedoraproject.org": [{"type": "sigstoreSigned", "keyPath": "/etc/pki/sigstore.pub"}],
              "registry.fedoraproject.org/fedora-toolbox": [{"type": "sigstoreSigned", "keyPath": "/k"}, {"type": "signedBy", "keyType": "GPGKeys", "keyPath": "/g"}],
              "quay.io/evil": [{"type": "reject"}],
              "registry.example/mixed": [{"type": "signedBy"}, {"type": "insecureAcceptAnything"}],
              "registry.example/odd": [{"type": "somethingNew"}],
              "registry.example/empty": []
            },
            "docker-daemon": {"": [{"type": "insecureAcceptAnything"}]}
          }
        }
    """.trimIndent()

    @Test
    fun theMostSpecificScopeWins() {
        val t = imageTrust("registry.fedoraproject.org/fedora-toolbox:45", fedoraLike)
        assertEquals(ImageVerdict.SIGNATURE_REQUIRED, t.verdict)
        assertEquals("registry.fedoraproject.org/fedora-toolbox", t.matchedScope)
        val other = imageTrust("registry.fedoraproject.org/other:1", fedoraLike)
        assertEquals("registry.fedoraproject.org", other.matchedScope)
        assertEquals(ImageVerdict.SIGNATURE_REQUIRED, other.verdict)
    }

    @Test
    fun anUnnamedRegistryFallsToTheDefault() {
        val t = imageTrust("docker.io/library/alpine:3", fedoraLike)
        assertEquals(ImageVerdict.ACCEPT_ANYTHING, t.verdict)
        assertNull(t.matchedScope)
        assertTrue(t.detail.contains("without a check"))
    }

    @Test
    fun aRejectRuleRefusesAndMixedOrUnknownRulesAreNotTrusted() {
        assertEquals(ImageVerdict.REJECTED, imageTrust("quay.io/evil/img:1", fedoraLike).verdict)
        assertEquals(ImageVerdict.UNKNOWN, imageTrust("registry.example/mixed/x:1", fedoraLike).verdict)
        assertEquals(ImageVerdict.UNKNOWN, imageTrust("registry.example/odd/x:1", fedoraLike).verdict)
        assertEquals(ImageVerdict.UNKNOWN, imageTrust("registry.example/empty/x:1", fedoraLike).verdict)
    }

    @Test
    fun aDigestPinnedReferenceMatchesItsRepositoryScope() {
        val t = imageTrust("registry.fedoraproject.org/fedora-toolbox@sha256:" + "a".repeat(64), fedoraLike)
        assertEquals("registry.fedoraproject.org/fedora-toolbox", t.matchedScope)
    }

    @Test
    fun portsInTheHostAreNotMistakenForTags() {
        assertEquals(listOf("localhost:5000/img", "localhost:5000"), policyScopes("localhost:5000/img"))
        assertEquals(listOf("host:5000/img:tag", "host:5000/img", "host:5000"), policyScopes("host:5000/img:tag"))
        assertEquals(listOf("r/x@sha256:abc", "r/x", "r"), policyScopes("r/x@sha256:abc"))
    }

    @Test
    fun anUnreadableOrBrokenPolicyIsUnknownNeverTrusted() {
        assertEquals(ImageVerdict.UNKNOWN, imageTrust("r/x:1", null).verdict)
        assertEquals(ImageVerdict.UNKNOWN, imageTrust("r/x:1", "not json").verdict)
        assertEquals(ImageVerdict.UNKNOWN, imageTrust("r/x:1", "[]").verdict)
        assertEquals(ImageVerdict.UNKNOWN, imageTrust("r/x:1", "{}").verdict)
    }

    @Test
    fun fetchingNeedsASignatureRuleOrAnExplicitAcceptance() {
        val signed = imageTrust("registry.fedoraproject.org/fedora-toolbox:45", fedoraLike)
        val open = imageTrust("docker.io/library/alpine:3", fedoraLike)
        val rejected = imageTrust("quay.io/evil/img:1", fedoraLike)
        assertTrue(mayFetch(signed, false))
        assertFalse(mayFetch(open, false))
        assertTrue(mayFetch(open, true))
        assertFalse(mayFetch(rejected, true))
        assertFalse(mayFetch(imageTrust("r/x:1", null), false))
    }

    @Test
    fun theUsersPolicyBeatsTheSystemOne() {
        val host = PolicyHost(
            mapOf("/home/u/.config/containers/policy.json" to "USER", "/etc/containers/policy.json" to "SYSTEM"),
            mapOf("HOME" to "/home/u"),
        )
        assertEquals("USER", readContainersPolicy(host))
        assertEquals("SYSTEM", readContainersPolicy(PolicyHost(mapOf("/etc/containers/policy.json" to "SYSTEM"))))
        assertNull(readContainersPolicy(PolicyHost(emptyMap())))
        val xdg = PolicyHost(mapOf("/x/containers/policy.json" to "XDG", "/home/u/.config/containers/policy.json" to "USER"), mapOf("XDG_CONFIG_HOME" to "/x", "HOME" to "/home/u"))
        assertEquals("XDG", readContainersPolicy(xdg))
    }

    private val ready = HostCapabilityReport(
        HostCapability.entries.map { CapabilityEvidence(it, CapabilityStatus.AVAILABLE, EvidenceBasis.OBSERVED, "ok") },
    )

    private fun spec(pull: ImagePull, image: String, accept: Boolean = false) =
        IntegratedSpec("dev-box", image, pull = pull, acceptUnverifiedImage = accept)

    @Test
    fun creationRefusesAnUncheckedFetchButNotAnExistingLocalImage() {
        val gate = integratedHostRequirements(ready, fedoraLike)
        assertTrue(gate(spec(ImagePull.NEVER, "docker.io/library/alpine:3")).isEmpty())
        val refused = gate(spec(ImagePull.MISSING, "docker.io/library/alpine:3"))
        assertEquals(1, refused.size)
        assertTrue(refused.single().contains("acceptUnverifiedImage"))
        assertTrue(gate(spec(ImagePull.MISSING, "docker.io/library/alpine:3", accept = true)).isEmpty())
        assertTrue(gate(spec(ImagePull.MISSING, "registry.fedoraproject.org/fedora-toolbox:45")).isEmpty())
        assertEquals(1, gate(spec(ImagePull.MISSING, "quay.io/evil/img:1", accept = true)).size)
        // With no policy at all, a fetch needs the explicit acceptance.
        assertEquals(1, integratedHostRequirements(ready, null)(spec(ImagePull.MISSING, "registry.fedoraproject.org/fedora-toolbox:45")).size)
    }
}
