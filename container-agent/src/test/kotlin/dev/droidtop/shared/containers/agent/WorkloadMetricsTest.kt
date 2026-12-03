package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.Compartment
import dev.droidtop.shared.containers.engine.CompartmentBackend
import dev.droidtop.shared.containers.engine.CompartmentRuntime
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkloadMetricsTest {
    private val a = "a".repeat(64)
    private val b = "b".repeat(64)
    private val vmId = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"
    private val ctr = Compartment("ctr", "ctr", CompartmentRuntime(CompartmentBackend.ROOTLESS_PODMAN, a))
    private val box = Compartment("box", "box", CompartmentRuntime(CompartmentBackend.INTEGRATED_CONTAINER, b))
    private val vm = Compartment("vm", "vm", CompartmentRuntime(CompartmentBackend.LIBVIRT_QEMU_SESSION, vmId))
    private val all = listOf(ctr, box, vm)

    @Test
    fun percentagesAndSizesParseLeniently() {
        assertEquals(12.5, parsePercent("12.5%")!!, 0.0)
        assertEquals(0.0, parsePercent("0.00%")!!, 0.0)
        assertNull(parsePercent("--"))
        assertNull(parsePercent(null))
        assertNull(parsePercent("-3%"))
        assertEquals(1_200_000L, parseUsedBytes("1.2MB / 8GB"))
        assertEquals(1_048_576L, parseUsedBytes("1MiB / 2GiB"))
        assertEquals(512L, parseUsedBytes("512"))
        assertEquals(2_000_000_000L, parseUsedBytes("2gb"))
        assertNull(parseUsedBytes("lots"))
        assertNull(parseUsedBytes("12 parsecs / 1"))
        assertNull(parseUsedBytes(null))
    }

    @Test
    fun podmanStatsMatchEnrolledContainersByIdPrefixOnly() {
        val json = """[
          {"id":"${a.take(12)}","name":"c","cpu_percent":"3.50%","mem_usage":"10MB / 8GB","pids":"4"},
          {"id":"${b}","cpu_percent":"0.00%","mem_usage":"1.5GiB / 8GiB","pids":"--"},
          {"id":"cccccccccccc","cpu_percent":"1%"},
          {"id":"short"},
          {"name":"noid"},
          7
        ]"""
        val readings = parsePodmanStats(json, all).associateBy { it.compartmentId }
        assertEquals(setOf("ctr", "box"), readings.keys)
        assertEquals(3.5, readings.getValue("ctr").cpuPercent!!, 0.0)
        assertEquals(10_000_000L, readings.getValue("ctr").memoryBytes)
        assertEquals(4, readings.getValue("ctr").pids)
        assertEquals(1_610_612_736L, readings.getValue("box").memoryBytes)
        assertNull(readings.getValue("box").pids)
        assertThrows(IllegalArgumentException::class.java) { parsePodmanStats("{}", all) }
    }

    @Test
    fun vmStatsRequireAnEnrolledUuidAndValidNumbers() {
        val out = "$vmId 5000000000 2097152\nother 1 1\n$vmId x 1\n$vmId 1\n"
        val readings = parseLibvirtStats(out, all)
        assertEquals(2, readings.size)
        assertEquals(5_000_000_000L, readings[0].cpuTimeNs)
        assertEquals(2_147_483_648L, readings[0].memoryBytes)
        assertNull(readings[1].cpuTimeNs)
        assertNull(readings[0].cpuPercent)
    }

    @Test
    fun eventsKeepOnlyContainerEventsOfEnrolledContainers() {
        val out = """
            {"ID":"$a","Type":"container","Status":"start","time":1700000001}
            {"ID":"$b","Type":"container","Status":"die","time":1700000002}
            {"ID":"$a","Type":"image","Status":"pull","time":1700000003}
            {"ID":"${"c".repeat(64)}","Type":"container","Status":"start","time":1700000004}
            {"ID":"$a","Type":"container","Status":"bad status!","time":5}
            not json
        """.trimIndent()
        val events = parsePodmanEvents(out, all)
        assertEquals(listOf("ctr" to "start", "box" to "die"), events.map { it.compartmentId to it.status })
        assertEquals(1700000001L, events.first().epochSeconds)
    }

    private fun observer(vararg replies: Pair<String, ProviderOutput>) = WorkloadObserver { command ->
        replies.firstOrNull { (key, _) -> command.any { it.contains(key) } }?.second ?: throw IOException("unexpected command")
    }

    @Test
    fun metricsCombineBothProvidersAndNameWhatProducedNothing() {
        val statsJson = """[{"id":"${a.take(12)}","cpu_percent":"1%","mem_usage":"1MB / 1GB","pids":"2"}]"""
        val reply = observer("--no-stream" to ProviderOutput(0, statsJson), "libvirt" to ProviderOutput(0, "$vmId 10 1024\n")).metrics(all) as MetricsReply.Metrics
        assertEquals(listOf("ctr", "vm"), reply.readings.map { it.compartmentId })
        // The integrated container stopped, so it has no reading and is not shown as idle.
        assertEquals(listOf("box"), reply.unavailable)
    }

    @Test
    fun aFailingProviderMarksItsWorkloadsUnavailableAndSparesTheOther() {
        val reply = observer("--no-stream" to ProviderOutput(125, ""), "libvirt" to ProviderOutput(0, "$vmId 10 1024")).metrics(all) as MetricsReply.Metrics
        assertEquals(listOf("vm"), reply.readings.map { it.compartmentId })
        assertEquals(listOf("box", "ctr"), reply.unavailable)
        val none = WorkloadObserver { throw IOException("down") }.metrics(all) as MetricsReply.Metrics
        assertTrue(none.readings.isEmpty())
        assertEquals(listOf("box", "ctr", "vm"), none.unavailable)
    }

    @Test
    fun garbledStatsOutputIsUnavailableNotACrash() {
        val reply = observer("--no-stream" to ProviderOutput(0, "garbage")).metrics(listOf(ctr)) as MetricsReply.Metrics
        assertEquals(listOf("ctr"), reply.unavailable)
    }

    @Test
    fun eventsAreBoundedAndSayWhatTheyDoNotCover() {
        val reply = observer("events" to ProviderOutput(0, """{"ID":"$a","Type":"container","Status":"start","time":1}""")).events(all, 60) as MetricsReply.Events
        assertEquals(1, reply.events.size)
        assertTrue(reply.notes.single().contains("VM lifecycle"))
        assertThrows(IllegalArgumentException::class.java) { observer().events(all, 0) }
        assertThrows(IllegalArgumentException::class.java) { observer().events(all, 100_000) }
        assertTrue(observer("events" to ProviderOutput(1, "")).events(all, 60) is MetricsReply.Failed)
        assertTrue(WorkloadObserver { throw IOException("no podman") }.events(all, 60) is MetricsReply.Failed)
    }
}
