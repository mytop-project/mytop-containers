package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.VirtiofsShare
import dev.droidtop.shared.containers.engine.VmGuest
import dev.droidtop.shared.containers.engine.VmHomeAccess
import dev.droidtop.shared.containers.engine.VmProvisioning
import dev.droidtop.shared.containers.engine.VmSpec
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** Where a Linux guest mounts the shared home folder. It is a guest path, never the host's. */
internal const val GUEST_HOME_MOUNT = "/mnt/host-home"

/**
 * Turns the spec's home access into the virtiofs share the domain needs, for the home directory of the user the agent
 * runs as. [homeDir] comes from the agent's own account, never from the spec. Fails in words if there is no usable home
 * directory, or if the spec already uses the reserved tag.
 */
internal fun resolveHomeShare(spec: VmSpec, homeDir: String?): VmSpec {
    if (spec.home == VmHomeAccess.NONE) return spec
    require(spec.shares.none { it.tag == VmSpec.HOME_SHARE_TAG }) { "The share tag ${VmSpec.HOME_SHARE_TAG} is reserved for the home folder" }
    require(!homeDir.isNullOrBlank() && homeDir.startsWith("/") && homeDir != "/") {
        "The service could not find the home folder of the user it runs as, so it cannot share it"
    }
    val share = VirtiofsShare(homeDir.trimEnd('/'), VmSpec.HOME_SHARE_TAG, readOnly = spec.home == VmHomeAccess.READ_ONLY)
    return spec.copy(shares = spec.shares + share)
}

/** Use only validated share tags in the guest. Never embed a host directory in seed data. */
internal fun guestSeedData(spec: VmSpec): String {
    val seed = spec.provisioning as VmProvisioning.CloudInit
    val mounts = buildList {
        if (seed.mountHome) add(Triple(VmSpec.HOME_SHARE_TAG, GUEST_HOME_MOUNT, spec.home == VmHomeAccess.READ_ONLY))
        if (seed.mountFolders) spec.shares.filterNot { spec.home != VmHomeAccess.NONE && it.tag == VmSpec.HOME_SHARE_TAG }
            .forEachIndexed { i, share -> add(Triple(share.tag, "/mnt/host-folder-${i + 1}", share.readOnly)) }
    }
    return buildString {
        appendLine("#cloud-config")
        if (seed.installGuestAgent) appendLine("packages: [qemu-guest-agent]")
        if (mounts.isNotEmpty()) {
            appendLine("mounts:")
            for ((tag, path, ro) in mounts)
                appendLine("  - [ '$tag', '$path', virtiofs, '${if (ro) "ro" else "rw"},nofail,nodev,nosuid', '0', '0' ]")
        }
        appendLine("runcmd:")
        for ((_, path, _) in mounts) {
            appendLine("  - [ mkdir, -p, $path ]")
            appendLine("  - [ sh, -c, \"mountpoint -q $path || mount $path || echo 'rainbow: mount failed at $path' > /dev/console\" ]")
        }
        if (seed.installGuestAgent)
            appendLine("  - [ sh, -c, \"systemctl enable --now qemu-guest-agent.service || echo 'rainbow: guest agent startup failed' > /dev/console\" ]")
    }
}

internal fun initializationNotes(spec: VmSpec): List<String> = buildList {
    val seed = spec.provisioning as? VmProvisioning.CloudInit
    if (seed?.installGuestAgent == true)
        add("The NoCloud seed requests qemu-guest-agent on first boot. Check its status in the guest.")
    spec.shares.filterNot { spec.home != VmHomeAccess.NONE && it.tag == VmSpec.HOME_SHARE_TAG }
        .forEachIndexed { i, share ->
            val mode = if (share.readOnly) "read-only" else "read and write"
            val target = if (seed?.mountFolders == true) "Cloud-init will try /mnt/host-folder-${i + 1}." else "Mount it in the guest."
            add("Virtiofs share ${share.tag} ($mode). $target")
        }
}

