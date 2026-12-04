package dev.droidtop.shared.containers.agent

import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class MemoryStore(val files: MutableMap<Path, String> = mutableMapOf(), val failWith: IOException? = null) : ContextStore {
    override fun read(path: Path): String? = files[path]
    override fun createNew(path: Path, content: String) {
        failWith?.let { throw it }
        if (path in files) throw FileAlreadyExistsException(path.toString())
        files[path] = content
    }
}

class DockerSetupTest {
    private val home = Path.of("/home/u")

    @Test
    fun installsOnlyTheMetadataFileForTheRootlessPodmanSocket() {
        val store = MemoryStore()
        val reply = installDockerContext(home, "/run/user/1000", "mytop-podman", store) as ContextInstallReply.Installed
        assertEquals("docker context use mytop-podman", reply.useCommand)
        val path = Path.of(reply.path)
        assertTrue(path.startsWith("/home/u/.docker/contexts/meta/"))
        assertEquals(1, store.files.size)
        assertTrue(store.files.getValue(path).contains("unix:///run/user/1000/podman/podman.sock"))
        // Selecting the context is the user's choice, so no Docker config file is written.
        assertTrue(store.files.keys.none { it.fileName.toString() == "config.json" })
    }

    @Test
    fun installingTwiceChangesNothing() {
        val store = MemoryStore()
        installDockerContext(home, "/run/user/1000", "mytop-podman", store)
        val before = store.files.toMap()
        assertTrue(installDockerContext(home, "/run/user/1000", "mytop-podman", store) is ContextInstallReply.AlreadyInstalled)
        assertEquals(before, store.files)
    }

    @Test
    fun aDifferentExistingFileIsNeverOverwritten() {
        val store = MemoryStore()
        installDockerContext(home, "/run/user/1000", "mytop-podman", store)
        val path = store.files.keys.single()
        store.files[path] = "{\"someone\":\"else\"}"
        val reply = installDockerContext(home, "/run/user/1000", "mytop-podman", store)
        assertTrue(reply is ContextInstallReply.Refused)
        assertEquals("{\"someone\":\"else\"}", store.files.getValue(path))
    }

    @Test
    fun badNamesAndWriteFailuresAreRefusedNotThrown() {
        assertTrue(installDockerContext(home, "/run/user/1000", "Bad Name", MemoryStore()) is ContextInstallReply.Refused)
        val failing = MemoryStore(failWith = IOException("disk full"))
        val reply = installDockerContext(home, "/run/user/1000", "mytop-podman", failing) as ContextInstallReply.Refused
        assertTrue(reply.reason.contains("disk full"))
    }

    @Test
    fun theSocketIsAlwaysTheUsersOwnNeverCallerChosen() {
        val store = MemoryStore()
        installDockerContext(home, "/run/user/1000/", "mytop-podman", store)
        assertTrue(store.files.values.single().contains("unix:///run/user/1000/podman/podman.sock"))
        assertFalse(store.files.values.single().contains("docker.sock"))
    }

    private fun supervisor(uid: Long, script: (List<String>) -> ProviderOutput, seen: MutableList<List<String>> = mutableListOf()) =
        PodmanSocketSupervisor(uid) { seen += it; script(it) }

    @Test
    fun statusReadsTheUserUnitOnly() {
        val seen = mutableListOf<List<String>>()
        val s = supervisor(1000, { cmd -> ProviderOutput(0, if (cmd[2] == "is-enabled") "enabled\n" else "inactive\n") }, seen)
        assertEquals(PodmanSocketStatus(enabled = true, active = false), s.status())
        assertTrue(seen.all { it[0] == "/usr/bin/systemctl" && it[1] == "--user" && it.last() == "podman.socket" })
    }

    @Test
    fun unknownOutputIsUnknownNotGuessed() {
        assertEquals(PodmanSocketStatus(null, null), supervisor(1000, { ProviderOutput(1, "weird") }).status())
        assertEquals(PodmanSocketStatus(null, null), supervisor(1000, { throw IOException("no systemctl") }).status())
    }

    @Test
    fun enablingStartsTheUnitAndChecksItIsActive() {
        val seen = mutableListOf<List<String>>()
        val s = supervisor(1000, { cmd -> ProviderOutput(0, if (cmd[2] == "is-active") "active" else "") }, seen)
        assertNull(s.enable())
        assertEquals(listOf("/usr/bin/systemctl", "--user", "enable", "--now", "podman.socket"), seen.first())
    }

    @Test
    fun enablingReportsFailureAndInactivity() {
        assertTrue(supervisor(1000, { ProviderOutput(1, "") }).enable()!!.contains("user session manager"))
        assertTrue(supervisor(1000, { cmd -> ProviderOutput(0, if (cmd[2] == "is-active") "inactive" else "") }).enable()!!.contains("not active"))
        assertTrue(supervisor(1000, { throw IOException("Could not launch systemctl") }).enable()!!.contains("Could not launch"))
    }

    @Test
    fun enablingNeverRunsAsRoot() {
        val seen = mutableListOf<List<String>>()
        assertTrue(supervisor(0, { ProviderOutput(0, "") }, seen).enable()!!.contains("non-root"))
        assertTrue(seen.isEmpty())
    }
}
