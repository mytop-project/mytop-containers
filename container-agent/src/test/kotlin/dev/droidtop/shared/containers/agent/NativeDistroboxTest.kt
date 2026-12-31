package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.Compartment
import dev.droidtop.shared.containers.engine.CompartmentBackend
import dev.droidtop.shared.containers.engine.CompartmentDistroboxReply
import dev.droidtop.shared.containers.engine.CompartmentEnterReply
import dev.droidtop.shared.containers.engine.DistroboxSpec
import dev.droidtop.shared.containers.engine.ProviderStatus
import java.util.UUID
import org.junit.Assume.assumeTrue
import org.junit.Test

/** A fresh hosted runner only. Never enter, upgrade or remove a pre-existing box. */
class NativeDistroboxTest {
    @Test
    fun lifecycle() {
        assumeTrue(System.getenv("RAINBOW_NATIVE_BOX") == "1" && System.getenv("RUNNER_ENVIRONMENT") == "github-hosted")
        val name = "rainbow-" + UUID.randomUUID()
        val tool = checkNotNull(findDistrobox(RealHost))
        val engine = distroboxEngine(RealHost)
        fun query(cmd: List<String>) = runProvider(cmd, seconds = 120)
        val before = checkNotNull(distroboxContainerIds(::query))
        check(before.isEmpty())
        val record = distroboxRecord(RealHost, ::query, "/usr/bin/podman", before, 0)
        check(record.status == ProviderStatus.AVAILABLE) { record.toString() }
        lateinit var box: Compartment
        val created = DistroboxProvisioner(tool, engine, ::query, ::runQuietly) { box = it; null }
            .create(DistroboxSpec(name, "quay.io/toolbx/ubuntu-toolbox:24.04"), name) { null }
        check(created is IntegratedCreateReply.Created) { created.toString() }
        val id = created.containerId
        check(id in checkNotNull(distroboxContainerIds(::query)))
        val row = discoverWorkloads(CompartmentBackend.ROOTLESS_PODMAN, emptyList()).workloads.single { it.instanceId == id }
        check(row.name == name && row.manager == "distrobox")
        val enter = enterCommand(box, tool, ::query) as CompartmentEnterReply.Command
        check(enter.via == "distrobox")
        val path = "/tmp/$name.desktop"
        val desktop = "[Desktop Entry]\nName=Rainbow Test\nType=Application\nExec=/usr/bin/true\n"
        check(runQuietly(enter.argv + listOf("--no-tty", "--", "true"), 600) == 0)
        check(runProvider(localPodmanCommand(listOf("exec", "-i", id, "sh", "-c", "cat > $path")).command(), desktop).exitCode == 0)
        fun action(op: String, file: String? = null) = distroboxOperation(box, id, op, file, tool, engine, RealHost, ::query)
        fun exported() = (action("list-apps") as CompartmentDistroboxReply.Apps).apps.any { it.desktopId == "$name.desktop" }
        check(action("export-app", path) is CompartmentDistroboxReply.Completed)
        check(exported())
        check(action("unexport-app", path) is CompartmentDistroboxReply.Completed)
        check(!exported())
        val upgrade = action("upgrade") as CompartmentDistroboxReply.Command
        check(runQuietly(upgrade.argv, 900) == 0)
        val deletion = ContainerDeleter(::query, tool) { null }
        check(deletion.delete(name, id) is ContainerDeleteReply.Refused)
        check(query(localPodmanCommand(listOf("stop", "--", id)).command()).exitCode == 0)
        check(deletion.delete(name, id) is ContainerDeleteReply.Deleted)
        check(distroboxContainerIds(::query) == before)
    }
}
