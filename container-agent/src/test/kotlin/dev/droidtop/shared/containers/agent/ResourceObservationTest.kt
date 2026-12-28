package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.ResourceObservationAuthority
import dev.droidtop.shared.containers.engine.ResourceObservationReport
import dev.droidtop.shared.containers.engine.ResourceObservationScope
import dev.droidtop.shared.containers.engine.ResourceReading
import dev.droidtop.shared.containers.engine.ResourceReadingReason
import dev.droidtop.shared.containers.engine.ResourceReadingState
import dev.droidtop.shared.containers.engine.ResourceWorkloadKind
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ResourceObservationTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun fixture(directory: Path, current: () -> Boolean = { true }) = CurrentCgroup.Bound(object : CgroupCounterReader {
        override fun stillCurrent() = current()
        override fun read(counter: CgroupCounter): ResourceReading<String> = try {
            ResourceReading.observed(Files.readString(directory.resolve(counter.filename)))
        } catch (_: NoSuchFileException) {
            ResourceReading.unsupported(ResourceReadingReason.COUNTER_NOT_EXPOSED)
        } catch (_: IOException) {
            ResourceReading.unavailable(ResourceReadingReason.COUNTER_UNREADABLE)
        }
    })

    @Test fun disposableFilesPreserveActualZeroAndAbsentFieldsWithoutChangingThem() {
        val directory = temporary.newFolder().toPath()
        val files = mapOf(
            "cpu.stat" to "usage_usec 123\nuser_usec 23\nnr_throttled 0\nnew_kernel_key 9\n",
            "memory.events" to "low 0\nhigh 2\noom_kill 0\n",
            "memory.current" to "0\n",
            "cpu.pressure" to "some avg10=1.25 avg60=0.10 avg300=0.00 total=123\n",
            "memory.pressure" to "some avg10=0.00 avg60=0.00 avg300=0.00 total=0\nfull avg10=2.0 avg60=1.0 avg300=0.5 total=7\n",
        )
        files.forEach { (name, value) -> Files.writeString(directory.resolve(name), value) }
        val result = collectResourceObservations(fixture(directory))
        assertEquals(ResourceObservationScope.CURRENT_DAEMON_CGROUP_AGGREGATE, result.scope)
        assertEquals(ResourceObservationAuthority.READ_ONLY, result.authority)
        assertEquals(123L, result.cpu.value?.usageUsec)
        assertEquals(0L, result.cpu.value?.throttledPeriods)
        assertNull(result.cpu.value?.systemUsec)
        assertEquals(0L, result.memoryEvents.value?.low)
        assertEquals(2L, result.memoryEvents.value?.high)
        assertNull(result.memoryEvents.value?.oom)
        assertEquals(0L, result.memoryCurrentBytes.value)
        assertEquals(1.25, checkNotNull(result.cpuPressure.value?.some?.avg10), 0.0)
        assertNull(result.cpuPressure.value?.full)
        assertEquals(7L, result.memoryPressure.value?.full?.totalUsec)
        assertEquals(ResourceReadingState.UNSUPPORTED, result.ioPressure.state)
        assertEquals(ResourceReadingReason.COUNTER_NOT_EXPOSED, result.ioPressure.reason)
        assertNull(result.ioPressure.value)
        for ((name, value) in files) assertEquals(value, Files.readString(directory.resolve(name)))
        assertTrue(result.workloadScopes.all { it.state == ResourceReadingState.UNAVAILABLE })
        assertEquals(ResourceReadingReason.SYSTEM_AUTHORITY_REQUIRED,
            result.workloadScopes.single { it.kind == ResourceWorkloadKind.SYSTEM_SERVICE }.reason)
    }

    @Test fun malformedOrOverflowedRecognizedCountersAreNotReported() {
        assertNull(parseCpuAccounting("usage_usec -1"))
        assertNull(parseCpuAccounting("usage_usec 18446744073709551615"))
        assertNull(parseCpuAccounting("usage_usec 21\nusage_usec 22"))
        assertNull(parseCpuAccounting("user_usec 10"))
        assertNull(parseMemoryEvents("oom abc"))
        assertNull(parseMemoryEvents("low 0 extra"))
        assertNull(parseMemoryEvents("unknown 1"))
        assertNull(parsePressureAccounting("some avg10=NaN avg60=0 avg300=1 total=0"))
        assertNull(parsePressureAccounting("full avg10=1 avg60=101 avg300=1 total=0"))
        assertNull(parsePressureAccounting("some avg10=1 avg10=2 avg60=0 avg300=0 total=0"))
        assertNull(parsePressureAccounting("some avg10=1 avg60=0 avg300=0 total=-1"))
        assertNull(parsePressureAccounting("some avg10=1 avg60=0 avg300=0"))
    }

    @Test fun aMembershipChangeDiscardsTheWholeBatch() {
        val directory = temporary.newFolder().toPath()
        Files.writeString(directory.resolve("cpu.stat"), "usage_usec 123")
        var checks = 0
        val result = collectResourceObservations(fixture(directory) { ++checks == 1 })
        for (reading in listOf(result.cpu, result.memoryEvents, result.memoryCurrentBytes, result.cpuPressure, result.memoryPressure, result.ioPressure)) {
            assertEquals(ResourceReadingState.UNAVAILABLE, reading.state)
            assertEquals(ResourceReadingReason.MEMBERSHIP_CHANGED, reading.reason)
            assertNull(reading.value)
        }
    }

    @Test fun unsupportedAndInaccessibleScopesRemainDistinct() {
        val absent = collectResourceObservations(CurrentCgroup.Missing(ResourceReadingReason.CGROUP_V2_NOT_MOUNTED, true))
        assertEquals(ResourceReadingState.UNSUPPORTED, absent.cpu.state)
        val hidden = collectResourceObservations(CurrentCgroup.Missing(ResourceReadingReason.CURRENT_CGROUP_NOT_VISIBLE))
        assertEquals(ResourceReadingState.UNAVAILABLE, hidden.cpu.state)
        assertNull(hidden.cpu.value)
    }

    @Test fun untrustedPathsAreNotNeededToCollectTheProcessCgroup() {
        val actual = collectResourceObservations(observeCurrentCgroup())
        assertEquals(ResourceObservationAuthority.READ_ONLY, actual.authority)
        assertEquals(ResourceObservationScope.CURRENT_DAEMON_CGROUP_AGGREGATE, actual.scope)
        assertTrue(actual.workloadScopes.none { it.state == ResourceReadingState.OBSERVED })
        assertFalse(actual.workloadScopes.isEmpty())
        if (actual.cpu.state == ResourceReadingState.OBSERVED) {
            assertTrue(checkNotNull(actual.cpu.value).usageUsec >= 0)
        } else {
            assertNull(actual.cpu.value)
        }
        val json = Json { encodeDefaults = true }
        val body = json.encodeToString(ResourceObservationReport.serializer(), actual)
        assertEquals(actual, json.decodeFromString(ResourceObservationReport.serializer(), body))
        assertFalse(body.contains("/sys/fs/cgroup"))
    }
}
