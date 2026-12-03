package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.Compartment
import dev.droidtop.shared.containers.engine.CompartmentGuarantee
import dev.droidtop.shared.containers.engine.CompartmentRuntime
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import kotlinx.serialization.encodeToString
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
        val file = trustedInventoryDirectory(path.parent, ownerUid).resolve(path.fileName)
        requirePrivateInventoryFile(file, ownerUid)
        Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS).use { it.readNBytes(MAX_INVENTORY_BYTES + 1) }
    } catch (error: NoSuchFileException) {
        if (optional) return emptyList()
        throw error
    }
    require(bytes.size <= MAX_INVENTORY_BYTES) { "Compartment configuration exceeds 8 KiB" }
    val entries = Json.decodeFromString<List<Compartment>>(bytes.decodeToString(throwOnInvalidSequence = true))
    require(entries.map { it.id }.toSet().size == entries.size) { "Compartment IDs must be unique" }
    require(entries.map { it.runtime }.toSet().size == entries.size) { "Each runtime may belong to only one compartment" }
    // One Podman container is one workload, whichever trust level it is enrolled at.
    require(
        entries.filter { it.runtime.backend.isPodmanFamily }.map { it.runtime.instanceId }.let { it.toSet().size == it.size },
    ) { "A Podman container can be enrolled as one compartment kind only" }
    return entries
}

internal fun configuredCompartments(
    ownerUid: Long,
    hasLegacyContainer: Boolean,
    allowMissingOverride: Boolean = false,
    requireDefaultFile: Boolean = false,
): List<Compartment> {
    val explicit = System.getenv("MYTOP_COMPARTMENTS_FILE")
    require(!hasLegacyContainer || explicit == null) { "Configure either compartments or a legacy managed container" }
    val compartments = when {
        explicit != null -> readCompartments(Path.of(explicit), ownerUid, optional = allowMissingOverride)
        hasLegacyContainer -> emptyList()
        else -> readCompartments(defaultCompartmentInventory(), ownerUid, optional = !requireDefaultFile)
    }
    require(ownerUid != 0L || compartments.isEmpty()) { "Compartment runtimes require a non-root service user" }
    return compartments
}

internal fun enrollCompartment(
    compartment: Compartment,
    ownerUid: Long,
    validateReply: (List<Compartment>) -> Unit,
) = updateInventory(ownerUid, createDefaultDirectory = true, validateReply = validateReply) { current ->
    require(current.none { it.id == compartment.id }) { "Compartment ID ${compartment.id} is already enrolled" }
    val previous = current.firstOrNull { it.runtime == compartment.runtime }
    require(previous == null) { "This runtime is already enrolled as ${previous?.id}" }
    val sameContainer = current.firstOrNull {
        compartment.runtime.backend.isPodmanFamily && it.runtime.backend.isPodmanFamily &&
            it.runtime.instanceId == compartment.runtime.instanceId
    }
    require(sameContainer == null) { "This container is already enrolled as ${sameContainer?.id} with another kind" }
    current + compartment
}

internal fun unenrollCompartment(
    id: String,
    expectedRuntime: CompartmentRuntime,
    ownerUid: Long,
    validateReply: (List<Compartment>) -> Unit,
) = updateInventory(ownerUid, createDefaultDirectory = false, validateReply = validateReply) { current ->
    val enrolled = current.firstOrNull { it.id == id } ?: error("Compartment ID $id is not enrolled")
    require(enrolled.runtime == expectedRuntime) {
        "Compartment $id is bound to a different runtime. Refresh the compartment list before removing it."
    }
    current - enrolled
}

internal fun setCompartmentRequirements(
    id: String,
    expectedRuntime: CompartmentRuntime,
    update: (Set<CompartmentGuarantee>) -> Set<CompartmentGuarantee>,
    ownerUid: Long,
    validateReply: (List<Compartment>) -> Unit,
) = updateInventory(ownerUid, createDefaultDirectory = false, validateReply = validateReply) { current ->
    val enrolled = current.firstOrNull { it.id == id } ?: error("Compartment ID $id is not enrolled")
    require(enrolled.runtime == expectedRuntime) {
        "Compartment $id is bound to a different runtime. Refresh the compartment list before changing its requirements."
    }
    current.map { if (it.id == id) it.copy(requiredGuarantees = update(it.requiredGuarantees)) else it }
}

