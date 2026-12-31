package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.HostCapabilityReport
import dev.droidtop.shared.containers.engine.LibvirtCapabilityReply
import dev.droidtop.shared.containers.engine.LibvirtCapabilityReport
import dev.droidtop.shared.containers.engine.LibvirtConnection
import dev.droidtop.shared.containers.engine.VmDefineReply
import dev.droidtop.shared.containers.engine.VmProvisioning
import dev.droidtop.shared.containers.engine.VmSpec
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

private val UUID_PATTERN = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
private const val LIBVIRT_SAID = "libvirt: "

internal sealed interface DomainResult {
    data class Done(val uuid: String) : DomainResult
    data class Failed(val reason: String) : DomainResult
}

/** Defines and runs domains in one libvirt connection, the one named by [connection]. */
internal interface DomainManager {
    /** The connection every call on this manager goes to. A provisioner refuses a spec meant for another one. */
    val connection: LibvirtConnection get() = LibvirtConnection.SESSION
    fun define(xml: String): DomainResult
    fun start(uuid: String): DomainResult
    /** Asks the guest to shut down (ACPI or equivalent). */
    fun shutdown(uuid: String): DomainResult
    /** Cuts power; the guest gets no chance to flush. */
    fun destroy(uuid: String): DomainResult
}

/** The output of a provider process that ran to the end. */
internal data class ProviderOutput(val exitCode: Int, val stdout: String)

/** Runs a short-lived provider with optional stdin, bounding time and output. */
internal fun runProvider(
    command: List<String>,
    stdin: String? = null,
    seconds: Long = 30,
    maxBytes: Int = 64 * 1024,
    removeEnvironment: List<String> = emptyList(),
): ProviderOutput {
    val process = try {
        ProcessBuilder(command).apply { removeEnvironment.forEach { environment().remove(it) } }
            .redirectError(ProcessBuilder.Redirect.DISCARD).start()
    } catch (error: IOException) {
        throw IOException("Could not launch ${command.first()}", error)
    }
    var bytes = ByteArray(0)
    try {
        val reader = thread(name = "provider-output", isDaemon = true) {
            bytes = try {
                process.inputStream.use { it.readNBytes(maxBytes + 1) }
            } catch (_: IOException) {
                ByteArray(0)
            }
        }
        try {
            process.outputStream.use { if (stdin != null) it.write(stdin.toByteArray(Charsets.UTF_8)) }
        } catch (_: IOException) {
            // The provider may exit before reading everything; its exit code tells the story.
        }
        if (!process.waitFor(seconds, TimeUnit.SECONDS)) throw IOException("${command.first()} timed out")
        reader.join(2_000)
        if (bytes.size > maxBytes) throw IOException("${command.first()} printed too much")
        return ProviderOutput(process.exitValue(), bytes.decodeToString())
    } finally {
        if (process.isAlive) process.destroyForcibly()
    }
}

/**
 * Domains in one libvirt connection. [LibvirtConnection.SESSION] (the default) is the desktop user's own daemon, where
 * QEMU runs as the user. [LibvirtConnection.SYSTEM] is the root daemon, opened with this user's own libvirt
 * authorization (polkit or the socket's group): the script is rebound to `qemu:///system` and still checks that the
 * connection it got is exactly that one. Nothing is run with sudo, and an authorization failure is reported as one.
 */
