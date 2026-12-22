package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.DistroboxSpec
import dev.droidtop.shared.containers.engine.ManagedContainer.Companion.isContainerId
import java.io.IOException
import kotlinx.serialization.Serializable

@Serializable
internal sealed interface ContainerDeleteReply {
    /** The container is gone from Podman and from the list. Folders that were shared with it were never touched. */
    @Serializable
    data class Deleted(val compartmentId: String, val containerId: String, val notes: List<String>) : ContainerDeleteReply

    /** Nothing was deleted. */
    @Serializable
    data class Refused(val reasons: List<String>) : ContainerDeleteReply

    /** Something was attempted. [removed] says whether the container itself is already gone. */
    @Serializable
    data class Failed(val reason: String, val removed: Boolean) : ContainerDeleteReply
}

/**
 * Deletes a stopped rootless container and takes it out of the list. It never uses `--force`, so a running container
 * is refused rather than killed, and it never removes volumes, so host folders and named volumes are left alone.
 * Virtual machines are not handled here: removing a VM never deletes its disks.
 */
internal class ContainerDeleter(
    private val run: (List<String>) -> ProviderOutput,
    /** The Distrobox program, when installed. A Distrobox box is then removed with `distrobox rm` (tracker #994). */
    private val distrobox: String? = null,
    private val unenroll: () -> String?,
) {
    fun delete(compartmentId: String, containerId: String): ContainerDeleteReply {
        if (!isContainerId(containerId)) return ContainerDeleteReply.Refused(listOf("Use the full container ID."))
        val state = try {
            val out = run(localPodmanCommand(listOf("container", "inspect", "--format", "{{.State.Status}}", "--", containerId)).command())
            if (out.exitCode != 0) return ContainerDeleteReply.Refused(listOf("Podman cannot find this container. It may already be deleted."))
            out.stdout.trim()
        } catch (_: IOException) {
            return ContainerDeleteReply.Failed("Podman could not be asked about the container.", removed = false)
        }
        if (state in setOf("running", "paused", "stopping", "restarting", "removing")) {
            return ContainerDeleteReply.Refused(listOf("Stop the container first. It is $state."))
        }
        // A Distrobox box goes through Distrobox, which also removes the apps and programs it added to the host.
        // It is stopped (checked above), so `--yes` only answers Distrobox's own confirmation; there is no `--force`.
        val box = if (distrobox != null) inspectBox(containerId, run)?.takeIf { it.distrobox && DistroboxSpec.validName(it.name) } else null
        val removal = if (box != null) listOf(distrobox!!, "rm", "--yes", box.name) else localPodmanCommand(listOf("rm", "--", containerId)).command()
        val tool = if (box != null) "Distrobox" else "Podman"
        try {
            val out = run(removal)
            if (out.exitCode != 0) return ContainerDeleteReply.Failed("$tool could not delete the container.", removed = false)
        } catch (_: IOException) {
            return ContainerDeleteReply.Failed("$tool could not delete the container.", removed = false)
        }
        val unlisted = unenroll()
        if (unlisted != null) return ContainerDeleteReply.Failed("The container is deleted but is still in the list: $unlisted", removed = true)
        return ContainerDeleteReply.Deleted(
            compartmentId, containerId,
            listOfNotNull(
                "Folders and volumes shared with the container were not touched.",
                box?.let { "Distrobox also removed the apps and programs ${it.name} had added to your menu." },
            ),
        )
    }
}