/** Serialize inventory changes so every writer sees the latest committed records. */
private fun updateInventory(
    ownerUid: Long,
    createDefaultDirectory: Boolean,
    validateReply: (List<Compartment>) -> Unit,
    edit: (List<Compartment>) -> List<Compartment>,
) {
    val explicit = System.getenv("MYTOP_COMPARTMENTS_FILE")
    val path = explicit?.let { Path.of(it) } ?: defaultCompartmentInventory()
    require(path.isAbsolute && path.fileName != null) { "Use an absolute compartment configuration file path" }
    val directory = try {
        if (explicit == null && createDefaultDirectory) createInventoryDirectory(path.parent, ownerUid)
        else trustedInventoryDirectory(path.parent, ownerUid)
    } catch (error: NoSuchFileException) {
        throw IOException("No usable inventory directory at ${path.parent}", error)
    }
    val metadata = inventoryMetadata(directory)
    require(metadata.uid == ownerUid && !metadata.sharedWritable) {
        "The inventory directory $directory must be owned by you without group or other write permissions"
    }
    val file = directory.resolve(path.fileName)
    val lockPath = directory.resolve(".${path.fileName}.lock")
    openInventoryLock(lockPath, ownerUid).use { lockFile ->
        val lock = lockFile.tryLock() ?: error("Another command is updating the inventory. Try again.")
        lock.use {
            val current = readCompartments(file, ownerUid, optional = true)
            val updated = edit(current)
            validateReply(updated)
            val bytes = (Json.encodeToString(updated) + "\n").toByteArray(Charsets.UTF_8)
            require(bytes.size <= MAX_INVENTORY_BYTES) { "Compartment configuration exceeds 8 KiB" }

            val tempFile = Files.createTempFile(directory, ".inventory-", ".tmp", ownerOnlyFilePermissions)
            try {
                FileChannel.open(tempFile, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use { output ->
                    val buffer = ByteBuffer.wrap(bytes)
                    while (buffer.hasRemaining()) output.write(buffer)
                    output.force(true)
                }
                Files.move(tempFile, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (error: AtomicMoveNotSupportedException) {
                throw IOException("The inventory directory does not support atomic updates. Choose a local path.", error)
            } finally {
                Files.deleteIfExists(tempFile)
            }
        }
    }
}

private val ownerOnlyFilePermissions = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
private val ownerOnlyDirectoryPermissions = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))

private fun openInventoryLock(path: Path, ownerUid: Long): FileChannel = try {
    FileChannel.open(path, setOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS), ownerOnlyFilePermissions)
} catch (_: FileAlreadyExistsException) {
    requirePrivateInventoryFile(path, ownerUid)
    FileChannel.open(path, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
}

private fun createInventoryDirectory(directory: Path, ownerUid: Long): Path = try {
    trustedInventoryDirectory(directory, ownerUid)
} catch (error: NoSuchFileException) {
    val parent = directory.parent ?: throw error
    val resolved = createInventoryDirectory(parent, ownerUid).resolve(directory.fileName)
    try {
        Files.createDirectory(resolved, ownerOnlyDirectoryPermissions)
    } catch (_: FileAlreadyExistsException) {
        // Another enrollment created it. Validate it before using it.
    }
    trustedInventoryDirectory(resolved, ownerUid)
}

private fun trustedInventoryDirectory(directory: Path, ownerUid: Long): Path {
    checkInventoryDirectories(directory, ownerUid, allowSymlinks = true)
    val resolved = directory.toRealPath()
    checkInventoryDirectories(resolved, ownerUid, allowSymlinks = false)
    return resolved
}

private fun requirePrivateInventoryFile(file: Path, ownerUid: Long) {
    val metadata = inventoryMetadata(file)
    require(metadata.type == REGULAR_FILE && metadata.uid == ownerUid && !metadata.sharedWritable) {
        "The compartment configuration at $file must be a regular file owned by the service user without group or other write permissions"
    }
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
