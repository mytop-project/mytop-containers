package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.CapabilityEvidence
import dev.droidtop.shared.containers.engine.CapabilityStatus
import dev.droidtop.shared.containers.engine.Compartment
import dev.droidtop.shared.containers.engine.CompartmentBackend
import dev.droidtop.shared.containers.engine.CompartmentEnterReply
import dev.droidtop.shared.containers.engine.CompartmentRuntime
import dev.droidtop.shared.containers.engine.DistroboxSpec
import dev.droidtop.shared.containers.engine.EvidenceBasis
import dev.droidtop.shared.containers.engine.HostCapability
import dev.droidtop.shared.containers.engine.HostCapabilityReport
import dev.droidtop.shared.containers.engine.ProviderStatus
import dev.droidtop.shared.containers.engine.ProvidersReply
import java.io.IOException
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class BoxHost(
    val files: Map<String, String?> = emptyMap(),
    val environment: Map<String, String> = mapOf("HOME" to "/home/mech", "XDG_RUNTIME_DIR" to "/run/user/1000"),
) : HostView {
    override fun exists(path: String) = path in files
    override fun readText(path: String) = files[path]
    override fun accessible(path: String, write: Boolean) = path in files
    override fun list(dir: String) = emptyList<String>()
    override fun env(name: String) = environment[name]
}

/** Answers provider commands by matching words in them, and records every call. */
private class FakeRun(val answers: List<Pair<(List<String>) -> Boolean, ProviderOutput>>) {
    val calls = mutableListOf<List<String>>()
    fun run(command: List<String>): ProviderOutput {
        calls += command
        return answers.firstOrNull { it.first(command) }?.second ?: throw IOException("unexpected ${command.joinToString(" ")}")
    }
}

class DistroboxProviderTest {
    private val boxId = "b".repeat(64)
    private val plainId = "c".repeat(64)
    private val withDistrobox = mapOf("/usr/bin/distrobox" to null, "/usr/bin/podman" to null)

    @Test
    fun findsDistroboxInTheSystemThenTheCurlInstallersFolder() {
        assertEquals("/usr/bin/distrobox", findDistrobox(BoxHost(withDistrobox)))
        assertEquals("/home/mech/.local/bin/distrobox", findDistrobox(BoxHost(mapOf("/home/mech/.local/bin/distrobox" to null))))
        assertNull(findDistrobox(BoxHost()))
    }

    @Test
    fun readsContainerManagerFromConfigInDistroboxsOrderAndTheEnvironmentLast() {
        assertEquals("docker", parseDistroboxContainerManager("container_manager=\"docker\"\n"))
        assertEquals("podman", parseDistroboxContainerManager("# container_manager=\"docker\"\ncontainer_manager='podman' # local\n"))
        assertNull(parseDistroboxContainerManager("container_image_default=\"fedora\"\n"))

        val host = BoxHost(
            withDistrobox + mapOf(
                "/usr/bin/docker" to null,
                "/etc/distrobox/distrobox.conf" to "container_manager=\"docker\"\n",
                "/home/mech/.config/distrobox/distrobox.conf" to "container_manager=\"podman\"\n",
            ),
        )
        assertEquals(DistroboxEngine("podman", "/home/mech/.config/distrobox/distrobox.conf"), distroboxEngine(host))

        val env = BoxHost(host.files, host.environment + ("DBX_CONTAINER_MANAGER" to "docker"))
        assertEquals(DistroboxEngine("docker", "DBX_CONTAINER_MANAGER"), distroboxEngine(env))
    }

    @Test
    fun autodetectPrefersPodmanThenDocker() {
        assertEquals("podman", distroboxEngine(BoxHost(withDistrobox + ("/usr/bin/docker" to null))).manager)
        assertEquals("docker", distroboxEngine(BoxHost(mapOf("/usr/bin/distrobox" to null, "/usr/bin/docker" to null))).manager)
        assertNull(distroboxEngine(BoxHost(mapOf("/usr/bin/distrobox" to null))).manager)
        assertEquals("podman", distroboxEngine(BoxHost(withDistrobox, mapOf("HOME" to "/home/mech", "DBX_CONTAINER_MANAGER" to "sudo podman"))).manager)
    }

