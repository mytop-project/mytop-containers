package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.Compartment
import dev.droidtop.shared.containers.engine.CompartmentBackend
import java.io.IOException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

@Serializable
internal data class SnapshotInfo(val name: String, val createdEpochSeconds: Long?, val detail: String)

@Serializable
internal sealed interface SnapshotReply {
    @Serializable
    data class Created(val snapshot: SnapshotInfo, val notes: List<String>) : SnapshotReply

    @Serializable
    data class Listed(val snapshots: List<SnapshotInfo>) : SnapshotReply

    @Serializable
    data class Done(val message: String) : SnapshotReply

    @Serializable
    data class Refused(val reason: String) : SnapshotReply

    @Serializable
    data class Failed(val reason: String) : SnapshotReply
}

private val LABEL = Regex("[a-z0-9][a-z0-9._-]{0,62}")
private const val SNAPSHOT_REPOSITORY = "localhost/mytop-snapshots"

/** The image a container's snapshot is kept as. One repository per compartment, one tag per snapshot. */
internal fun snapshotImage(compartmentId: String, label: String): String {
    require(LABEL.matches(label)) { "Use a snapshot name of lowercase letters, digits, dots, dashes or underscores" }
    require(Regex("[a-z][a-z0-9-]{0,63}").matches(compartmentId)) { "Invalid compartment ID" }
    return "$SNAPSHOT_REPOSITORY/$compartmentId:$label"
}

/**
 * Snapshots of a Podman container are committed images: they hold its filesystem layers and not bind mounts, volumes,
 * the running process or its memory. Restoring means creating a new container from the image; nothing is rolled back
 * in place. The reply says so.
 */
internal class PodmanSnapshots(private val run: (List<String>) -> ProviderOutput) {
    fun create(compartment: Compartment, label: String): SnapshotReply {
        require(compartment.runtime.backend.isPodmanFamily)
        val image = try {
            snapshotImage(compartment.id, label)
        } catch (error: IllegalArgumentException) {
            return SnapshotReply.Refused(error.message ?: "Invalid snapshot name")
        }
        if (existing(compartment.id).any { it.name == label }) return SnapshotReply.Refused("A snapshot named $label already exists; choose another name")
        val output = call(listOf("commit", "--pause=true", "--quiet", "--", compartment.runtime.instanceId, image))
            ?: return SnapshotReply.Failed("Could not run Podman")
        if (output.exitCode != 0) return SnapshotReply.Failed("Podman could not commit the container. Check that it still exists.")
        return SnapshotReply.Created(
            SnapshotInfo(label, null, image),
            listOf(
                "Holds the container's filesystem layers only: not bind mounts, volumes, the running process or memory.",
                "Restore by creating a new container from $image; the enrolled container is not rolled back.",
            ),
        )
    }

    fun list(compartmentId: String): SnapshotReply = SnapshotReply.Listed(existing(compartmentId))

    fun delete(compartmentId: String, label: String): SnapshotReply {
        val image = try {
            snapshotImage(compartmentId, label)
        } catch (error: IllegalArgumentException) {
            return SnapshotReply.Refused(error.message ?: "Invalid snapshot name")
        }
        if (existing(compartmentId).none { it.name == label }) return SnapshotReply.Refused("No snapshot named $label")
        val output = call(listOf("rmi", "--", image)) ?: return SnapshotReply.Failed("Could not run Podman")
        return if (output.exitCode == 0) SnapshotReply.Done("Removed $image") else SnapshotReply.Failed("Podman could not remove the snapshot image. A container may still use it.")
    }

