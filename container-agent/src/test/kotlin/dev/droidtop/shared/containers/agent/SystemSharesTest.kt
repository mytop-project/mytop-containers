package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.LibvirtConnection
import dev.droidtop.shared.containers.engine.VirtiofsShare
import dev.droidtop.shared.containers.engine.VmDisk
import dev.droidtop.shared.containers.engine.VmHomeAccess
import dev.droidtop.shared.containers.engine.VmSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The identity a system share maps guest root onto, and what is refused or said about it. Synthetic text only. */
class SystemSharesTest {
    private fun status(uid: String, gid: String) = "Name:\trainbow-virtd\nUmask:\t0022\nUid:\t$uid\nGid:\t$gid\nGroups:\t10 1000\n"

    private val base = VmSpec(name = "box", cpus = 2, memoryMiB = 2048, disks = listOf(VmDisk("/v/box.qcow2", createSizeGiB = 5)))
    private val system = base.copy(connection = LibvirtConnection.SYSTEM)
    private val user = ShareIdentity(1000, 1001)

    @Test
    fun theIdentityComesFromTheProcessAndNeedsEveryIdToAgree() {
        assertEquals(ShareIdentity(1000, 1001), parseShareIdentity(status("1000\t1000\t1000\t1000", "1001\t1001\t1001\t1001")))
        // Root, in either the user or the group, is unknown.
        assertNull(parseShareIdentity(status("0\t0\t0\t0", "1001\t1001\t1001\t1001")))
        assertNull(parseShareIdentity(status("1000\t1000\t1000\t1000", "0\t0\t0\t0")))
        // A real/effective mix (setuid or a changed identity) is not one identity.
        assertNull(parseShareIdentity(status("1000\t0\t1000\t1000", "1001\t1001\t1001\t1001")))
        assertNull(parseShareIdentity(status("1000\t1000\t1000\t1000", "1001\t1002\t1001\t1001")))
        // The invalid (uid_t)-1, a missing line, text that is not numbers, and no text at all.
        assertNull(parseShareIdentity(status("4294967295\t4294967295\t4294967295\t4294967295", "1001\t1001\t1001\t1001")))
        assertNull(parseShareIdentity("Name:\tx\nGid:\t1001\t1001\t1001\t1001\n"))
        assertNull(parseShareIdentity(status("abc\t1000\t1000\t1000", "1001\t1001\t1001\t1001")))
        assertNull(parseShareIdentity(status("1000", "1001")))
        assertNull(parseShareIdentity(null))
        assertThrows(IllegalArgumentException::class.java) { ShareIdentity(0, 1000) }
        assertThrows(IllegalArgumentException::class.java) { ShareIdentity(1000, 0) }
    }

    @Test
    fun theLocalIdentityIsReadFromProcSelfStatusOnly() {
        val read = mutableListOf<String>()
        val host = object : HostView {
            override fun exists(path: String) = false
            override fun readText(path: String): String? {
                read += path
                return status("1000\t1000\t1000\t1000", "1000\t1000\t1000\t1000")
            }
            override fun accessible(path: String, write: Boolean) = false
            override fun list(dir: String) = emptyList<String>()
            override fun env(name: String): String? = null
        }
        assertEquals(ShareIdentity(1000, 1000), localShareIdentity(host))
        assertEquals(listOf("/proc/self/status"), read)
    }

    @Test
    fun onlySystemSharesAreAffectedAndTheIdentityIsAskedForOnlyThen() {
        val folder = listOf(VirtiofsShare("/srv", "srv"))
        assertEquals(false, systemSharesRequested(base))
        assertEquals(false, systemSharesRequested(base.copy(shares = folder, home = VmHomeAccess.READ_WRITE)))
        assertEquals(false, systemSharesRequested(system))
        assertEquals(true, systemSharesRequested(system.copy(shares = folder)))
        assertEquals(true, systemSharesRequested(system.copy(home = VmHomeAccess.READ_ONLY)))
        assertNull(systemShareIdentity(system) { error("not asked") })
        assertEquals(user, systemShareIdentity(system.copy(shares = folder)) { user })
        assertEquals(emptyList<String>(), systemShareProblems(base.copy(shares = listOf(VirtiofsShare("/srv", "srv", readOnly = true))), null))
        assertEquals(emptyList<String>(), systemShareProblems(system, null))
    }

