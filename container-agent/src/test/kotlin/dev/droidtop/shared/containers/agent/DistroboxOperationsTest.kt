package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.Compartment
import dev.droidtop.shared.containers.engine.CompartmentBackend
import dev.droidtop.shared.containers.engine.CompartmentRuntime
import dev.droidtop.shared.containers.engine.CompartmentDistroboxReply
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class DistroboxOperationsTest {
    private val id = "b".repeat(64)
    private val box = Compartment("box", "Display name", CompartmentRuntime(CompartmentBackend.INTEGRATED_CONTAINER, id))
    private val engine = DistroboxEngine("podman", "autodetected")
    private val calls = mutableListOf<List<String>>()
    private var provider = "distrobox"
    private var namedId = id
    private var answer = ProviderOutput(0, "")
    private var appExists = true
    private val files = mutableMapOf(
        "/home/mech/.local/share/applications/real-box-org.music.desktop" to "Exec=/usr/bin/distrobox-enter -n real-box -- music",
        "/home/mech/.local/share/applications/real-box-other-bad.desktop" to "Exec=distrobox-enter -n real-box-other -- bad",
    )
    private val host = object : HostView {
        override fun exists(path: String) = path in files
        override fun readText(path: String) = files[path]
        override fun accessible(path: String, write: Boolean) = path in files
        override fun list(dir: String) = emptyList<String>()
        override fun env(name: String) = if (name == "HOME") "/home/mech" else null
    }
    private fun run(argv: List<String>): ProviderOutput {
        calls += argv
        return when {
            BOX_FACTS_FORMAT in argv -> ProviderOutput(0, "running|real-box|$provider")
            "{{.Id}}" in argv -> ProviderOutput(0, namedId)
            "test" in argv -> ProviderOutput(if (appExists) 0 else 1, "")
            else -> answer
        }
    }
    private fun op(operation: String, app: String? = null, selection: String = id, selected: Compartment = box, configured: DistroboxEngine = engine) =
        distroboxOperation(selected, selection, operation, app, "/usr/bin/distrobox", configured, host, ::run)

    @Test fun upgradeHandsOffExactNativeBoxAndNeverClaimsCompletion() {
        val reply = op("upgrade") as CompartmentDistroboxReply.Command
        assertEquals(listOf("/usr/bin/distrobox", "upgrade", "real-box"), reply.argv)
        assertEquals(2, calls.size)
    }

    @Test fun wrongProviderOrStaleIdentityNeverRunsNativeCommand() {
        assertTrue(op("upgrade", selection = "a".repeat(64)) is CompartmentDistroboxReply.Unavailable)
        assertTrue(op("upgrade", configured = DistroboxEngine("docker", "config")) is CompartmentDistroboxReply.Unavailable)
        assertTrue(op("upgrade", configured = DistroboxEngine("podman", "config", false)) is CompartmentDistroboxReply.Unavailable)
        assertTrue(calls.isEmpty())
        provider = "not-distrobox"
        assertTrue(op("upgrade") is CompartmentDistroboxReply.Unavailable)
        assertEquals(1, calls.size)
        provider = "distrobox"
        namedId = "a".repeat(64)
        assertTrue(op("list-apps") is CompartmentDistroboxReply.Unavailable)
        assertEquals(3, calls.size)
    }

    @Test fun listOnlyShowsExactNativeExportedDesktopIdentities() {
        answer = ProviderOutput(0, "Music Player         | /run/host/home/mech/.local/share/applications/real-box-org.music.desktop\nOther | /run/host/home/mech/.local/share/applications/real-box-other-bad.desktop\n")
        val reply = op("list-apps") as CompartmentDistroboxReply.Apps
        assertEquals("org.music.desktop", reply.apps.single().desktopId)
        assertEquals("Music Player", reply.apps.single().name)
        assertEquals(listOf("/usr/bin/distrobox", "enter", "--no-tty", "--name", "real-box", "--", "distrobox-export", "--list-apps"), calls.last())
    }

    @Test fun exportAndUnexportUseExactGuestDesktopFileAndReportFailure() {
        val path = "/usr/share/applications/org.music.desktop"
        assertTrue(op("export-app", path) is CompartmentDistroboxReply.Completed)
        assertEquals(listOf("--app", path), calls.last().takeLast(2))
        answer = ProviderOutput(7, "")
        assertTrue(op("unexport-app", path) is CompartmentDistroboxReply.Unavailable)
        assertEquals(listOf("--app", path, "--delete"), calls.last().takeLast(3))
        val count = calls.size
        for (bad in listOf("music", "--all", "/tmp/../evil.desktop", "/tmp/evil;exec.desktop")) {
            assertTrue(op("export-app", bad) is CompartmentDistroboxReply.Unavailable)
        }
        assertEquals(count, calls.size)
    }

    @Test fun unexportDoesNotRemoveIndependentHostLauncher() {
        files["/home/mech/.local/share/applications/org.music.desktop"] = "Exec=host-music"
        assertTrue(op("unexport-app", "/usr/share/applications/org.music.desktop") is CompartmentDistroboxReply.Unavailable)
        assertEquals(2, calls.size)
    }

    @Test fun missingExactGuestFileNeverFallsBackToFuzzyExport() {
        appExists = false
        assertTrue(op("export-app", "/usr/share/applications/org.music.desktop") is CompartmentDistroboxReply.Unavailable)
        assertTrue(calls.none { "distrobox-export" in it })
    }

    @Test fun providerExceptionDoesNotClaimSuccess() {
        val reply = distroboxOperation(box, id, "list-apps", null, "/usr/bin/distrobox", engine, host) { argv ->
            if ("distrobox-export" in argv) throw IOException("timeout")
            run(argv)
        }
        assertTrue(reply is CompartmentDistroboxReply.Unavailable)
    }
}
