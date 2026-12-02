package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.Compartment
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import kotlinx.serialization.json.Json

private const val FILE_TYPE_MASK = 0xf000
private const val REGULAR_FILE = 0x8000
private const val DIRECTORY = 0x4000
private const val SYMBOLIC_LINK = 0xa000
private const val GROUP_OR_OTHER_WRITE = 0x12
private const val STICKY = 0x200
private const val MAX_INVENTORY_BYTES = 8192

private fun defaultCompartmentInventory(): Path {
    val configured = absoluteEnvironmentPath("XDG_CONFIG_HOME")
    val configHome = configured ?: (absoluteEnvironmentPath("HOME") ?: Path.of(System.getProperty("user.home"))).resolve(".config")
    return configHome.resolve("mytop/compartments.json")
}

private fun absoluteEnvironmentPath(name: String): Path? =
    System.getenv(name)?.takeIf(String::isNotEmpty)?.let { Path.of(it) }?.takeIf { it.isAbsolute }

/** A snapshot of the operator's configuration, loaded before the socket opens. */
private fun readCompartments(path: Path, ownerUid: Long, optional: Boolean = false): List<Compartment> {
    require(path.isAbsolute && path.fileName != null) { "Use an absolute compartment configuration file path" }
    val bytes = try {
        val directory = path.parent
        checkInventoryDirectories(directory, ownerUid, allowSymlinks = true)
        val resolvedDirectory = directory.toRealPath()
        checkInventoryDirectories(resolvedDirectory, ownerUid, allowSymlinks = false)
        val file = resolvedDirectory.resolve(path.fileName)
        val metadata = inventoryMetadata(file)
        require(metadata.type == REGULAR_FILE && metadata.uid == ownerUid && !metadata.sharedWritable) {
            "The compartment configuration at $file must be a regular file owned by the service user without group or other write permissions"
        }
        Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS).use { it.readNBytes(MAX_INVENTORY_BYTES + 1) }
    } catch (error: NoSuchFileException) {
        if (optional) return emptyList()
        throw error
    }
    require(bytes.size <= MAX_INVENTORY_BYTES) { "Compartment configuration exceeds 8 KiB" }
    val entries = Json.decodeFromString<List<Compartment>>(bytes.decodeToString(throwOnInvalidSequence = true))
    require(entries.map { it.id }.toSet().size == entries.size) { "Compartment IDs must be unique" }
    require(entries.map { it.runtime }.toSet().size == entries.size) { "Each runtime may belong to only one compartment" }
    return entries
}

internal fun configuredCompartments(ownerUid: Long, hasLegacyContainer: Boolean): List<Compartment> {
    val explicit = System.getenv("MYTOP_COMPARTMENTS_FILE")
    require(!hasLegacyContainer || explicit == null) { "Configure either compartments or a legacy managed container" }
    val compartments = when {
        explicit != null -> readCompartments(Path.of(explicit), ownerUid)
        hasLegacyContainer -> emptyList()
        else -> readCompartments(defaultCompartmentInventory(), ownerUid, optional = true)
    }
    require(ownerUid != 0L || compartments.isEmpty()) { "Compartment runtimes require a non-root service user" }
    return compartments
}

private fun checkInventoryDirectories(directory: Path, ownerUid: Long, allowSymlinks: Boolean) {
    for (path in generateSequence(directory) { it.parent }.toList().asReversed()) {
        val metadata = inventoryMetadata(path)
        val trustedOwner = metadata.uid == 0L || metadata.uid == ownerUid
        val protectedDirectory = metadata.type == DIRECTORY && (!metadata.sharedWritable || metadata.sticky)
        require(trustedOwner && (protectedDirectory || (allowSymlinks && metadata.type == SYMBOLIC_LINK))) {
            "The compartment configuration directory $path must be protected against changes by other users"
        }
    }
}

private data class InventoryMetadata(val uid: Long, val mode: Int) {
    val type: Int get() = mode and FILE_TYPE_MASK
    val sharedWritable: Boolean get() = (mode and GROUP_OR_OTHER_WRITE) != 0
    val sticky: Boolean get() = (mode and STICKY) != 0
}

private fun inventoryMetadata(path: Path): InventoryMetadata {
    val attributes = Files.readAttributes(path, "unix:uid,mode", LinkOption.NOFOLLOW_LINKS)
    return InventoryMetadata(Integer.toUnsignedLong(attributes.getValue("uid") as Int), attributes.getValue("mode") as Int)
}
