package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.CapabilityEvidence
import dev.droidtop.shared.containers.engine.CapabilityStatus
import dev.droidtop.shared.containers.engine.Compartment
import dev.droidtop.shared.containers.engine.CompartmentBackend
import dev.droidtop.shared.containers.engine.CompartmentRuntime
import dev.droidtop.shared.containers.engine.EvidenceBasis
import dev.droidtop.shared.containers.engine.GuestArchCapability
import dev.droidtop.shared.containers.engine.HostCapability
import dev.droidtop.shared.containers.engine.HostCapabilityReport
import dev.droidtop.shared.containers.engine.LibvirtCapabilityReply
import dev.droidtop.shared.containers.engine.LibvirtCapabilityReport
import dev.droidtop.shared.containers.engine.LibvirtConnection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Session and system are separate identities everywhere: backends, scripts, discovery, enrollment, validation. */
class SystemLibvirtRoutingTest {
    private val uuid = "11111111-2222-3333-4444-555555555555"
    private val session = CompartmentRuntime(CompartmentBackend.LIBVIRT_QEMU_SESSION, uuid)
    private val system = CompartmentRuntime(CompartmentBackend.LIBVIRT_QEMU_SYSTEM, uuid)

    private val sample = """
        import libvirt
        c = libvirt.open("qemu:///session")
        if c.getURI() != "qemu:///session":
            raise RuntimeError("wrong")
    """.trimIndent()

    @Test
    fun theSameUuidOnTheTwoConnectionsIsTwoDifferentRuntimes() {
        assertNotEquals(session, system)
        assertEquals(LibvirtConnection.SESSION, session.backend.libvirtConnection)
        assertEquals(LibvirtConnection.SYSTEM, system.backend.libvirtConnection)
        val both = listOf(Compartment("vm-a", "A", session), Compartment("vm-b", "B", system))
        assertEquals(2, both.map { it.runtime }.toSet().size)
    }

    @Test
    fun backendsAreBoundToTheirOwnConnection() {
        val onSession = compartmentBackend(session) as LibvirtQemuSession
        val onSystem = compartmentBackend(system) as LibvirtQemuSession
        assertEquals(LibvirtConnection.SESSION, onSession.connection)
        assertEquals(LibvirtConnection.SYSTEM, onSystem.connection)
        assertEquals(uuid, onSystem.allowedId)
    }

    @Test
    fun aScriptIsRewrittenToExactlyTheRequestedConnection() {
        val forSystem = libvirtScript(sample, CompartmentBackend.LIBVIRT_QEMU_SYSTEM)
        assertTrue(forSystem.contains("libvirt.open(\"qemu:///system\")") && forSystem.contains("getURI() != \"qemu:///system\""))
        assertFalse(forSystem.contains("qemu:///session"))
        assertEquals(sample, libvirtScript(sample, CompartmentBackend.LIBVIRT_QEMU_SESSION))
        // A container backend never gets a libvirt script at all.
        assertThrows(IllegalStateException::class.java) { libvirtScript(sample, CompartmentBackend.ROOTLESS_PODMAN) }
    }

    @Test
    fun discoveryOnOneConnectionNeverMarksTheOthersDomainsAsEnrolled() {
        val enrolledOnSession = listOf(Compartment("vm-a", "A", session))
        val onSystem = parseWorkloads(CompartmentBackend.LIBVIRT_QEMU_SYSTEM, enrolledOnSession, "$uuid guest")
        assertEquals(CompartmentBackend.LIBVIRT_QEMU_SYSTEM, onSystem.backend)
        assertEquals(null, onSystem.workloads.single().enrolledCompartmentId)
        val onSession = parseWorkloads(CompartmentBackend.LIBVIRT_QEMU_SESSION, enrolledOnSession, "$uuid guest")
        assertEquals("vm-a", onSession.workloads.single().enrolledCompartmentId)
        val bothEnrolled = enrolledOnSession + Compartment("vm-b", "B", system)
        assertEquals("vm-b", parseWorkloads(CompartmentBackend.LIBVIRT_QEMU_SYSTEM, bothEnrolled, "$uuid guest").workloads.single().enrolledCompartmentId)
    }

    @Test
    fun deniedSystemAccessIsSaidAsAuthorizationAndNeverRetriedWithMoreAuthority() {
        val denied = probeLibvirt(LibvirtConnection.SYSTEM) { throw java.io.IOException("authentication unavailable: access denied by polkit") }
        val reason = (denied as LibvirtCapabilityReply.Unavailable).reason
        assertTrue(reason, reason.contains("access denied by polkit"))
        assertTrue(reason, reason.contains("qemu:///system") && reason.contains("Nothing is run as root"))
        // The session probe's refusal never mentions the system connection.
        val sessionDenied = probeLibvirt(LibvirtConnection.SESSION) { throw java.io.IOException("no daemon") } as LibvirtCapabilityReply.Unavailable
        assertFalse(sessionDenied.reason.contains("qemu:///system"))
    }

    @Test
    fun theProbeRunsTheScriptBoundToTheRequestedConnection() {
        val seen = mutableListOf<ProcessBuilder>()
        probeLibvirt(LibvirtConnection.SYSTEM) { builder -> seen += builder; throw java.io.IOException("stop") }
        val script = seen.single().command()[3]
        assertTrue(script.contains("qemu:///system") && !script.contains("qemu:///session"))
        assertTrue(seen.single().command().none { it.contains("sudo") || it.contains("pkexec") })
    }

