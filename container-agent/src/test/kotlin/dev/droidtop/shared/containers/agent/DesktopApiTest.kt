package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.Compartment
import dev.droidtop.shared.containers.engine.CompartmentBackend
import dev.droidtop.shared.containers.engine.CompartmentCapabilities
import dev.droidtop.shared.containers.engine.CompartmentCapabilitiesReply
import dev.droidtop.shared.containers.engine.CompartmentGuarantee
import dev.droidtop.shared.containers.engine.CompartmentResidualAuthority
import dev.droidtop.shared.containers.engine.CompartmentRuntime
import java.nio.file.Files
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopApiTest {
    private val podmanId = "a".repeat(64)
    private val vmId = "11111111-2222-3333-4444-555555555555"
    private val integratedId = "b".repeat(64)

    private val podman = Compartment("web", "Web", CompartmentRuntime(CompartmentBackend.ROOTLESS_PODMAN, podmanId))
    private val vm = Compartment("win", "Windows", CompartmentRuntime(CompartmentBackend.LIBVIRT_QEMU_SESSION, vmId))
    private val integrated = Compartment("dev", "Dev", CompartmentRuntime(CompartmentBackend.INTEGRATED_CONTAINER, integratedId), group = "stack")

    private fun status(c: Compartment, state: String?) = CompartmentStatus(c.id, c.name, c.runtime, state)

    @Test
    fun actionsFollowTheObservedStateAndNeverGuess() {
        assertEquals(setOf(DesktopAction.STOP, DesktopAction.PAUSE), actionsFor("running"))
        assertEquals(setOf(DesktopAction.RESUME), actionsFor("paused"))
        assertEquals(setOf(DesktopAction.RESUME, DesktopAction.STOP), actionsFor("suspended"))
        assertEquals(setOf(DesktopAction.START), actionsFor("exited"))
        assertEquals(setOf(DesktopAction.START), actionsFor("shutoff"))
        assertTrue(actionsFor(null).isEmpty())
        assertTrue(actionsFor("shutting-down").isEmpty())
        assertTrue(actionsFor("blocked").isEmpty())
    }

    @Test
    fun viewersFollowKindAndStateWithoutPromisingAppExport() {
        val list = desktopWorkloads(
            listOf(podman, vm, integrated),
            listOf(status(podman, "running"), status(vm, "running"), status(integrated, "exited")),
        )
        assertFalse(list[0].display)
        assertTrue(list[1].display && list[1].console)
        assertFalse(list[0].exportable)
        assertFalse(list[2].exportable)
        assertEquals("stack", list[2].group)
        val paused = desktopWorkloads(listOf(vm), listOf(status(vm, "paused")))[0]
        assertFalse(paused.display)
    }

    @Test
    fun integratedContainerNeverOffersUnimplementedExport() {
        for (state in listOf("running", "paused", "exited", null)) {
            val workload = desktopWorkloads(listOf(integrated), listOf(status(integrated, state))).single()
            assertFalse("Export is not a native daemon operation in state $state", workload.exportable)
            val snapshot = DesktopSnapshot(0, false, listOf(workload), emptyList())
            val text = desktopJson.encodeToString(snapshot)
            assertTrue(text.contains("\"exportable\":false"))
            assertEquals(snapshot, desktopJson.decodeFromString(DesktopSnapshot.serializer(), text))
        }
        assertTrue(desktopCapabilities().operations.none { it.name.contains("export") })
    }

    @Test
    fun missingObservationsAreUnavailableAndLeaveSiblingActionsIntact() {
        val (container, machine, sibling) = desktopWorkloads(
            listOf(podman, vm, integrated),
            listOf(status(vm, null), status(integrated, "running")),
        )
        for (workload in listOf(container, machine)) {
            assertEquals("unavailable", workload.state)
            assertTrue(workload.actions.isEmpty())
            assertFalse(workload.display)
            assertFalse(workload.console)
        }
        assertEquals("running", sibling.state)
        assertEquals(setOf(DesktopAction.STOP, DesktopAction.PAUSE), sibling.actions)
    }

    @Test
    fun onlyAVmThatExistsAsADomainOffersForceStop() {
        val list = desktopWorkloads(
            listOf(podman, vm, integrated),
            listOf(status(podman, "running"), status(vm, "running"), status(integrated, "running")),
        )
        assertFalse(DesktopAction.FORCE_STOP in list[0].actions)
        assertFalse(DesktopAction.FORCE_STOP in list[2].actions)
        assertTrue(DesktopAction.FORCE_STOP in list[1].actions)
        assertTrue(DesktopAction.STOP in list[1].actions)
        for (state in listOf("shutting-down", "paused")) {
            assertTrue(DesktopAction.FORCE_STOP in desktopWorkloads(listOf(vm), listOf(status(vm, state)))[0].actions)
        }
        for (state in listOf("shutoff", "crashed", null)) {
            assertFalse(DesktopAction.FORCE_STOP in desktopWorkloads(listOf(vm), listOf(status(vm, state)))[0].actions)
        }
    }

    @Test
    fun theSnapshotRoundTrips() {
        val snapshot = DesktopSnapshot(3, false, desktopWorkloads(listOf(podman), listOf(status(podman, "running"))), emptyList())
        val text = desktopJson.encodeToString(snapshot)
        assertEquals(snapshot, desktopJson.decodeFromString(DesktopSnapshot.serializer(), text))
        assertTrue(text.contains("\"state\":\"running\""))
    }

    private fun workload(id: String, state: String?) = DesktopWorkload(id, id.uppercase(), CompartmentBackend.ROOTLESS_PODMAN, podmanId, null, state, actionsFor(state), false, false, false)

    @Test
    fun theFirstObservationIsABaselineAndRecordsNothing() {
        val journal = DesktopEventJournal()
        journal.observe(listOf(workload("a", "running")))
        assertEquals(JournalRead(0L, false, emptyList()), journal.read(null))
    }

    @Test
    fun stateChangesAppearancesAndRemovalsBecomeEvents() {
        val journal = DesktopEventJournal()
        journal.observe(listOf(workload("a", "running"), workload("b", "exited")))
        journal.observe(listOf(workload("a", "exited"), workload("c", "running")))
        val read = journal.read(0)
        assertEquals(3L, read.cursor)
        assertEquals(
            listOf(DesktopEventKind.STATE_CHANGED, DesktopEventKind.APPEARED, DesktopEventKind.REMOVED),
            read.events.map { it.kind },
        )
        assertEquals("running", read.events[0].from)
        assertEquals("exited", read.events[0].to)
        assertEquals(listOf(2L, 3L), journal.read(1).events.map { it.seq })
        assertTrue(journal.read(3).events.isEmpty())
    }

    @Test
    fun aReplacementDoesNotInheritThePreviousInstanceState() {
        val journal = DesktopEventJournal()
        journal.observe(listOf(workload("a", "running")))
        val replacement = workload("a", DESKTOP_STATE_UNAVAILABLE).copy(instanceId = integratedId)
        journal.observe(listOf(replacement))
        val replaced = journal.read(0)
        assertEquals(listOf(DesktopEventKind.REMOVED, DesktopEventKind.APPEARED), replaced.events.map { it.kind })
        journal.observe(listOf(replacement.copy(state = "exited")))
        assertTrue(journal.read(replaced.cursor).events.isEmpty())
        journal.observe(listOf(replacement.copy(state = "running")))
        val transition = journal.read(replaced.cursor).events.single()
        assertEquals("exited", transition.from)
        assertEquals("running", transition.to)
    }

    @Test
    fun anObservationGapProducesNoEventAndKeepsTheLastKnownState() {
        val journal = DesktopEventJournal()
        journal.observe(listOf(workload("a", "running")))
        journal.observe(listOf(workload("a", DESKTOP_STATE_UNAVAILABLE)))
        assertEquals(0L, journal.read(null).cursor)
        journal.observe(listOf(workload("a", "running")))
        assertEquals(0L, journal.read(null).cursor)
        journal.observe(listOf(workload("a", "exited")))
        val event = journal.read(null).cursor
        assertEquals(1L, event)
    }

    @Test
    fun failuresAreRecordedAndTruncated() {
        val journal = DesktopEventJournal()
        journal.recordFailure("a", "A", "x".repeat(1000))
        val event = journal.read(0).events.single()
        assertEquals(DesktopEventKind.OPERATION_FAILED, event.kind)
        assertEquals(300, event.message?.length)
    }

    @Test
    fun aFutureOrDroppedCursorResets() {
        val journal = DesktopEventJournal(capacity = 2)
        journal.recordFailure("a", "A", "one")
        journal.recordFailure("a", "A", "two")
        journal.recordFailure("a", "A", "three")
        assertTrue(journal.read(99).reset) // the daemon restarted
        assertTrue(journal.read(0).reset) // event 1 was dropped
        assertEquals(listOf("two", "three"), journal.read(1).events.map { it.message })
        assertEquals(listOf("three"), journal.read(2).events.map { it.message })
        assertFalse(journal.read(2).reset)
    }

    private fun report(
        effective: Set<CompartmentGuarantee>,
        residual: Set<CompartmentResidualAuthority>,
        state: String? = "running",
        planned: Set<CompartmentGuarantee> = emptySet(),
        required: Set<CompartmentGuarantee> = emptySet(),
        reason: String? = null,
    ) = CompartmentCapabilitiesReply.Report(
        "dev", CompartmentCapabilities(integrated.runtime, effective, residual), required, required - effective, state, reason, planned,
    )

    @Test
    fun onlyObservedGuaranteesAreProven() {
        val panel = isolationPanel(
            report(setOf(CompartmentGuarantee.SEPARATE_KERNEL), emptySet(), required = setOf(CompartmentGuarantee.SEPARATE_KERNEL, CompartmentGuarantee.MEDIATED_FILES)),
            CompartmentBackend.LIBVIRT_QEMU_SESSION,
        )
        assertEquals(CompartmentGuarantee.entries.size, panel.claims.size)
        val verdicts = panel.claims.associate { it.guarantee to it.verdict }
        assertEquals(ClaimVerdict.PROVEN, verdicts[CompartmentGuarantee.SEPARATE_KERNEL])
        CompartmentGuarantee.entries.filter { it != CompartmentGuarantee.SEPARATE_KERNEL }.forEach {
            assertEquals(ClaimVerdict.NOT_PROVEN, verdicts[it])
        }
        assertEquals(setOf(CompartmentGuarantee.MEDIATED_FILES), panel.unmet)
        assertTrue(panel.note.contains("not claimed"))
    }

    @Test
    fun anUnobservedWorkloadProvesNothingEvenIfAGuaranteeIsListed() {
        val panel = isolationPanel(
            report(setOf(CompartmentGuarantee.SEPARATE_KERNEL), emptySet(), state = null, reason = "libvirt is not reachable"),
            CompartmentBackend.LIBVIRT_QEMU_SESSION,
        )
        assertTrue(panel.claims.all { it.verdict == ClaimVerdict.NOT_PROVEN })
        assertTrue(panel.claims.all { it.evidence == "libvirt is not reachable" })
    }

    @Test
    fun plannedGuaranteesAreLabelledAsNotYetEnforced() {
        val panel = isolationPanel(
            report(emptySet(), emptySet(), planned = setOf(CompartmentGuarantee.MEDIATED_FILES)),
            CompartmentBackend.LIBVIRT_QEMU_SESSION,
        )
        val claim = panel.claims.first { it.guarantee == CompartmentGuarantee.MEDIATED_FILES }
        assertEquals(ClaimVerdict.NOT_PROVEN, claim.verdict)
        assertTrue(claim.evidence.startsWith("Planned"))
    }

    @Test
    fun everyResidualAuthorityHasPlainTextAndIsListed() {
        CompartmentResidualAuthority.entries.forEach { assertTrue(residualText(it).isNotBlank()) }
        val panel = isolationPanel(report(emptySet(), CompartmentResidualAuthority.entries.toSet()), CompartmentBackend.INTEGRATED_CONTAINER)
        assertEquals(CompartmentResidualAuthority.entries.size, panel.residual.size)
        assertTrue(panel.residual.none { it.planned })
    }

    @Test
    fun userLevelOperationsNeedNoPolkitAndPrivilegedOnesNeedAGrant() {
        var asked = emptyList<String>()
        val denying = DesktopAuthorizer { asked += it; false }
        assertEquals(Authorization.Allowed, denying.authorize(DesktopOperation.SNAPSHOT))
        assertTrue(asked.isEmpty())
        assertTrue(DesktopOperation.SYSTEM_VM.privileged)
        val unsupported = denying.authorize(DesktopOperation.SYSTEM_VM)
        assertTrue(unsupported is Authorization.Denied)
        assertTrue(asked.isEmpty()) // refused before any prompt
    }

    @Test
    fun theCapabilityListOffersOnlySupportedOperations() {
        val names = desktopCapabilities().operations.map { it.name }
        assertTrue("desktop-snapshot" in names)
        assertFalse("desktop-system-vm" in names)
        assertEquals(DESKTOP_API_VERSION, desktopCapabilities().apiVersion)
        assertEquals(DesktopOperation.SNAPSHOT, DesktopOperation.forCommand("desktop-snapshot 4"))
        assertNull(DesktopOperation.forCommand("desktop-nothing"))
    }

    @Test
    fun pkcheckIsAskedAboutThisProcessWithInteraction() {
        val command = pkcheckCommand("org.lavender.containers.system-vm", 42, 777)
        assertEquals("42,777", command[command.indexOf("--process") + 1])
        assertTrue("--allow-user-interaction" in command)
    }

    @Test
    fun processStartTimeSurvivesSpacesAndParenthesesInTheCommandName() {
        val fields = (3..52).joinToString(" ") { if (it == 22) "98765" else "0" }
        assertEquals(98765L, processStartTime("123 (my (odd) name) $fields"))
        assertNull(processStartTime("garbage"))
    }

    @Test
    fun stagedSpecsAreReadOnlyByPlainNameFromTheirDirectory() {
        val dir = Files.createTempDirectory("specs")
        Files.writeString(dir.resolve("box.json"), "{}")
        assertEquals("{}", readStagedSpec(dir, "box"))
        assertNull(readStagedSpec(dir, "../box"))
        assertNull(readStagedSpec(dir, "missing"))
        Files.createSymbolicLink(dir.resolve("link.json"), dir.resolve("box.json"))
        assertNull(readStagedSpec(dir, "link"))
    }

    @Test
    fun containerSpecValidationUsesTheSpecRules() {
        val ok = validateSpec("container", """{"name":"dev","image":"fedora:latest"}""") { error("not needed") }
        assertTrue(ok.ok)
        val bad = validateSpec("container", """{"name":"dev","image":"fedora latest"}""") { error("not needed") }
        assertFalse(bad.ok)
        assertNotNull(bad.problems.firstOrNull())
        assertFalse(validateSpec("other", "{}") { error("not needed") }.ok)
        assertFalse(validateSpec("container", "not json") { error("not needed") }.ok)
    }

    @Test
    fun exportedEntriesCarryTheirCompartmentAndOwnWindowClass() {
        val app = ExportedApp("dev", "org.gimp.gimp", "GIMP", "gimp")
        assertEquals("lavender-containers-dev-org.gimp.gimp.desktop", exportedDesktopFileName(app))
        val text = exportedDesktopEntry(app)
        assertTrue(text.contains("Exec=lavender-containers-launch dev org.gimp.gimp\n"))
        assertTrue(text.contains("StartupWMClass=org.gimp.gimp\n"))
        assertTrue(text.contains("X-Lavender-Compartment=dev\n"))
        assertTrue(exportedDesktopEntry(app.copy(icon = null)).contains("Icon=lavender-containers-app"))
    }

    @Test
    fun exportRejectsAnythingThatCouldInjectIntoTheEntry() {
        listOf(
            ExportedApp("dev", "a b", "X", null),
            ExportedApp("dev", "x", "X\nExec=evil", null),
            ExportedApp("dev", "x", "X", "/etc/passwd"),
            ExportedApp("Dev;", "x", "X", null),
        ).forEach {
            val failed = try { exportedDesktopEntry(it); false } catch (_: IllegalArgumentException) { true }
            assertTrue(failed)
        }
    }
}