    @Test
    fun parsesDistroboxVersionOutput() {
        assertEquals("1.8.1.2", parseDistroboxVersion("distrobox: 1.8.1.2\n"))
        assertEquals("1.7.0", parseDistroboxVersion("1.7.0"))
        assertNull(parseDistroboxVersion("usage: distrobox"))
    }

    @Test
    fun aDistroboxBoxIsEnteredWithDistroboxEvenWhenStopped() {
        val run = FakeRun(listOf({ c: List<String> -> "inspect" in c } to ProviderOutput(0, "exited|ai-host|distrobox\n")))
        val compartment = Compartment("ai-host", "ai-host", CompartmentRuntime(CompartmentBackend.INTEGRATED_CONTAINER, boxId))
        val reply = enterCommand(compartment, "/usr/bin/distrobox", run::run)
        assertEquals(CompartmentEnterReply.Command(listOf("/usr/bin/distrobox", "enter", "--name", "ai-host"), "distrobox"), reply)
        assertTrue(run.calls.single().containsAll(listOf("/usr/bin/podman", "--remote=false", "container", "inspect", "--", boxId)))
    }

    @Test
    fun anOrdinaryContainerGetsPodmanExecOnlyWhileRunning() {
        val compartment = Compartment("web", "web", CompartmentRuntime(CompartmentBackend.ROOTLESS_PODMAN, plainId))
        val running = FakeRun(listOf({ c: List<String> -> "inspect" in c } to ProviderOutput(0, "running|web|\n")))
        val reply = enterCommand(compartment, "/usr/bin/distrobox", running::run) as CompartmentEnterReply.Command
        assertEquals("podman", reply.via)
        assertEquals(listOf("/usr/bin/podman", "exec", "-it", "--", plainId) + PODMAN_SHELL, reply.argv)

        val stopped = FakeRun(listOf({ c: List<String> -> "inspect" in c } to ProviderOutput(0, "exited|web|\n")))
        assertTrue(enterCommand(compartment, "/usr/bin/distrobox", stopped::run) is CompartmentEnterReply.Unavailable)
    }

    @Test
    fun aDistroboxBoxWithoutDistroboxInstalledFallsBackToPodmanExec() {
        val run = FakeRun(listOf({ c: List<String> -> "inspect" in c } to ProviderOutput(0, "running|ai-host|distrobox\n")))
        val compartment = Compartment("ai-host", "ai-host", CompartmentRuntime(CompartmentBackend.INTEGRATED_CONTAINER, boxId))
        assertEquals("podman", (enterCommand(compartment, null, run::run) as CompartmentEnterReply.Command).via)
    }

    @Test
    fun aVmOrAMissingContainerHasNoTerminal() {
        val vm = Compartment("win", "Windows", CompartmentRuntime(CompartmentBackend.LIBVIRT_QEMU_SESSION, "0f8fad5b-d9cb-469f-a165-70867728950e"))
        assertTrue(enterCommand(vm, "/usr/bin/distrobox", FakeRun(emptyList())::run) is CompartmentEnterReply.Unavailable)
        val gone = FakeRun(listOf({ c: List<String> -> "inspect" in c } to ProviderOutput(125, "")))
        val box = Compartment("ai-host", "ai-host", CompartmentRuntime(CompartmentBackend.INTEGRATED_CONTAINER, boxId))
        assertTrue(enterCommand(box, "/usr/bin/distrobox", gone::run) is CompartmentEnterReply.Unavailable)
    }