internal class LibvirtDomainManager(
    override val connection: LibvirtConnection = LibvirtConnection.SESSION,
    private val run: (List<String>, String?) -> ProviderOutput = { command, stdin -> runProvider(command, stdin) },
) : DomainManager {
    override fun define(xml: String): DomainResult = call("define", "-", xml)
    override fun start(uuid: String): DomainResult = call("start", uuid, null)
    override fun shutdown(uuid: String): DomainResult = call("shutdown", uuid, null)
    override fun destroy(uuid: String): DomainResult = call("destroy", uuid, null)

    private fun call(operation: String, uuid: String, xml: String?): DomainResult {
        if (operation != "define" && !UUID_PATTERN.matches(uuid)) return DomainResult.Failed("Use a canonical lowercase domain UUID")
        val output = try {
            run(listOf("/usr/bin/python3", "-I", "-c", libvirtScript(DOMAIN_OPERATION, connection), operation, uuid), xml)
        } catch (error: IOException) {
            return DomainResult.Failed(error.message ?: "The libvirt operation failed")
        }
        val printed = output.stdout.trim()
        return when {
            output.exitCode != 0 -> {
                // libvirt's own words (a virtiofsd or file permission denial, for one) are passed on, bounded and without control characters.
                val said = output.stdout.lineSequence().firstOrNull { it.startsWith(LIBVIRT_SAID) }
                    ?.removePrefix(LIBVIRT_SAID)?.filterNot { it.isISOControl() }?.take(300)?.trim()?.takeIf { it.isNotEmpty() }
                DomainResult.Failed(
                    "libvirt could not $operation the domain on ${connection.uri}." + (said?.let { " libvirt said: $it." } ?: "") +
                        " ${libvirtConnectionHint(connection)} Also check that the name is unused.",
                )
            }
            // Whatever the provider prints must be the UUID, and for existing domains the same one.
            !UUID_PATTERN.matches(printed) || (operation != "define" && printed != uuid) ->
                DomainResult.Failed("libvirt did not confirm the domain UUID")
            else -> DomainResult.Done(printed)
        }
    }

    private companion object {
        val DOMAIN_OPERATION = """
            import sys
            import libvirt

            operation, domain_uuid = sys.argv[1:3]
            connection = libvirt.open("qemu:///session")
            try:
                if connection.getType() != "QEMU" or connection.getURI() != "qemu:///session":
                    raise RuntimeError("The connection is not the expected QEMU user session")
                if operation == "define":
                    # An existing name with another UUID is an error, so this never replaces someone else's domain.
                    print(connection.defineXML(sys.stdin.read()).UUIDString())
                else:
                    domain = connection.lookupByUUIDString(domain_uuid)
                    if domain.UUIDString() != domain_uuid:
                        raise RuntimeError("The provider did not confirm the domain UUID")
                    if operation == "start":
                        domain.create()
                    elif operation == "shutdown":
                        domain.shutdown()
                    elif operation == "destroy":
                        domain.destroy()
                    else:
                        raise ValueError("Unsupported operation")
                    print(domain_uuid)
            except libvirt.libvirtError as error:
                # Say what libvirt said, so a refused share or file shows its reason; stdout is read only on failure.
                print("libvirt: " + error.get_error_message().replace("\n", " ")[:300])
                sys.exit(1)
            finally:
                connection.close()
        """.trimIndent()
    }
}

/** A session manager, as the earlier call sites and tests construct it. */
internal fun LibvirtSessionDomainManager(
    run: (List<String>, String?) -> ProviderOutput = { command, stdin -> runProvider(command, stdin) },
): LibvirtDomainManager = LibvirtDomainManager(LibvirtConnection.SESSION, run)

internal interface DiskFiles {
    fun exists(path: String): Boolean
    fun isDirectory(path: String): Boolean
    fun delete(path: String)
}

internal object RealDiskFiles : DiskFiles {
    override fun exists(path: String) = Files.exists(Path.of(path), java.nio.file.LinkOption.NOFOLLOW_LINKS)
    override fun isDirectory(path: String) = Files.isDirectory(Path.of(path))
    override fun delete(path: String) {
        Files.deleteIfExists(Path.of(path))
    }
}

/** Said after a system VM is defined: image folders are the one place libvirt's account must already be able to reach. */
internal fun systemImageNotes(spec: VmSpec, homeDir: String?): List<String> {
    if (spec.connection != LibvirtConnection.SYSTEM) return emptyList()
    val home = homeDir?.trimEnd('/')?.takeIf { it.isNotEmpty() } ?: return emptyList()
    val inHome = (spec.disks.map { it.path } + listOfNotNull((spec.provisioning as? VmProvisioning.CloudInit)?.seedIsoPath, (spec.provisioning as? VmProvisioning.Ignition)?.configPath))
        .filter { it.startsWith("$home/") }
    if (inHome.isEmpty()) return emptyList()
    return listOf(
        "The VM runs as libvirt's QEMU account. If it cannot start because it cannot read ${inHome.first()}, move the image to a folder libvirt can read, " +
            "such as /var/lib/libvirt/images, or grant that access yourself. This manager changes no permissions.",
    )
}

