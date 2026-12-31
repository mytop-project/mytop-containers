package dev.droidtop.shared.containers.agent

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ContainerDeletionTest {
    private val id = "a".repeat(64)

    private class Fake(val state: String, val removeExit: Int = 0, val inspectExit: Int = 0) {
        val calls = mutableListOf<List<String>>()
        fun run(command: List<String>): ProviderOutput {
            calls += command
            return when {
                "inspect" in command -> ProviderOutput(inspectExit, state + "\n")
                "rm" in command -> ProviderOutput(removeExit, "")
                else -> throw IOException("unexpected")
            }
        }
    }

    @Test
    fun aStoppedContainerIsRemovedThenUnlisted() {
        val fake = Fake("exited")
        var unlisted = 0
        val reply = ContainerDeleter(fake::run) { unlisted++; null }.delete("dev", id)
        assertTrue(reply is ContainerDeleteReply.Deleted)
        assertEquals(1, unlisted)
        assertEquals(listOf("/usr/bin/podman", "--remote=false", "container", "inspect"), fake.calls.first().take(4))
        val rm = fake.calls.single { "rm" in it }
        assertEquals(listOf("rm", "--", id), rm.takeLast(3))
    }

    @Test
    fun itNeverForcesAndNeverRemovesVolumes() {
        val fake = Fake("exited")
        ContainerDeleter(fake::run) { null }.delete("dev", id)
        val flat = fake.calls.flatten()
        assertFalse("--force" in flat)
        assertFalse("-f" in flat)
        assertFalse("-v" in flat)
        assertFalse("--volumes" in flat)
    }

    @Test
    fun aRunningOrPausedContainerIsRefusedWithoutTouchingIt() {
        for (state in listOf("running", "paused", "stopping")) {
            val fake = Fake(state)
            var unlisted = 0
            val reply = ContainerDeleter(fake::run) { unlisted++; null }.delete("dev", id)
            assertTrue(reply is ContainerDeleteReply.Refused)
            assertEquals(0, unlisted)
            assertTrue(fake.calls.none { "rm" in it })
        }
    }

    @Test
    fun aFailedRemovalKeepsTheContainerListed() {
        val fake = Fake("exited", removeExit = 1)
        var unlisted = 0
        val reply = ContainerDeleter(fake::run) { unlisted++; null }.delete("dev", id)
        assertEquals(ContainerDeleteReply.Failed("Podman could not delete the container.", removed = false), reply)
        assertEquals(0, unlisted)
    }

    @Test
    fun aContainerThatIsGoneButStillListedIsReportedAsSuch() {
        val reply = ContainerDeleter(Fake("exited")::run) { "No such enrolled workload" }.delete("dev", id)
        assertTrue(reply is ContainerDeleteReply.Failed && reply.removed)
    }

    @Test
    fun aMissingContainerOrABadIdIsRefused() {
        assertTrue(ContainerDeleter(Fake("", inspectExit = 125)::run) { null }.delete("dev", id) is ContainerDeleteReply.Refused)
        assertTrue(ContainerDeleter(Fake("exited")::run) { null }.delete("dev", "not-an-id") is ContainerDeleteReply.Refused)
    }
}
