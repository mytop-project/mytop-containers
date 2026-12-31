package dev.droidtop.shared.containers.agent

import java.io.IOException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
internal sealed interface VmDeleteReply {
    /** The domain is gone from libvirt and from the list. [keptDisks] stay where they are, whatever the request said. */
    @Serializable
    data class Deleted(val compartmentId: String, val uuid: String, val deletedDisks: List<String>, val keptDisks: List<String>) : VmDeleteReply

    @Serializable
    data class Refused(val reasons: List<String>) : VmDeleteReply

    /** [removed] says whether the domain itself is already gone. */
    @Serializable
    data class Failed(val reason: String, val removed: Boolean) : VmDeleteReply
}

private val VM_UUID = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")

@Serializable
private data class ProviderDeletion(val undefined: Boolean = false, val deletedDisks: List<String> = emptyList(), val keptDisks: List<String> = emptyList(), val refused: String? = null)

/**
 * Deletes a stopped VM from the user's libvirt session and takes it out of the list. Its disks are kept unless the caller
 * asks to delete them, and then only disk files inside [diskBoundary] (where the Settings form creates them) are removed:
 * a path is proven to be inside it after resolving links, a link is never followed, and anything else stays.
 */
internal class VmDeleter(
    private val run: (List<String>) -> ProviderOutput,
    private val unenroll: () -> String?,
    private val connection: dev.droidtop.shared.containers.engine.LibvirtConnection = dev.droidtop.shared.containers.engine.LibvirtConnection.SESSION,
) {
    fun delete(compartmentId: String, uuid: String, deleteDisks: Boolean, diskBoundary: String): VmDeleteReply {
        if (!VM_UUID.matches(uuid)) return VmDeleteReply.Refused(listOf("Use the VM's full ID."))
        val output = try {
            run(listOf("/usr/bin/python3", "-I", "-c", libvirtScript(VM_DELETE, connection), uuid, deleteDisks.toString(), diskBoundary))
        } catch (_: IOException) {
            return VmDeleteReply.Failed("libvirt could not be asked to delete the VM.", removed = false)
        }
        val line = output.stdout.lineSequence().lastOrNull { it.startsWith("{") }
        val result = try {
            line?.let { Json { ignoreUnknownKeys = true }.decodeFromString(ProviderDeletion.serializer(), it) }
        } catch (_: Exception) {
            null
        }
        if (result?.refused != null) return VmDeleteReply.Refused(listOf(result.refused))
        providerErrorText(output.stdout)?.let { return VmDeleteReply.Failed("Libvirt could not delete the VM: ${it.trimEnd('.')}.", removed = false) }
        if (output.exitCode != 0 || result == null || !result.undefined) {
            return VmDeleteReply.Failed("libvirt could not delete the VM.", removed = false)
        }
        val unlisted = unenroll()
        if (unlisted != null) return VmDeleteReply.Failed("The VM is deleted but is still in the list: $unlisted", removed = true)
        return VmDeleteReply.Deleted(compartmentId, uuid, result.deletedDisks, result.keptDisks)
    }

    private companion object {
        val VM_DELETE = """
            import json
            import os
            import sys
            import xml.etree.ElementTree as ET
            import libvirt

            uuid, delete_disks, boundary = sys.argv[1:4]
            connection = libvirt.open("qemu:///session")
            try:
                domain = connection.lookupByUUIDString(uuid)
                if domain.UUIDString() != uuid:
                    raise RuntimeError("The provider did not confirm the VM UUID")
                if domain.isActive():
                    print(json.dumps({"refused": "Stop the VM first. It is running."}))
                    sys.exit(2)
                root = ET.fromstring(domain.XMLDesc(libvirt.VIR_DOMAIN_XML_INACTIVE))
                disks = []
                for disk in root.findall("./devices/disk"):
                    source = disk.find("source")
                    if disk.get("device") == "disk" and disk.get("type") == "file" and source is not None and source.get("file"):
                        disks.append(source.get("file"))
                flags = 0
                for name in ("VIR_DOMAIN_UNDEFINE_NVRAM", "VIR_DOMAIN_UNDEFINE_MANAGED_SAVE", "VIR_DOMAIN_UNDEFINE_SNAPSHOTS_METADATA", "VIR_DOMAIN_UNDEFINE_CHECKPOINTS_METADATA"):
                    flags |= getattr(libvirt, name, 0)
                domain.undefineFlags(flags)
                boundary_real = os.path.realpath(boundary)
                deleted, kept = [], []
                for path in disks:
                    inside = False
                    try:
                        parent = os.path.realpath(os.path.dirname(path))
                        inside = parent == boundary_real or parent.startswith(boundary_real + os.sep)
                        inside = inside and os.path.isfile(path) and not os.path.islink(path)
                    except OSError:
                        inside = False
                    if delete_disks == "true" and inside:
                        try:
                            os.unlink(path)
                            deleted.append(path)
                            continue
                        except OSError:
                            pass
                    kept.append(path)
                print(json.dumps({"undefined": True, "deletedDisks": deleted, "keptDisks": kept}))
            except libvirt.libvirtError as error:
                print("libvirt-error: " + error.get_error_message().replace("\n", " ")[:200])
                sys.exit(3)
            finally:
                connection.close()
        """.trimIndent()
    }
}
