package dev.droidtop.shared.containers.agent

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VmDeletionTest {
    private val uuid = "11111111-2222-3333-4444-555555555555"

    private fun deleter(stdout: String, exit: Int = 0, unenroll: () -> String? = { null }, seen: MutableList<List<String>> = mutableListOf()) =
        VmDeleter({ command -> seen += command; ProviderOutput(exit, stdout) }, unenroll)

    @Test
    fun disksAreKeptByDefaultAndTheBoundaryIsPassedToTheProvider() {
        val seen = mutableListOf<List<String>>()
        val reply = deleter("""{"undefined": true, "deletedDisks": [], "keptDisks": ["/d/a.qcow2"]}""", seen = seen).delete("vm", uuid, false, "/home/u/.local/share/lavender-containers/disks")
        assertEquals(VmDeleteReply.Deleted("vm", uuid, emptyList(), listOf("/d/a.qcow2")), reply)
        val args = seen.single().takeLast(3)
        assertEquals(listOf(uuid, "false", "/home/u/.local/share/lavender-containers/disks"), args)
    }

    @Test
    fun deletingDisksIsAskedForExplicitly() {
        val seen = mutableListOf<List<String>>()
        deleter("""{"undefined": true, "deletedDisks": ["/b/x.qcow2"], "keptDisks": ["/other/y.qcow2"]}""", seen = seen).delete("vm", uuid, true, "/b")
        assertEquals("true", seen.single()[seen.single().size - 2])
    }

    @Test
    fun aRunningVmIsRefusedAndNothingIsUnlisted() {
        var unlisted = 0
        val reply = deleter("""{"refused": "Stop the VM first. It is running."}""", exit = 2, unenroll = { unlisted++; null }).delete("vm", uuid, false, "/b")
        assertEquals(VmDeleteReply.Refused(listOf("Stop the VM first. It is running.")), reply)
        assertEquals(0, unlisted)
    }

    @Test
    fun libvirtsOwnReasonIsPassedUp() {
        val reply = deleter("libvirt-error: cannot undefine transient domain\n", exit = 3).delete("vm", uuid, false, "/b")
        assertEquals(VmDeleteReply.Failed("Libvirt could not delete the VM: cannot undefine transient domain.", removed = false), reply)
    }

    @Test
    fun aVmThatIsGoneButStillListedIsReported() {
        val reply = deleter("""{"undefined": true}""", unenroll = { "No such enrolled workload" }).delete("vm", uuid, false, "/b")
        assertTrue(reply is VmDeleteReply.Failed && reply.removed)
    }

    @Test
    fun aBadIdOrAProviderThatCannotRunIsNotADeletion() {
        assertTrue(deleter("{}").delete("vm", "nope", false, "/b") is VmDeleteReply.Refused)
        val failing = VmDeleter({ throw IOException("x") }, unenroll = { null }).delete("vm", uuid, false, "/b")
        assertTrue(failing is VmDeleteReply.Failed && !failing.removed)
        assertTrue(deleter("garbage", exit = 1).delete("vm", uuid, false, "/b") is VmDeleteReply.Failed)
    }

    @Test
    fun providerErrorTextIsOneShortPlainLine() {
        assertEquals("monitor.sock too long", providerErrorText("noise\nlibvirt-error: monitor.sock too long\n"))
        assertNull(providerErrorText("nothing here"))
        assertEquals(200, providerErrorText("libvirt-error: " + "x".repeat(500))!!.length)
        assertEquals("a b", providerErrorText("libvirt-error: a\u0007 b"))
        assertNull(providerErrorText("libvirt-error:    "))
    }

    @Test
    fun aFailureSentenceCarriesTheReasonOrFallsBack() {
        assertEquals("Libvirt could not start the VM: UNIX socket path too long.", failureWithReason("Libvirt could not start the VM", "UNIX socket path too long", "fallback"))
        assertEquals("fallback", failureWithReason("x", null, "fallback"))
    }
}