    @Test
    fun problemsAreEachReportedOnceAndNeverDowngraded() {
        val rw = system.copy(shares = listOf(VirtiofsShare("/srv", "srv")))
        val ro = system.copy(home = VmHomeAccess.READ_ONLY)
        assertEquals(emptyList<String>(), systemShareProblems(rw, user))
        assertEquals(listOf(SYSTEM_SHARE_IDENTITY_REFUSAL), systemShareProblems(rw, null))
        assertEquals(listOf(SYSTEM_READONLY_REFUSAL), systemShareProblems(ro, user))
        assertEquals(listOf(SYSTEM_SHARE_IDENTITY_REFUSAL, SYSTEM_READONLY_REFUSAL), systemShareProblems(ro, null))
    }

    @Test
    fun theRefusalsAndTheNoteStateOnlyWhatIsKnown() {
        // The read-only refusal states the documented requirement and that it is not verified; it never claims support.
        assertTrue(SYSTEM_READONLY_REFUSAL.contains("libvirt 11") && SYSTEM_READONLY_REFUSAL.contains("virtiofsd 1.13"))
        assertTrue(SYSTEM_READONLY_REFUSAL.contains("does not verify") && SYSTEM_READONLY_REFUSAL.contains("Nothing was created"))
        assertTrue(SYSTEM_SHARE_IDENTITY_REFUSAL.contains("not root") && SYSTEM_SHARE_IDENTITY_REFUSAL.contains("Nothing was created"))
        val note = systemShareNotes(system.copy(home = VmHomeAccess.READ_WRITE), user).single()
        assertTrue(note, note.contains("only the guest's root user (uid 0, gid 0)") && note.contains("uid 1000, gid 1001"))
        assertTrue(note, note.contains("Other guest users are not mapped") && note.contains("not tested with a running guest"))
        assertTrue(note, note.contains("Permissions, ACLs and labels were not changed"))
        // No note without a system share or without an identity.
        assertEquals(emptyList<String>(), systemShareNotes(system, user))
        assertEquals(emptyList<String>(), systemShareNotes(base.copy(home = VmHomeAccess.READ_WRITE), user))
        assertEquals(emptyList<String>(), systemShareNotes(system.copy(home = VmHomeAccess.READ_WRITE), null))
    }

    @Test
    fun everySystemShareGetsExactlyOneGuestRootMappingAndSessionSharesGetNone() {
        val shares = listOf(VirtiofsShare("/srv/a", "a"), VirtiofsShare("/srv/b", "b"))
        val xml = renderDomainXml(system.copy(shares = shares), shareIdentity = user)
        assertEquals(2, Regex("<idmap>").findAll(xml).count())
        assertEquals(2, Regex("<uid start=\"0\" target=\"1000\" count=\"1\"/>").findAll(xml).count())
        assertEquals(2, Regex("<gid start=\"0\" target=\"1001\" count=\"1\"/>").findAll(xml).count())
        // Nothing but guest 0 is mapped, and the host's root is not a target.
        assertEquals(2, Regex("<uid ").findAll(xml).count())
        assertEquals(2, Regex("<gid ").findAll(xml).count())
        assertTrue(!xml.contains("target=\"0\"") && !xml.contains("<readonly"))
        // A session domain is unchanged even when an identity is offered.
        assertTrue(!renderDomainXml(base.copy(shares = shares), shareIdentity = user).contains("idmap"))
        // A system domain without folders needs no identity.
        assertTrue(!renderDomainXml(system).contains("idmap"))
    }
}