/** Turns a [VmSpec] into a defined, stopped domain, refusing before it creates anything it should not. */
internal class VmProvisioner(
    private val files: DiskFiles,
    private val manager: DomainManager,
    private val toolchain: QemuToolchain = SystemQemuToolchain,
    private val runCommand: (List<String>) -> Boolean,
    /** The home directory of the user this agent runs as; the spec only says how much of it the guest gets. */
    private val homeDir: () -> String? = { System.getProperty("user.home") },
    /** Writes the cloud-init seed for the home mount; returns null on success or what went wrong. */
    private val writeSeed: (VmSpec, String) -> String? = { spec, path -> buildHomeSeed(spec, path, runCommand) },
    /** The service's own identity, not a value supplied by a VM spec. */
    private val serviceIdentity: () -> ServiceIdentity? = { readServiceIdentity() },
) {
    fun define(requested: VmSpec, host: HostCapabilityReport, libvirt: LibvirtCapabilityReply): VmDefineReply {
        // A provisioner is bound to one connection. A spec for the other one is refused, never defined on this one:
        // a system request must not land in the user session, nor the reverse.
        if (requested.connection != manager.connection) {
            return VmDefineReply.Refused(
                listOf("This request is for ${requested.connection.uri} but the manager here talks to ${manager.connection.uri}; nothing was created."),
            )
        }
        // The capabilities must come from the same connection the domain will be defined on.
        (libvirt as? LibvirtCapabilityReply.Report)?.report?.connection?.takeIf { it != requested.connection }?.let {
            return VmDefineReply.Refused(listOf("The capability report is for ${it.uri}, not ${requested.connection.uri}; nothing was created."))
        }
        val spec = try {
            resolveHomeShare(requested, homeDir())
        } catch (error: IllegalArgumentException) {
            return VmDefineReply.Refused(listOf(error.message ?: "The home folder cannot be shared"))
        }
        val reasons = mutableListOf<String>()
        val known = (libvirt as? LibvirtCapabilityReply.Report)?.report?.guest(spec.arch.libvirtName)
        reasons += unmetHostRequirements(spec, host, known)
        val identity = if (spec.connection == LibvirtConnection.SYSTEM && usesHostFolders(spec)) serviceIdentity() else null
        val version = (libvirt as? LibvirtCapabilityReply.Report)?.report?.libvirtVersion
        val unmet = requiredHostCapabilities(spec).filterNot(host::usable).toSet()
        if (spec.discardDiskChanges && (version ?: 0L) < 6_009_000L)
            reasons += "Discarding disk changes needs libvirt 6.9 or newer on the selected connection."
        reasons += systemShareProblems(spec, host, version, identity, unmet)
        val sharing = systemSharing(host, version, identity)
        when (libvirt) {
            is LibvirtCapabilityReply.Report -> reasons += unmetGuestRequirements(spec, libvirt.report, host)
            is LibvirtCapabilityReply.Unavailable -> reasons += "libvirt: ${libvirt.reason}"
        }
        reasons += diskProblems(spec)
        if (reasons.isNotEmpty()) return VmDefineReply.Refused(reasons)

        val xml = renderDomainXml(spec, toolchain, sharing)
        val created = mutableListOf<String>()
        for (command in diskCreationCommands(spec, toolchain)) {
            val path = command[command.size - 2]
            val ok = try {
                runCommand(command)
            } catch (_: IOException) {
                false
            }
            // A failed create may have left a partial image; it is ours, so it goes too.
            if (!ok) {
                (created + path).forEach(files::delete)
                return VmDefineReply.Failed("Could not create the disk image $path")
            }
            created += path
        }
        // The home mount's seed is ours to write, so a failure to write it is a failure to create, never a quiet skip.
        (spec.provisioning as? VmProvisioning.CloudInit)?.takeIf { it.generated }?.let { seed ->
            val problem = writeSeed(spec, seed.seedIsoPath)
            if (problem != null) {
                created.forEach(files::delete)
                return VmDefineReply.Failed(problem)
            }
            created += seed.seedIsoPath
        }
        return when (val result = manager.define(xml)) {
            is DomainResult.Done -> VmDefineReply.Defined(result.uuid, created, homeGuestNotes(spec) + initializationNotes(spec) + systemShareNotes(spec, sharing) +
                listOfNotNull("SPICE sound plays on this computer while a SPICE viewer is connected.".takeIf { spec.spiceAudio }) +
                deviceNotes(spec, host) +
                listOfNotNull("Guest disk changes are discarded at power off. Writes to shared host folders persist.".takeIf { spec.discardDiskChanges }) +
                systemImageNotes(spec, homeDir()))
            is DomainResult.Failed -> {
                created.forEach(files::delete)
                VmDefineReply.Failed(result.reason)
            }
        }
    }

    /** New images must not exist (never overwrite); existing ones and provisioning inputs must. */
    private fun diskProblems(spec: VmSpec): List<String> = buildList {
        for (disk in spec.disks) {
            val parent = disk.path.substringBeforeLast('/', "").ifEmpty { "/" }
            if (disk.createSizeGiB != null) {
                if (files.exists(disk.path)) add("${disk.path}: already exists; refusing to overwrite it")
                else if (!files.isDirectory(parent)) add("${disk.path}: its folder does not exist")
            } else if (!files.exists(disk.path)) {
                add("${disk.path}: no such image")
            }
        }
        when (val provisioning = spec.provisioning) {
            is VmProvisioning.CloudInit ->
                if (provisioning.generated) {
                    // The agent writes this seed, and never over a file that is already there.
                    val folder = provisioning.seedIsoPath.substringBeforeLast('/', "").ifEmpty { "/" }
                    if (files.exists(provisioning.seedIsoPath)) add("${provisioning.seedIsoPath}: already exists; refusing to overwrite it")
                    else if (!files.isDirectory(folder)) add("${provisioning.seedIsoPath}: its folder does not exist")
                } else if (!files.exists(provisioning.seedIsoPath)) add("${provisioning.seedIsoPath}: no such seed image")
            is VmProvisioning.Ignition -> if (!files.exists(provisioning.configPath)) add("${provisioning.configPath}: no such config")
            null -> Unit
        }
        for (share in spec.shares) {
            if (!files.isDirectory(share.hostDir)) add("${share.hostDir}: no such folder to share")
        }
    }
}
