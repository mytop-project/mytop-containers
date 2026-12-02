package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.Compartment
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import kotlinx.serialization.json.Json

/** A snapshot of the operator's configuration, loaded before the socket opens. */
internal fun readCompartments(path: Path): List<Compartment> {
    require(path.isAbsolute) { "Use an absolute compartment configuration path" }
    require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) { "The compartment configuration must be a regular file" }
    val bytes = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { it.readNBytes(8193) }
    require(bytes.size <= 8192) { "Compartment configuration exceeds 8 KiB" }
    val entries = Json.decodeFromString<List<Compartment>>(bytes.decodeToString(throwOnInvalidSequence = true))
    require(entries.map { it.id }.toSet().size == entries.size) { "Compartment IDs must be unique" }
    require(entries.map { it.runtime }.toSet().size == entries.size) { "Each runtime may belong to only one compartment" }
    return entries
}