    @Test
    fun aNameThatLooksLikeAnOptionIsNeverPassedToDistrobox() {
        val run = FakeRun(listOf({ c: List<String> -> "inspect" in c } to ProviderOutput(0, "running|--rm-home|distrobox\n")))
        val box = Compartment("odd", "odd", CompartmentRuntime(CompartmentBackend.INTEGRATED_CONTAINER, boxId))
        val reply = enterCommand(box, "/usr/bin/distrobox", run::run) as CompartmentEnterReply.Command
        assertEquals("podman", reply.via)
    }

    // Create

    private class LongRuns(val exit: Int = 0) {
        val calls = mutableListOf<List<String>>()
        fun run(command: List<String>, seconds: Long): Int {
            calls += command
            return if ("create" in command) exit else 0
        }
    }

    private class Wrapped(val fn: (List<String>) -> ProviderOutput, val calls: MutableList<List<String>>) {
        fun run(command: List<String>) = fn(command)
    }

    @Test
    fun createRunsDistroboxThenEnrollsTheBoxAsAnIntegratedContainer() {
        val query = createQueryWrapped()
        val long = LongRuns()
        var enrolled: Compartment? = null
        val reply = DistroboxProvisioner(
            "/usr/bin/distrobox", DistroboxEngine("podman", "autodetected"), query::run, long::run,
        ) { enrolled = it; null }.create(DistroboxSpec("dev", "registry.fedoraproject.org/fedora-toolbox:45"), "dev") { null }

        assertTrue(reply is IntegratedCreateReply.Created)
        assertEquals(
            listOf("/usr/bin/distrobox", "create", "--yes", "--no-entry", "--name", "dev", "--image", "registry.fedoraproject.org/fedora-toolbox:45"),
            long.calls.single(),
        )
        assertEquals(CompartmentBackend.INTEGRATED_CONTAINER, enrolled!!.runtime.backend)
        assertEquals(boxId, enrolled!!.runtime.instanceId)
        assertTrue("SHARED_HOME_DIRECTORY" in (reply as IntegratedCreateReply.Created).shares)
    }

    @Test
    fun aSeparateHomeIsPassedAndTheHomeIsNotCountedAsShared() {
        val long = LongRuns()
        val reply = DistroboxProvisioner(
            "/usr/bin/distrobox", DistroboxEngine("podman", "autodetected"), createQueryWrapped()::run, long::run,
        ) { null }.create(DistroboxSpec("dev", "fedora", home = "/home/mech/boxes/dev"), "dev") { null }
        assertEquals(listOf("--home", "/home/mech/boxes/dev"), long.calls.single().takeLast(2))
        assertFalse("SHARED_HOME_DIRECTORY" in (reply as IntegratedCreateReply.Created).shares)
    }

    @Test
    fun createIsRefusedWithoutDistroboxOrPodmanOrWithATakenNameOrAnUntrustedImage() {
        fun provision(distrobox: String?, engine: String?, query: Wrapped = createQueryWrapped(), image: String? = null) =
            DistroboxProvisioner(distrobox, DistroboxEngine(engine, "autodetected"), query::run, LongRuns()::run) { null }
                .create(DistroboxSpec("dev", "fedora"), "dev") { image }
        assertTrue(provision(null, "podman") is IntegratedCreateReply.Refused)
        assertTrue(provision("/usr/bin/distrobox", "docker") is IntegratedCreateReply.Refused)
        assertTrue(provision("/usr/bin/distrobox", "podman", image = "Image fedora: not signed") is IntegratedCreateReply.Refused)
        assertTrue(provision("/usr/bin/distrobox", "podman", createQueryWrapped(nameTaken = true)) is IntegratedCreateReply.Refused)
    }

