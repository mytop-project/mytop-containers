package dev.droidtop.shared.containers.agent

import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import kotlinx.serialization.Serializable

/** Where Docker CLI contexts are kept. Only the metadata file is written; the active context is never changed. */
internal interface ContextStore {
    fun read(path: Path): String?

    /** Creates [path] with its parents (owner-only) and fails if it already exists. */
    fun createNew(path: Path, content: String)
}

internal object RealContextStore : ContextStore {
    override fun read(path: Path): String? = try {
        Files.readString(path)
    } catch (_: IOException) {
        null
    }

    override fun createNew(path: Path, content: String) {
        val permissions = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
        Files.createDirectories(path.parent, permissions)
        Files.writeString(path, content, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
    }
}

@Serializable
internal sealed interface ContextInstallReply {
    @Serializable
    data class Installed(val path: String, val name: String, val useCommand: String) : ContextInstallReply

    @Serializable
    data class AlreadyInstalled(val path: String, val name: String, val useCommand: String) : ContextInstallReply

    /** Something else is at the path or the socket is not one the daemon will point a context at. */
    @Serializable
    data class Refused(val reason: String) : ContextInstallReply
}

/**
 * Writes the Docker context that points at the user's rootless Podman socket. It never overwrites a different
 * file, never selects the context, and refuses any socket other than the one the user's own Podman serves.
 */
internal fun installDockerContext(
    home: Path,
    runtimeDir: String,
    name: String,
    store: ContextStore = RealContextStore,
): ContextInstallReply {
    val socket = rootlessPodmanSocket(runtimeDir)
    val (relative, content) = try {
        dockerContextFile(name, socket)
    } catch (error: IllegalArgumentException) {
        return ContextInstallReply.Refused(error.message ?: "Invalid context")
    }
    val target = home.resolve(".docker/contexts/meta").resolve(relative)
    val use = "docker context use $name"
    val existing = store.read(target)
    return when {
        existing == content -> ContextInstallReply.AlreadyInstalled(target.toString(), name, use)
        existing != null -> ContextInstallReply.Refused("$target already exists with different content; it was not changed")
        else -> try {
            store.createNew(target, content)
            ContextInstallReply.Installed(target.toString(), name, use)
        } catch (_: FileAlreadyExistsException) {
            ContextInstallReply.Refused("$target appeared while writing; it was not changed")
        } catch (error: IOException) {
            ContextInstallReply.Refused("Could not write $target: ${error.message}")
        }
    }
}

@Serializable
internal data class PodmanSocketStatus(val enabled: Boolean?, val active: Boolean?)

/** Manages the user's own `podman.socket` unit. It does nothing as root and never touches the system manager. */
internal class PodmanSocketSupervisor(
    private val uid: Long,
    private val run: (List<String>) -> ProviderOutput = { runProvider(it, null, 20, 4096) },
) {
    fun status(): PodmanSocketStatus = PodmanSocketStatus(query("is-enabled"), query("is-active"))

    /** Enables and starts the socket. Returns null on success, or the reason it did not. */
    fun enable(): String? {
        if (uid == 0L) return "Enable the Podman socket as the non-root session user"
        val output = try {
            run(listOf(SYSTEMCTL, "--user", "enable", "--now", UNIT))
        } catch (error: IOException) {
            return error.message ?: "Could not run systemctl"
        }
        if (output.exitCode != 0) return "systemctl could not enable $UNIT. Check that the user session manager is running."
        return if (query("is-active") == true) null else "$UNIT was enabled but is not active"
    }

    private fun query(verb: String): Boolean? = try {
        val output = run(listOf(SYSTEMCTL, "--user", verb, UNIT))
        when (output.stdout.trim()) {
            "enabled", "active", "static", "alias" -> true
            "disabled", "inactive", "failed", "masked" -> false
            else -> null
        }
    } catch (_: IOException) {
        null
    }

    private companion object {
        const val SYSTEMCTL = "/usr/bin/systemctl"
        const val UNIT = "podman.socket"
    }
}