    @Test
    fun theSpecFormIsJudgedByTheConnectionTheSpecNames() {
        val asked = mutableListOf<LibvirtConnection>()
        val specJson = """{"name":"s","connection":"SYSTEM","cpus":2,"memoryMiB":2048,"acceleration":"TCG","firmware":"BIOS","disks":[{"path":"/v/s.qcow2","createSizeGiB":5}]}"""
        val ready = HostCapabilityReport(HostCapability.entries.map { CapabilityEvidence(it, CapabilityStatus.AVAILABLE, EvidenceBasis.OBSERVED, "ok") })
        val answer = LibvirtCapabilityReply.Report(
            LibvirtCapabilityReport(
                LibvirtConnection.SYSTEM, "x86_64", null,
                listOf(GuestArchCapability("x86_64", "/usr/bin/qemu-system-x86_64", listOf("q35"), "q35", true, true, firmwareAutoselect = true)),
            ),
        )
        val ok = validateSpec("vm", specJson, libvirt = { asked += it; answer }) { ready }
        assertTrue(ok.problems.toString(), ok.ok)
        assertEquals(listOf(LibvirtConnection.SYSTEM), asked)
        // A session answer to a system question is a routing error, not a pass.
        val wrong = validateSpec("vm", specJson, libvirt = { LibvirtCapabilityReply.Report(answer.report.copy(connection = LibvirtConnection.SESSION)) }) { ready }
        assertFalse(wrong.ok)
        assertTrue(wrong.problems.single().contains("not qemu:///system"))
        // Denied access is a visible problem, in libvirt's words.
        val denied = validateSpec("vm", specJson, libvirt = { LibvirtCapabilityReply.Unavailable("access denied by polkit") }) { ready }
        assertEquals(listOf("libvirt: access denied by polkit"), denied.problems)
        // The system socket missing from the host report is named, not skipped.
        val noSocket = HostCapabilityReport(ready.evidence.map {
            if (it.capability == HostCapability.LIBVIRT_SYSTEM) it.copy(status = CapabilityStatus.UNAVAILABLE, detail = "no socket") else it
        })
        assertTrue(validateSpec("vm", specJson, libvirt = { answer }) { noSocket }.problems.contains("LIBVIRT_SYSTEM: no socket"))
    }

    @Test
    fun theFormChecksSystemShareCapabilitiesAndIdentityWithoutWeakeningTheRequest() {
        val evidence = HostCapability.entries.map { CapabilityEvidence(it, CapabilityStatus.AVAILABLE, EvidenceBasis.OBSERVED, "ok") }
        val ready = HostCapabilityReport(evidence, virtiofsd = dev.droidtop.shared.containers.engine.VirtiofsdFacts("/usr/libexec/virtiofsd", true, true))
        val answer = LibvirtCapabilityReply.Report(
            LibvirtCapabilityReport(
                LibvirtConnection.SYSTEM, "x86_64", 11_000_000,
                listOf(GuestArchCapability("x86_64", "/usr/bin/qemu-system-x86_64", listOf("q35"), "q35", true, true, firmwareAutoselect = true)),
            ),
        )
        val disks = """"disks":[{"path":"/v/s.qcow2","createSizeGiB":5}]"""
        val base = """"name":"s","connection":"SYSTEM","cpus":2,"memoryMiB":2048,"acceleration":"TCG","firmware":"BIOS""""
        val user = ServiceIdentity(1000, 1000)
        for (extra in listOf(""""home":"READ_ONLY"""", """"home":"READ_WRITE"""", """"shares":[{"hostDir":"/srv","tag":"srv"}]""")) {
            val reply = validateSpec("vm", "{$base,$extra,$disks}", libvirt = { answer }, serviceIdentity = { user }) { ready }
            assertTrue("$extra ${reply.problems}", reply.ok)
            val unknown = validateSpec("vm", "{$base,$extra,$disks}", libvirt = { answer }, serviceIdentity = { null }) { ready }
            assertFalse(extra, unknown.ok)
            assertEquals(listOf(SYSTEM_SHARE_IDENTITY_REFUSAL), unknown.problems)
        }
        val old = LibvirtCapabilityReply.Report(answer.report.copy(libvirtVersion = 10_000_000))
        val ro = validateSpec("vm", """{$base,"home":"READ_ONLY",$disks}""", libvirt = { old }, serviceIdentity = { user }) { ready }
        assertFalse(ro.ok)
        assertTrue(ro.problems.any { it.contains("libvirt 11") })
        val noVirtiofs = ready.copy(evidence = evidence.map {
            if (it.capability == HostCapability.VIRTIOFS) it.copy(status = CapabilityStatus.UNAVAILABLE, detail = "no virtiofsd") else it
        })
        val missing = validateSpec("vm", """{$base,"home":"READ_WRITE",$disks}""", libvirt = { answer }, serviceIdentity = { user }) { noVirtiofs }
        assertFalse(missing.ok)
        assertTrue(missing.problems.contains("VIRTIOFS: no virtiofsd"))
        val sound = validateSpec("vm", """{$base,"pipewireRuntimeDir":"/run/user/1000",$disks}""", libvirt = { answer }) { ready }
        assertFalse(sound.ok)
        assertTrue(sound.problems.single().contains("PipeWire"))
    }
}