    @Test
    fun aBoxThatFailsToEnrollOrIsNotLabelledIsRemovedAgain() {
        val long = LongRuns()
        val reply = DistroboxProvisioner(
            "/usr/bin/distrobox", DistroboxEngine("podman", "autodetected"), createQueryWrapped()::run, long::run,
        ) { "The list could not be saved." }.create(DistroboxSpec("dev", "fedora"), "dev") { null }
        assertTrue(reply is IntegratedCreateReply.Failed)
        assertEquals(listOf("/usr/bin/distrobox", "rm", "--force", "--yes", "dev"), long.calls.last())

        val unlabelled = LongRuns()
        val second = DistroboxProvisioner(
            "/usr/bin/distrobox", DistroboxEngine("podman", "autodetected"), createQueryWrapped(label = "")::run, unlabelled::run,
        ) { null }.create(DistroboxSpec("dev", "fedora"), "dev") { null }
        assertTrue(second is IntegratedCreateReply.Failed)
        assertEquals("rm", unlabelled.calls.last()[1])
    }

    @Test
    fun aFailedDistroboxCreateLeavesNothingEnrolled() {
        var enrolled = false
        val reply = DistroboxProvisioner(
            "/usr/bin/distrobox", DistroboxEngine("podman", "autodetected"), createQueryWrapped()::run, LongRuns(exit = 1)::run,
        ) { enrolled = true; null }.create(DistroboxSpec("dev", "fedora"), "dev") { null }
        assertTrue(reply is IntegratedCreateReply.Failed)
        assertFalse(enrolled)
    }

    @Test
    fun specRejectsOptionLikeNamesAndRelativeHomes() {
        for (bad in listOf("-rm", "--home", "", "a b", "x".repeat(65))) {
            assertTrue(runCatching { DistroboxSpec(bad, "fedora") }.isFailure)
        }
        assertTrue(runCatching { DistroboxSpec("dev", "fedora", home = "boxes/dev") }.isFailure)
        assertTrue(runCatching { DistroboxSpec("dev", "fedora", home = "/home/mech/../root") }.isFailure)
        assertTrue(runCatching { DistroboxSpec("dev", "--privileged") }.isFailure)
    }

    private fun createQueryWrapped(nameTaken: Boolean = false, label: String = "distrobox"): Wrapped {
        var first = true
        val calls = mutableListOf<List<String>>()
        return Wrapped({ command ->
            calls += command
            when {
                "{{.Id}}" in command && first -> {
                    first = false
                    if (nameTaken) ProviderOutput(0, "x\n") else ProviderOutput(125, "")
                }
                "{{.Id}}" in command -> ProviderOutput(0, boxId + "\n")
                BOX_FACTS_FORMAT in command -> ProviderOutput(0, "exited|dev|$label\n")
                else -> throw IOException("unexpected")
            }
        }, calls)
    }

    // Delete

    @Test
    fun aDistroboxBoxIsDeletedWithDistroboxWhichAlsoRemovesItsExports() {
        val calls = mutableListOf<List<String>>()
        val run = { command: List<String> ->
            calls += command
            when {
                BOX_FACTS_FORMAT in command -> ProviderOutput(0, "exited|ai-host|distrobox\n")
                "inspect" in command -> ProviderOutput(0, "exited\n")
                "rm" in command -> ProviderOutput(0, "")
                else -> throw IOException("unexpected")
            }
        }
        val reply = ContainerDeleter(run, "/usr/bin/distrobox") { null }.delete("ai-host", boxId)
        assertTrue(reply is ContainerDeleteReply.Deleted)
        assertEquals(listOf("/usr/bin/distrobox", "rm", "--yes", "ai-host"), calls.last())
        assertFalse(calls.flatten().contains("--force"))
        assertEquals(2, (reply as ContainerDeleteReply.Deleted).notes.size)
    }

    @Test
    fun anOrdinaryContainerIsStillDeletedWithPodman() {
        val calls = mutableListOf<List<String>>()
        val run = { command: List<String> ->
            calls += command
            when {
                BOX_FACTS_FORMAT in command -> ProviderOutput(0, "exited|web|\n")
                "inspect" in command -> ProviderOutput(0, "exited\n")
                "rm" in command -> ProviderOutput(0, "")
                else -> throw IOException("unexpected")
            }
        }
        ContainerDeleter(run, "/usr/bin/distrobox") { null }.delete("web", plainId)
        assertEquals(listOf("rm", "--", plainId), calls.last().takeLast(3))
    }