internal fun homeMountMetaData(vmName: String): String = "instance-id: $vmName-home\nlocal-hostname: $vmName\n"

/**
 * What the person is told about the guest side of the home share, from what was actually set up. It never says the
 * folder is mounted: only the first boot can show that.
 */
internal fun homeGuestNotes(spec: VmSpec): List<String> {
    if (spec.home == VmHomeAccess.NONE) return emptyList()
    val mode = if (spec.home == VmHomeAccess.READ_ONLY) "read-only" else "read and write"
    val shared = "Your home folder is attached to the VM as the virtiofs share \"${VmSpec.HOME_SHARE_TAG}\" ($mode)."
    val seed = (spec.provisioning as? VmProvisioning.CloudInit)?.takeIf { it.mountHome }
    return when {
        spec.guest == VmGuest.WINDOWS_11 ->
            listOf("$shared Windows does not mount it by itself: it needs the virtio-win virtiofs driver and WinFsp installed in the guest.")
        seed != null ->
            listOf("$shared A cloud-init seed asks the guest to mount it at $GUEST_HOME_MOUNT at boot. That only happens in a guest that runs cloud-init, and a failure is written to the guest console.")
        else ->
            listOf("$shared It is not mounted for you in an installed Linux guest. Inside the guest, run: sudo mkdir -p $GUEST_HOME_MOUNT && sudo mount -t virtiofs ${VmSpec.HOME_SHARE_TAG} $GUEST_HOME_MOUNT")
    }
}

/** The ISO tools that can write a NoCloud seed, in the order tried. */
internal val SEED_ISO_TOOLS = listOf("/usr/bin/xorriso", "/usr/bin/genisoimage", "/usr/bin/mkisofs")

/** The command that writes a `cidata` ISO from [dir], for the first of [tools] that exists. Null if none does. */
internal fun seedIsoCommand(isoPath: String, dir: String, exists: (String) -> Boolean, tools: List<String> = SEED_ISO_TOOLS): List<String>? {
    val tool = tools.firstOrNull(exists) ?: return null
    return if (tool.endsWith("xorriso")) listOf(tool, "-as", "mkisofs", "-output", isoPath, "-volid", "cidata", "-joliet", "-rock", dir)
    else listOf(tool, "-output", isoPath, "-volid", "cidata", "-joliet", "-rock", dir)
}

/**
 * Writes the seed ISO for [spec]'s home mount. Returns null when it worked, or what went wrong. It never replaces a
 * file that exists, and it removes a partial ISO it made.
 */
internal fun buildHomeSeed(
    spec: VmSpec,
    isoPath: String,
    run: (List<String>) -> Boolean,
    exists: (String) -> Boolean = { Files.exists(Path.of(it)) },
): String? {
    if (exists(isoPath)) return "$isoPath: already exists; refusing to overwrite it"
    val dir = try {
        Files.createTempDirectory("rainbow-seed")
    } catch (error: IOException) {
        return "Could not make a working folder for the cloud-init seed: ${error.message}"
    }
    try {
        Files.writeString(dir.resolve("user-data"), guestSeedData(spec))
        Files.writeString(dir.resolve("meta-data"), homeMountMetaData(spec.name))
        val command = seedIsoCommand(isoPath, dir.toString(), exists)
            ?: return "Cannot write the cloud-init seed: none of ${SEED_ISO_TOOLS.joinToString()} is installed"
        val ok = try {
            run(command)
        } catch (_: IOException) {
            false
        }
        if (!ok) {
            Files.deleteIfExists(Path.of(isoPath))
            return "Could not write the cloud-init seed $isoPath with ${command.first()}"
        }
        return null
    } catch (error: IOException) {
        return "Could not write the cloud-init seed files: ${error.message}"
    } finally {
        dir.toFile().deleteRecursively()
    }
}
