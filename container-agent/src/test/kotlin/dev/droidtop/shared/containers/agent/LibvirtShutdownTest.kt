package dev.droidtop.shared.containers.agent

import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LibvirtShutdownTest {
    @Test
    fun shutdownRequiresObservedShutoffOfTheEnrolledVm() {
        assertShutdown("shutoff", 0)
        assertShutdown("ignores-request", LibvirtQemuSession.SHUTDOWN_UNCONFIRMED_EXIT)
        assertShutdown("crash", LibvirtQemuSession.SHUTDOWN_CRASHED_EXIT)
        assertShutdown("disappears", EXECUTION_CHANGED_EXIT)
        assertShutdown("replacement", EXECUTION_CHANGED_EXIT)
    }

    private fun assertShutdown(scenario: String, expectedExit: Int) {
        val process = ProcessBuilder("/usr/bin/python3", "-I", "-c", fixture, scenario, LibvirtQemuSession.LIFECYCLE)
            .redirectErrorStream(true).start()
        try {
            assertTrue("Shutdown fixture did not exit for $scenario", process.waitFor(5, TimeUnit.SECONDS))
            val output = process.inputStream.bufferedReader().use { it.readText() }
            assertEquals("$scenario: $output", expectedExit, process.exitValue())
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    private val fixture = """
        import sys
        import time
        from types import SimpleNamespace

        scenario, helper = sys.argv[1:]
        uuid = '11111111-2222-3333-4444-555555555555'
        stop_requested = False
        elapsed = 0

        class LibvirtError(Exception):
            def get_error_code(self):
                return 99

        def advance(interval):
            global elapsed
            elapsed += interval

        class Domain:
            def UUIDString(self):
                return uuid

            def isActive(self):
                return not (stop_requested and scenario == 'shutoff' and elapsed >= 0.25)

            def ID(self):
                return 8 if stop_requested and scenario == 'replacement' else 7

            def state(self):
                if not self.isActive():
                    return (5, 0)
                if stop_requested and scenario == 'crash':
                    return (6, 0)
                return (1, 0)

            def shutdown(self):
                global stop_requested
                assert not stop_requested
                stop_requested = True

        class Connection:
            def getType(self):
                return 'QEMU'

            def getURI(self):
                return 'qemu:///session'

            def lookupByUUIDString(self, target):
                assert target == uuid
                if stop_requested and scenario == 'disappears':
                    raise LibvirtError()
                return Domain()

            def close(self):
                assert stop_requested

        def open_session(uri):
            assert uri == 'qemu:///session'
            return Connection()

        time.monotonic = lambda: elapsed
        time.sleep = advance
        names = ('NOSTATE', 'RUNNING', 'BLOCKED', 'PAUSED', 'SHUTDOWN', 'SHUTOFF', 'CRASHED', 'PMSUSPENDED')
        libvirt = SimpleNamespace(**{'VIR_DOMAIN_' + name: i for i, name in enumerate(names)})
        libvirt.VIR_ERR_NO_DOMAIN = 99
        libvirt.libvirtError = LibvirtError
        libvirt.open = open_session
        sys.modules['libvirt'] = libvirt
        sys.argv = ['helper', 'stop', uuid, 'false', 'false', '7']
        exec(helper)
    """.trimIndent()
}