    private fun existing(compartmentId: String): List<SnapshotInfo> {
        val output = call(listOf("images", "--filter", "reference=$SNAPSHOT_REPOSITORY/$compartmentId", "--format", "json")) ?: return emptyList()
        if (output.exitCode != 0) return emptyList()
        val array = try {
            Json.parseToJsonElement(output.stdout) as? JsonArray
        } catch (_: RuntimeException) {
            null
        } ?: return emptyList()
        val prefix = "$SNAPSHOT_REPOSITORY/$compartmentId:"
        return array.flatMap { element ->
            val obj = element as? JsonObject ?: return@flatMap emptyList<SnapshotInfo>()
            val created = (obj["Created"] as? JsonPrimitive)?.longOrNull
            (obj["Names"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }
                .filter { it.startsWith(prefix) && LABEL.matches(it.removePrefix(prefix)) }
                .map { SnapshotInfo(it.removePrefix(prefix), created, it) }
        }.sortedBy { it.name }
    }

    private fun call(args: List<String>): ProviderOutput? = try {
        run(localPodmanImageCommand(args))
    } catch (_: IOException) {
        null
    }
}

/** `podman` without the `container` subcommand group, for image operations. */
internal fun localPodmanImageCommand(arguments: List<String>): List<String> =
    listOf("/usr/bin/podman", "--remote=false") + arguments

/** Libvirt domain snapshots in the user's session. Internal snapshots need qcow2 disks; revert discards the present state. */
internal class LibvirtSnapshots(
    private val connection: dev.droidtop.shared.containers.engine.LibvirtConnection = dev.droidtop.shared.containers.engine.LibvirtConnection.SESSION,
    private val run: (List<String>, String?) -> ProviderOutput,
) {
    fun create(uuid: String, label: String, description: String): SnapshotReply {
        if (!LABEL.matches(label)) return SnapshotReply.Refused("Use a snapshot name of lowercase letters, digits, dots, dashes or underscores")
        val xml = "<domainsnapshot><name>$label</name><description>${description.filter { !it.isISOControl() }.take(200).xmlEscaped()}</description></domainsnapshot>"
        val out = call("create", uuid, label, xml) ?: return SnapshotReply.Failed("Could not run libvirt")
        return if (out.exitCode == 0 && out.stdout.trim() == label) {
            SnapshotReply.Created(
                SnapshotInfo(label, null, "libvirt snapshot of $uuid"),
                listOf("Internal snapshot: it needs qcow2 disks, and a running guest's memory is included. Reverting discards the guest's present state."),
            )
        } else {
            SnapshotReply.Failed("libvirt could not create the snapshot. Its disks must be qcow2 and the name unused.")
        }
    }

    fun list(uuid: String): SnapshotReply {
        val out = call("list", uuid, "-", null) ?: return SnapshotReply.Failed("Could not run libvirt")
        if (out.exitCode != 0) return SnapshotReply.Failed("libvirt could not list snapshots")
        val snapshots = out.stdout.lineSequence().mapNotNull { line ->
            val parts = line.trim().split(' ')
            if (parts.size != 2 || !LABEL.matches(parts[0])) null else SnapshotInfo(parts[0], parts[1].toLongOrNull(), "libvirt snapshot of $uuid")
        }.toList()
        return SnapshotReply.Listed(snapshots.sortedBy { it.name })
    }

    fun delete(uuid: String, label: String): SnapshotReply = simple("delete", uuid, label, "Deleted snapshot $label")

    /** The caller must have been asked to confirm: this throws away the guest's current state. */
    fun revert(uuid: String, label: String, confirmed: Boolean): SnapshotReply {
        if (!confirmed) return SnapshotReply.Refused("Reverting discards the guest's present state. Repeat with --confirm.")
        return simple("revert", uuid, label, "Reverted to snapshot $label")
    }

    private fun simple(operation: String, uuid: String, label: String, message: String): SnapshotReply {
        if (!LABEL.matches(label)) return SnapshotReply.Refused("Use a snapshot name of lowercase letters, digits, dots, dashes or underscores")
        val out = call(operation, uuid, label, null) ?: return SnapshotReply.Failed("Could not run libvirt")
        return if (out.exitCode == 0) SnapshotReply.Done(message) else SnapshotReply.Failed("libvirt could not $operation the snapshot. Check that it exists.")
    }

    private fun call(operation: String, uuid: String, label: String, xml: String?): ProviderOutput? = try {
        run(listOf("/usr/bin/python3", "-I", "-c", libvirtScript(SNAPSHOT_SCRIPT, connection), operation, uuid, label), xml)
    } catch (_: IOException) {
        null
    }

    private companion object {
        val SNAPSHOT_SCRIPT = """
            import sys
            import libvirt

            operation, domain_uuid, label = sys.argv[1:4]
            connection = libvirt.open("qemu:///session")
            try:
                if connection.getType() != "QEMU" or connection.getURI() != "qemu:///session":
                    raise RuntimeError("The connection is not the expected QEMU user session")
                domain = connection.lookupByUUIDString(domain_uuid)
                if domain.UUIDString() != domain_uuid:
                    raise RuntimeError("The provider did not confirm the domain UUID")
                if operation == "create":
                    print(domain.snapshotCreateXML(sys.stdin.read(), 0).getName())
                elif operation == "list":
                    for snapshot in domain.listAllSnapshots(0):
                        print(snapshot.getName(), int(snapshot.getXMLDesc(0).split("<creationTime>")[1].split("</creationTime>")[0]))
                else:
                    snapshot = domain.snapshotLookupByName(label, 0)
                    if operation == "delete":
                        snapshot.delete(0)
                    elif operation == "revert":
                        domain.revertToSnapshot(snapshot, 0)
                    else:
                        raise ValueError("Unsupported operation")
            finally:
                connection.close()
        """.trimIndent()
    }
}

private fun String.xmlEscaped() = replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

/** Picks the snapshot mechanism for an enrolled compartment. */
internal fun snapshotKind(compartment: Compartment): String = when (compartment.runtime.backend) {
    CompartmentBackend.ROOTLESS_PODMAN, CompartmentBackend.INTEGRATED_CONTAINER -> "podman-commit"
    CompartmentBackend.LIBVIRT_QEMU_SESSION, CompartmentBackend.LIBVIRT_QEMU_SYSTEM -> "libvirt-internal"
}