    // Providers

    private val libvirtReady = HostCapabilityReport(
        listOf(
            CapabilityEvidence(HostCapability.LIBVIRT_SESSION, CapabilityStatus.AVAILABLE, EvidenceBasis.OBSERVED, "qemu:///session socket exists"),
            CapabilityEvidence(HostCapability.QEMU_SYSTEM, CapabilityStatus.AVAILABLE, EvidenceBasis.OBSERVED, "Found /usr/bin/qemu-kvm"),
            CapabilityEvidence(HostCapability.KVM_DEVICE, CapabilityStatus.AVAILABLE, EvidenceBasis.OBSERVED, "/dev/kvm opens"),
        ),
    )

    private fun providerRun(boxes: String = boxId + "\n", versionExit: Int = 0) = { command: List<String> ->
        when {
            "label=manager=distrobox" in command -> ProviderOutput(0, boxes)
            command.getOrNull(1) == "version" -> ProviderOutput(versionExit, "distrobox: 1.8.1.2\n")
            "{{.Client.Version}}" in command -> ProviderOutput(0, "5.7.0\n")
            else -> throw IOException("unexpected ${command.joinToString(" ")}")
        }
    }

    @Test
    fun missingVmToolsDoNotMakeEitherLibvirtProviderReady() {
        val incomplete = libvirtReady.copy(tools = listOf(
            dev.droidtop.shared.containers.engine.HostToolEvidence("QEMU_IMG", CapabilityStatus.UNAVAILABLE, "No qemu-img"),
        ))
        var systemProbed = false
        val list = providersReport(BoxHost(withDistrobox), incomplete, emptyList(), providerRun(), systemProbe = {
            systemProbed = true
            dev.droidtop.shared.containers.engine.LibvirtCapabilityReply.Unavailable("not expected")
        })
        assertEquals(ProviderStatus.NOT_INSTALLED, list.single { it.id == "libvirt-session" }.status)
        assertEquals(ProviderStatus.NOT_INSTALLED, list.single { it.id == "libvirt-system" }.status)
        assertEquals(false, systemProbed)
        val unknown = incomplete.copy(tools = listOf(
            dev.droidtop.shared.containers.engine.HostToolEvidence("LIBVIRT_PYTHON", CapabilityStatus.UNKNOWN, "Probe failed"),
        ))
        assertEquals(ProviderStatus.UNREACHABLE, libvirtSessionRecord(BoxHost(withDistrobox), unknown, 0).status)
    }

