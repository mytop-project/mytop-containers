package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.VirtiofsdFacts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemVirtiofsTest {
    @Test
    fun onlyOneNonRootProcessIdentityCanBeMapped() {
        val status = "Name:\trainbow-virtd\nUid:\t1000 1000 1000 1000\nGid:\t1001 1001 1001 1001\n"
        assertEquals(ServiceIdentity(1000, 1001), parseServiceIdentity(status))
        assertNull(parseServiceIdentity(status.replace("1000 1000 1000 1000", "1000 0 1000 1000")))
        assertNull(parseServiceIdentity(status.replace("1001 1001 1001 1001", "0 0 0 0")))
        assertNull(parseServiceIdentity(status.replace("1000 1000 1000 1000", "4294967295 4294967295 4294967295 4294967295")))
        assertNull(parseServiceIdentity(status + "Uid: 1000 1000 1000 1000\n"))
        assertNull(readServiceIdentity { null })
        assertThrows(IllegalArgumentException::class.java) { ServiceIdentity(0, 1000) }
        assertThrows(IllegalArgumentException::class.java) { ServiceIdentity(1000, 0) }
    }

    @Test
    fun rootVirtiofsdUsesTranslationNotNamespaceIdMaps() {
        assertEquals(listOf(
            "--translate-uid", "squash-guest:0:1000:4294967295", "--translate-uid", "host:1000:1000:1",
            "--translate-gid", "squash-guest:0:1001:4294967295", "--translate-gid", "host:1001:1001:1",
        ), virtiofsdTranslateArgs(ServiceIdentity(1000, 1001)))
    }

    @Test
    fun helpMustActuallyListBothTranslationOptionsAndReadonly() {
        val yes = parseVirtiofsdHelp("  --translate-uid <RULE>\n  --translate-gid <RULE>\n  --readonly\n")
        assertTrue(yes.translateIds)
        assertTrue(yes.readOnly)
        val no = parseVirtiofsdHelp("--translate-uid --uid-map --readonly-extra")
        assertFalse(no.translateIds)
        assertFalse(no.readOnly)
    }

    @Test
    fun untrustedOrUnresponsiveDaemonsAreNeverUsed() {
        val path = "/usr/libexec/virtiofsd"
        var ran = false
        fun host(trusted: Boolean, help: String?) = object : HostView {
            override fun exists(pathToCheck: String) = pathToCheck == path
            override fun readText(path: String): String? = null
            override fun accessible(path: String, write: Boolean) = false
            override fun list(dir: String) = emptyList<String>()
            override fun env(name: String): String? = null
            override fun trustedExecutable(pathToCheck: String) = trusted && pathToCheck == path
            override fun helpText(pathToCheck: String): String? { ran = true; return help }
        }
        assertNull(probeVirtiofsd(host(false, "--translate-uid --translate-gid")).facts)
        assertFalse(ran)
        assertNull(probeVirtiofsd(host(true, null)).facts)
        assertTrue(ran)
        assertEquals(VirtiofsdFacts(path, true, true), probeVirtiofsd(host(true, "--translate-uid --translate-gid --readonly")).facts)
    }
}
