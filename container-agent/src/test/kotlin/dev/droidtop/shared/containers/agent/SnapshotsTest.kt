package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.Compartment
import dev.droidtop.shared.containers.engine.CompartmentBackend
import dev.droidtop.shared.containers.engine.CompartmentRuntime
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SnapshotsTest {
    private val id = "a".repeat(64)
    private val container = Compartment("box", "box", CompartmentRuntime(CompartmentBackend.INTEGRATED_CONTAINER, id))
    private val uuid = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"

    private fun images(vararg names: String) =
        "[" + names.joinToString(",") { """{"Id":"i","Names":["$it"],"Created":1700000000}""" } + "]"

    @Test
    fun snapshotImagesAreNamedPerCompartmentAndValidated() {
        assertEquals("localhost/mytop-snapshots/box:before-upgrade", snapshotImage("box", "before-upgrade"))
        assertThrows(IllegalArgumentException::class.java) { snapshotImage("box", "Bad Name") }
        assertThrows(IllegalArgumentException::class.java) { snapshotImage("box", "../x") }
        assertThrows(IllegalArgumentException::class.java) { snapshotImage("Box", "ok") }
    }

    @Test
    fun podmanSnapshotCommitsTheEnrolledContainerAndExplainsWhatItHolds() {
        val calls = mutableListOf<List<String>>()
        val snap = PodmanSnapshots { calls += it; if (it.contains("images")) ProviderOutput(0, "[]") else ProviderOutput(0, "sha\n") }
        val reply = snap.create(container, "s1") as SnapshotReply.Created
        assertEquals(listOf("/usr/bin/podman", "--remote=false", "commit", "--pause=true", "--quiet", "--", id, "localhost/mytop-snapshots/box:s1"), calls.last())
        assertTrue(reply.notes.any { it.contains("not bind mounts") } && reply.notes.any { it.contains("not rolled back") })
    }

    @Test
    fun anExistingSnapshotNameIsRefusedBeforeCommitting() {
        val calls = mutableListOf<List<String>>()
        val snap = PodmanSnapshots { calls += it; ProviderOutput(0, images("localhost/mytop-snapshots/box:s1")) }
        assertTrue(snap.create(container, "s1") is SnapshotReply.Refused)
        assertTrue(calls.none { it.contains("commit") })
    }

    @Test
    fun listingKeepsOnlyThisCompartmentsSnapshots() {
        val out = images("localhost/mytop-snapshots/box:b", "localhost/mytop-snapshots/box:a", "localhost/mytop-snapshots/other:x", "localhost/mytop-snapshots/box:Bad Tag", "docker.io/library/alpine:3")
        val listed = PodmanSnapshots { ProviderOutput(0, out) }.list("box") as SnapshotReply.Listed
        assertEquals(listOf("a", "b"), listed.snapshots.map { it.name })
        assertEquals(1700000000L, listed.snapshots.first().createdEpochSeconds)
    }

    @Test
    fun podmanFailuresAndBadOutputAreReportedNotThrown() {
        assertTrue(PodmanSnapshots { throw IOException("no podman") }.create(container, "s") is SnapshotReply.Failed)
        assertTrue(PodmanSnapshots { if (it.contains("images")) ProviderOutput(0, "[]") else ProviderOutput(125, "") }.create(container, "s") is SnapshotReply.Failed)
        assertEquals(emptyList<SnapshotInfo>(), ((PodmanSnapshots { ProviderOutput(0, "garbage") }.list("box")) as SnapshotReply.Listed).snapshots)
        assertEquals(emptyList<SnapshotInfo>(), ((PodmanSnapshots { ProviderOutput(1, "") }.list("box")) as SnapshotReply.Listed).snapshots)
    }

    @Test
    fun deleteRemovesOnlyAnExistingSnapshotImage() {
        val calls = mutableListOf<List<String>>()
        val snap = PodmanSnapshots { calls += it; if (it.contains("images")) ProviderOutput(0, images("localhost/mytop-snapshots/box:s1")) else ProviderOutput(0, "") }
        assertTrue(snap.delete("box", "s1") is SnapshotReply.Done)
        assertEquals(listOf("/usr/bin/podman", "--remote=false", "rmi", "--", "localhost/mytop-snapshots/box:s1"), calls.last())
        assertTrue(snap.delete("box", "missing") is SnapshotReply.Refused)
    }

    @Test
    fun vmSnapshotsGoThroughTheSessionAndEscapeTheDescription() {
        val seen = mutableListOf<Pair<List<String>, String?>>()
        val vm = LibvirtSnapshots { c, stdin -> seen += c to stdin; ProviderOutput(0, "s1\n") }
        val reply = vm.create(uuid, "s1", "a <b> & c") as SnapshotReply.Created
        assertTrue(reply.notes.single().contains("qcow2"))
        assertEquals("<domainsnapshot><name>s1</name><description>a &lt;b&gt; &amp; c</description></domainsnapshot>", seen.single().second)
        assertEquals(listOf("create", uuid, "s1"), seen.single().first.takeLast(3))
    }

    @Test
    fun vmCreationNeedsTheProviderToConfirmTheName() {
        assertTrue(LibvirtSnapshots { _, _ -> ProviderOutput(0, "other\n") }.create(uuid, "s1", "d") is SnapshotReply.Failed)
        assertTrue(LibvirtSnapshots { _, _ -> ProviderOutput(1, "") }.create(uuid, "s1", "d") is SnapshotReply.Failed)
        assertTrue(LibvirtSnapshots { _, _ -> ProviderOutput(0, "s1") }.create(uuid, "Bad Name", "d") is SnapshotReply.Refused)
    }

    @Test
    fun vmListingParsesNameAndTimeAndDropsMalformedRows() {
        val listed = LibvirtSnapshots { _, _ -> ProviderOutput(0, "b 200\na 100\nBad 5\nnotime\n") }.list(uuid) as SnapshotReply.Listed
        assertEquals(listOf("a" to 100L, "b" to 200L), listed.snapshots.map { it.name to it.createdEpochSeconds })
    }

    @Test
    fun revertingNeedsExplicitConfirmation() {
        val calls = mutableListOf<List<String>>()
        val vm = LibvirtSnapshots { c, _ -> calls += c; ProviderOutput(0, "") }
        val refused = vm.revert(uuid, "s1", confirmed = false)
        assertTrue(refused is SnapshotReply.Refused && (refused as SnapshotReply.Refused).reason.contains("--confirm"))
        assertTrue(calls.isEmpty())
        assertTrue(vm.revert(uuid, "s1", confirmed = true) is SnapshotReply.Done)
        assertEquals("revert", calls.single()[4])
        assertTrue(vm.delete(uuid, "s1") is SnapshotReply.Done)
    }

    @Test
    fun launchFailuresBecomeFailedReplies() {
        val vm = LibvirtSnapshots { _, _ -> throw IOException("no python") }
        assertTrue(vm.list(uuid) is SnapshotReply.Failed && vm.delete(uuid, "s") is SnapshotReply.Failed)
        assertFalse(snapshotKind(container) == "libvirt-internal")
    }
}