    @Test
    fun providersAreListedAlphabeticallyWithNoneMarkedAsDefault() {
        val inventory = listOf(
            Compartment("ai-host", "ai-host", CompartmentRuntime(CompartmentBackend.INTEGRATED_CONTAINER, boxId)),
            Compartment("web", "web", CompartmentRuntime(CompartmentBackend.ROOTLESS_PODMAN, plainId)),
        )
        val list = providersReport(BoxHost(withDistrobox), libvirtReady, inventory, providerRun())
        assertEquals(listOf("Distrobox", "libvirt (session)", "libvirt (system)", "Podman (system)", "Podman (you)"), list.map { it.name })
        val distrobox = list.single { it.id == "distrobox" }
        assertEquals(ProviderStatus.AVAILABLE, distrobox.status)
        assertEquals("1.8.1.2", distrobox.version)
        assertEquals("podman", distrobox.backing)
        assertEquals("Integrated", distrobox.isolation)
        assertEquals(1, distrobox.environments)
        assertEquals(1, list.single { it.id == "podman-user" }.environments)
        assertEquals(ProviderStatus.UNSUPPORTED_HERE, list.single { it.id == "libvirt-system" }.status)
        // A refusal by libvirt's own authorization is reported as such, in libvirt's words.
        val probed = providersReport(BoxHost(withDistrobox), libvirtReady, inventory, providerRun(), systemProbe = {
            dev.droidtop.shared.containers.engine.LibvirtCapabilityReply.Unavailable("Authorization failed")
        })
        assertEquals(ProviderStatus.UNREACHABLE, probed.single { it.id == "libvirt-system" }.status)
        assertEquals("Authorization failed", probed.single { it.id == "libvirt-system" }.reason)
        // When libvirt lets the user open the system connection, it is available, and counts only system VMs.
        val open = providersReport(BoxHost(withDistrobox), libvirtReady, inventory, providerRun(), systemProbe = {
            dev.droidtop.shared.containers.engine.LibvirtCapabilityReply.Report(
                dev.droidtop.shared.containers.engine.LibvirtCapabilityReport(
                    dev.droidtop.shared.containers.engine.LibvirtConnection.SYSTEM, "x86_64", null, emptyList(),
                ),
            )
        })
        val system = open.single { it.id == "libvirt-system" }
        assertEquals(ProviderStatus.AVAILABLE, system.status)
        assertEquals(null, system.reason)
        // A session report must never be taken as the system connection's answer.
        val wrong = providersReport(BoxHost(withDistrobox), libvirtReady, inventory, providerRun(), systemProbe = {
            dev.droidtop.shared.containers.engine.LibvirtCapabilityReply.Report(
                dev.droidtop.shared.containers.engine.LibvirtCapabilityReport(
                    dev.droidtop.shared.containers.engine.LibvirtConnection.SESSION, "x86_64", null, emptyList(),
                ),
            )
        })
        assertEquals(ProviderStatus.UNREACHABLE, wrong.single { it.id == "libvirt-system" }.status)
        assertTrue("KVM acceleration" in list.single { it.id == "libvirt-session" }.capabilities)
    }

    @Test
    fun distroboxNotInstalledSaysHowToInstallItAndOnBazziteUsesRpmOstree() {
        val dnf = distroboxRecord(BoxHost(mapOf("/usr/bin/podman" to null)), providerRun(), "/usr/bin/podman", emptySet(), 0)
        assertEquals(ProviderStatus.NOT_INSTALLED, dnf.status)
        assertEquals("sudo dnf install distrobox", dnf.setup)
        val ostree = distroboxRecord(BoxHost(mapOf("/run/ostree-booted" to null)), providerRun(), null, null, 0)
        assertTrue(ostree.setup!!.startsWith("rpm-ostree install distrobox"))
    }

    @Test
    fun distroboxOnDockerIsUnsupportedHereWithTheReason() {
        val host = BoxHost(mapOf("/usr/bin/distrobox" to null, "/usr/bin/docker" to null))
        val record = distroboxRecord(host, providerRun(), null, null, 0)
        assertEquals(ProviderStatus.UNSUPPORTED_HERE, record.status)
        assertEquals("docker", record.backing)
        assertTrue(record.reason!!.contains("rootless Podman"))
    }

    @Test
    fun distroboxThatDoesNotAnswerIsUnreachable() {
        val record = distroboxRecord(BoxHost(withDistrobox), providerRun(versionExit = 1), "/usr/bin/podman", emptySet(), 0)
        assertEquals(ProviderStatus.UNREACHABLE, record.status)
    }

    @Test
    fun theReplySerializesWithItsTypeName() {
        val json = Json { encodeDefaults = true }
        val text = json.encodeToString(ProvidersReply.serializer(), ProvidersReply.Report(providersReport(BoxHost(withDistrobox), libvirtReady, emptyList(), providerRun())))
        assertTrue(text.startsWith("{\"type\":\"report\""))
        assertTrue(text.contains("\"status\":\"AVAILABLE\""))
        val back = json.decodeFromString(ProvidersReply.serializer(), text) as ProvidersReply.Report
        assertEquals(5, back.providers.size)
    }
}
