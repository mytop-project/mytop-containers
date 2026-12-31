package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.Compartment
import dev.droidtop.shared.containers.engine.PersistentCpuReply
import dev.droidtop.shared.containers.engine.PersistentCpuReason
import dev.droidtop.shared.containers.engine.PersistentMemoryReply
import dev.droidtop.shared.containers.engine.PersistentMemoryReason
import dev.droidtop.shared.containers.engine.CompartmentResourceObservationReply
import dev.droidtop.shared.containers.engine.ResourceReadingReason
import dev.droidtop.shared.containers.engine.ComposeProjectsReply
import dev.droidtop.shared.containers.engine.DockerCompatReport
import dev.droidtop.shared.containers.engine.CompartmentBackend
import dev.droidtop.shared.containers.engine.LibvirtConnection
import dev.droidtop.shared.containers.engine.CompartmentCapabilities
import dev.droidtop.shared.containers.engine.CompartmentCapabilitiesReply
import dev.droidtop.shared.containers.engine.CompartmentGuarantee
import dev.droidtop.shared.containers.engine.CompartmentResidualAuthority
import dev.droidtop.shared.containers.engine.CompartmentRuntime
import dev.droidtop.shared.containers.engine.CompartmentVmConfigurationReply
import dev.droidtop.shared.containers.engine.ContainerLifecycleReply
import dev.droidtop.shared.containers.engine.CompartmentEnterReply
import dev.droidtop.shared.containers.engine.CompartmentDistroboxReply
import dev.droidtop.shared.containers.engine.DistroboxSpec
import dev.droidtop.shared.containers.engine.ProvidersReply
import dev.droidtop.shared.containers.engine.ResourcePolicyReply
import dev.droidtop.shared.containers.engine.ResourceObservationReport
import dev.droidtop.shared.containers.engine.DaemonHello
import dev.droidtop.shared.containers.engine.EngineInfoReply
import dev.droidtop.shared.containers.engine.EngineRequest
import dev.droidtop.shared.containers.engine.IntegratedSpec
import dev.droidtop.shared.containers.engine.HostCapabilityReply
import dev.droidtop.shared.containers.engine.LibvirtCapabilityReply
import dev.droidtop.shared.containers.engine.VmDefineReply
import dev.droidtop.shared.containers.engine.VmSpec
import dev.droidtop.shared.containers.engine.ManagedContainer
import dev.droidtop.shared.containers.engine.ManagedContainer.Companion.isContainerId
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.AsynchronousCloseException
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.attribute.UserPrincipal
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import jdk.net.ExtendedSocketOptions.SO_PEERCRED
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.system.exitProcess

private const val MAX_REQUEST_BYTES = 224
private const val MAX_VM_PREVIEWS = 2
private const val MAX_STATUS_OVERVIEWS = 1
// Budget for two containers and two VMs changing state, their snapshots,
// one overview, and four lease checks from the two display and two serial viewers.
private const val SERVICE_WORKERS = 4 + MAX_VM_PREVIEWS + MAX_STATUS_OVERVIEWS + 4
private const val PREVIEWS_BUSY = "Two VM captures are in progress. Wait a moment and try again."
private const val MAX_REPLY_BYTES = 16 * 1024
private const val MAX_STATUS_REPLY_BYTES = 32 * 1024
private const val VM_PREVIEW_REPLY_TIMEOUT_NS = 16_000_000_000L
private const val IO_TIMEOUT_NS = 2_000_000_000L
private const val UNIX_TYPE_MASK = 0xf000
private const val UNIX_SOCKET_TYPE = 0xc000
private const val USAGE = "Usage: rainbow-virtd [--listen SOCKET [--podman-container ID] | (info|managed-container|compartments) [SOCKET] | (start|inspect|stop) [SOCKET] ID | check-inventory | --help]"
private const val SERVICE_SOCKET = "rainbow-virtd/agent.sock"
/** The capability query for `qemu:///system`. `libvirt-capabilities` stays the user session's, so neither can answer for the other. */
internal const val LIBVIRT_CAPABILITIES_SYSTEM = "libvirt-capabilities-system"
private val privatePermissions = PosixFilePermissions.fromString("rwx------")
private val json = Json { encodeDefaults = true }

/** Newer clients declare the protocol once they have asked the daemon what it speaks; older ones never do. */
private val negotiated = java.util.concurrent.ConcurrentHashMap<Path, Boolean>()

fun main(args: Array<String>) {
    if (args.contentEquals(arrayOf("--help"))) {
        println(USAGE)
        println("Use compartment-statuses [SOCKET] to list configured workloads with current status.")
        println("Use compartment-inspect [SOCKET] ID [--instance INSTANCE] to check an enrolled workload.")
        println("Use compartment-start or compartment-stop [SOCKET] ID --instance INSTANCE for configured compartments.")
        println("Use compartment-pause [SOCKET] ID --instance INSTANCE to pause a running workload.")
        println("Use compartment-resume [SOCKET] ID --instance INSTANCE to resume a paused or suspended workload.")
        println("Append --execution EXECUTION to VM pause, resume, or stop to require the selected activation.")
        println("Use host-capabilities [SOCKET] to report the host's KVM, libvirt, TPM, UEFI, virtiofs and display facilities.")
        println("Use integrated-quadlet SPEC.json [--install] to render or install a systemd unit for an integrated container; use integrated-adopt NAME COMPARTMENT_ID to enroll it once started.")
        println("Use integrated-create SPEC.json COMPARTMENT_ID to create and enroll a distrobox-style container that shares only what the spec lists.")
        println("Use compose-enroll PROJECT [--dry-run] to enroll a Compose project's containers as one group, in start order.")
        println("Use snapshot-create|snapshot-list|snapshot-delete COMPARTMENT_ID [NAME] for committed Podman images or libvirt internal snapshots; snapshot-revert COMPARTMENT_ID NAME --confirm for a VM.")
        println("Use $MEMORY_PLAN [SOCKET] COMPARTMENT_ID MIB to preview a persistent finite memory-cap increase.")
        println("Use $MEMORY_APPLY [SOCKET] COMPARTMENT_ID MIB TOKEN $PERSISTENT_MEMORY_CONFIRMATION after approving persistence.")
        println("Use $CPU_PLAN [SOCKET] COMPARTMENT_ID SHARES to preview a persistent Podman CPU-share change.")
        println("Use $CPU_APPLY [SOCKET] COMPARTMENT_ID SHARES TOKEN $PERSISTENT_CPU_CONFIRMATION after approving persistence.")
        println("Use $COMPARTMENT_RESOURCE_OBSERVATIONS [SOCKET] COMPARTMENT_ID to read execution-bound Podman cgroup accounting.")
        println("Use $RESOURCE_OBSERVATIONS [SOCKET] to read the current daemon cgroup accounting, without managing workloads.")
        println("Use $RESOURCE_POLICY_PREVIEW [SOCKET] KIND VISIBILITY BACKGROUND_POLICY CPU_PRESSURE MEMORY_PRESSURE to preview advisory resource policy without changing a workload.")
        println("Use compartment-metrics for a CPU, memory and process reading of each enrolled workload, and compartment-events [SECONDS] for recent container events.")
        println("Use image-trust IMAGE to show what your container signature policy requires before an image is fetched.")
        println("Use docker-context install [NAME] to add a Docker context for your rootless Podman socket; use podman-socket status|enable for its user unit.")
        println("Use docker-compat to report Docker-compatible sockets and who serves each; use compose-projects to group Compose containers by project.")
        println("Use vm-define SPEC.json to create the disks and define a stopped VM on the spec's libvirt connection (session by default, qemu:///system with the spec's \"connection\":\"SYSTEM\", using your own libvirt authorization); enroll it afterwards with the matching backend.")
        println("Use libvirt-capabilities [SOCKET] to list guest architectures, machines and devices the user session can run, and whether each is native (KVM) or emulated; $LIBVIRT_CAPABILITIES_SYSTEM [SOCKET] asks qemu:///system instead.")
        println("Use compartment-capabilities [SOCKET] ID INSTANCE [--execution EXECUTION] to inspect runtime reachability and isolation.")
        println("Use compartment-vm-config [SOCKET] ID INSTANCE for the persistent VM configuration summary.")
        println("Use compartment-execution-current ID UUID EXECUTION to confirm a live VM viewer's execution.")
        println("Use compartment-display [SOCKET] ID UUID [--execution EXECUTION] to preview the active enrolled VM display.")
        println("Use compartment-console [SOCKET] ID UUID [--execution EXECUTION] to preview serial output from an active enrolled VM.")
        println("Default inventory: \$XDG_CONFIG_HOME/mytop/compartments.json or \$HOME/.config/mytop/compartments.json.")
        println("Use reload-inventory [SOCKET] to apply the saved inventory without restarting the service.")
        println("Use check-inventory to check the configuration before starting the service.")
        println("Use discover BACKEND to list local workloads available for enrollment.")
        println("Use enroll ID NAME BACKEND INSTANCE [--require GUARANTEE]... to enroll an existing Podman container or libvirt VM.")
        println("Use set-requirements ID BACKEND INSTANCE [--require GUARANTEE]... to replace the rules for an enrolled workload.")
        println("Use set-requirements ID BACKEND INSTANCE --add GUARANTEE or --remove GUARANTEE to change one rule.")
        println("Use unenroll ID BACKEND INSTANCE to remove the matching inventory entry.")
        println("Use vm-delete ID UUID [--delete-disks] to delete a stopped VM and unlist it; its disks are kept unless asked, and only disks in the Settings page's own folder are ever deleted.")
        println("Use container-delete ID BACKEND INSTANCE to delete a stopped container and unlist it; it never forces and never removes volumes.")
        println("Use providers [SOCKET] to list the providers this service can drive (Distrobox, libvirt, Podman), each with its status and evidence.")
        println("Use compartment-enter [SOCKET] ID INSTANCE for the command that opens a shell in an enrolled container (distrobox enter for a Distrobox box).")
        println("Use compartment-distrobox [--socket SOCKET] ID INSTANCE OPERATION [DESKTOP_FILE] for native box upgrade, list-apps, export-app, or unexport-app.")
        println("Use distrobox-create SPEC.json COMPARTMENT_ID to create a Distrobox box with Distrobox and enroll it.")
        println("With no arguments, start the service and print its socket path.")
        return
    }
    try {
        when (args.firstOrNull()) {
            null -> serve(currentUserRuntime(), null, null)
            "--listen" -> {
                require(args.size == 2 || (args.size == 4 && args[2] == "--podman-container")) { USAGE }
                val runtime = currentUserRuntime()
                val containerId = args.getOrNull(3) ?: System.getenv("MYTOP_PODMAN_CONTAINER_ID")
                val backend = containerId?.let { id ->
                    require(runtime.uid != 0L) { "The Podman backend requires a non-root service user" }
                    RootlessPodman(id)
                }
                serve(runtime, Path.of(args[1]), backend)
            }
            "info" -> {
                require(args.size <= 2) { USAGE }
                val socket = args.getOrNull(1)
                when (val reply = if (socket == null) queryLinuxEngineInfo() else queryLinuxEngineInfo(Path.of(socket))) {
                    is EngineInfoReply.Info -> println(json.encodeToString(EngineInfoReply.serializer(), reply))
                    is EngineInfoReply.Unavailable -> {
                        System.err.println("rainbow-virtd: ${reply.reason}")
                        exitProcess(2)
                    }
                    is EngineInfoReply.Invalid -> error(reply.reason)
                }
            }
            "managed-container" -> {
                require(args.size <= 2) { USAGE }
                val reply = queryManagedContainer(args.getOrNull(1)?.let { Path.of(it) })
                println(json.encodeToString(ManagedContainer.serializer(), reply))
            }
            "discover" -> {
                require(args.size == 2) { "Usage: rainbow-virtd discover BACKEND" }
                val runtime = inventoryEditingUser()
                val backend = parseCompartmentBackend(args[1])
                val inventory = configuredCompartments(runtime.uid, hasLegacyContainer = false, allowMissingOverride = true)
                println(json.encodeToString(discoverWorkloads(backend, inventory)))
            }
            "enroll" -> {
                require(args.size >= 5 && (args.size - 5) % 2 == 0) {
                    "Usage: rainbow-virtd enroll ID NAME BACKEND INSTANCE [--require GUARANTEE]..."
                }
                val requirements = parseRequirements(args.drop(5))
                val runtime = inventoryEditingUser()
                val compartment = Compartment(args[1], args[2], parseCompartmentRuntime(args[3], args[4]), requirements)
                val provider = compartmentBackend(compartment.runtime)
                val inspect = provider.execute(EngineRequest.Inspect(listOf(compartment.runtime.instanceId)))
                val failure = when (inspect) {
                    is ContainerLifecycleReply.Completed -> null
                    is ContainerLifecycleReply.Invalid -> inspect.reason
                    is ContainerLifecycleReply.Unavailable -> inspect.reason
                    is ContainerLifecycleReply.Failed -> inspect.reason
                }
                require(failure == null) { "Could not verify the workload: $failure" }
                enrollCompartment(compartment, runtime.uid) { encodeCompartmentInventory(it) }
                println(json.encodeToString(InventoryEditReply(compartment.id, compartment.runtime.instanceId)))
            }
            "set-requirements" -> {
                require(args.size >= 4 && (args.size - 4) % 2 == 0) {
                    "Usage: rainbow-virtd set-requirements ID BACKEND INSTANCE [--require GUARANTEE]..."
                }
                val id = args[1].also(::validateCompartmentId)
                val expected = parseCompartmentRuntime(args[2], args[3])
                val flag = args.getOrNull(4)
                val update: (Set<CompartmentGuarantee>) -> Set<CompartmentGuarantee> =
                    if (flag == "--add" || flag == "--remove") {
                        require(args.size == 6) { "Specify exactly one rule with --add or --remove" }
                        val rule = parseRequirement(args[5])
                        val change: (Set<CompartmentGuarantee>) -> Set<CompartmentGuarantee> =
                            { current -> if (flag == "--add") current + rule else current - rule }
                        change
                    } else {
                        val requirements = parseRequirements(args.drop(4))
                        val replace: (Set<CompartmentGuarantee>) -> Set<CompartmentGuarantee> = { requirements }
                        replace
                    }
                val runtime = inventoryEditingUser()
                setCompartmentRequirements(id, expected, update, runtime.uid) { encodeCompartmentInventory(it) }
                println(json.encodeToString(InventoryEditReply(id, expected.instanceId)))
            }
            "unenroll" -> {
                require(args.size == 4) { "Usage: rainbow-virtd unenroll ID BACKEND INSTANCE" }
                val runtime = inventoryEditingUser()
                val id = args[1].also(::validateCompartmentId)
                val expected = parseCompartmentRuntime(args[2], args[3])
                unenrollCompartment(id, expected, runtime.uid) { encodeCompartmentInventory(it) }
                println(json.encodeToString(InventoryEditReply(id, expected.instanceId)))
            }
            "container-delete" -> {
                require(args.size == 4) { "Usage: rainbow-virtd container-delete ID BACKEND INSTANCE" }
                val runtime = inventoryEditingUser()
                val id = args[1].also(::validateCompartmentId)
                val expected = parseCompartmentRuntime(args[2], args[3])
                require(expected.backend.isPodmanFamily) { "Only containers can be deleted here; a VM is removed from the list and its disks are kept." }
                val reply = ContainerDeleter(
                    run = { command -> runProvider(command, null, 120, 4096, listOf("CONTAINER_HOST", "CONTAINER_CONNECTION")) },
                    distrobox = findDistrobox(RealHost),
                    unenroll = {
                        try {
                            unenrollCompartment(id, expected, runtime.uid) { encodeCompartmentInventory(it) }
                            null
                        } catch (error: RuntimeException) {
                            error.message ?: "It could not be taken out of the list."
                        }
                    },
                ).delete(id, expected.instanceId)
                println(json.encodeToString(ContainerDeleteReply.serializer(), reply))
                if (reply !is ContainerDeleteReply.Deleted) exitProcess(2)
            }
            "vm-delete" -> {
                require(args.size in 3..4 && (args.size == 3 || args[3] == "--delete-disks")) { "Usage: rainbow-virtd vm-delete ID UUID [--delete-disks]" }
                val runtime = inventoryEditingUser()
                val id = args[1].also(::validateCompartmentId)
                // The enrolled kind says which libvirt connection the VM is on; a UUID alone never picks one.
                // Never guessed: an ID that is not an enrolled VM is refused rather than assumed to be a session VM.
                val enrolledBackend = configuredCompartments(runtime.uid, hasLegacyContainer = false, allowMissingOverride = true)
                    .firstOrNull { it.id == id }?.runtime?.backend?.takeIf { it.isLibvirt }
                    ?: throw IllegalArgumentException("No enrolled VM with ID $id")
                val expected = CompartmentRuntime(enrolledBackend, args[2])
                val dataHome = System.getenv("XDG_DATA_HOME")?.takeIf { it.startsWith("/") } ?: (System.getProperty("user.home") + "/.local/share")
                val reply = VmDeleter(
                    run = { command -> runProvider(command, null, 60, 4096) },
                    unenroll = {
                        try {
                            unenrollCompartment(id, expected, runtime.uid) { encodeCompartmentInventory(it) }
                            null
                        } catch (error: RuntimeException) {
                            error.message ?: "It could not be taken out of the list."
                        }
                    },
                    connection = enrolledBackend.libvirtConnection!!,
                ).delete(id, expected.instanceId, args.size == 4, "$dataHome/lavender-containers/disks")
                println(json.encodeToString(VmDeleteReply.serializer(), reply))
                if (reply !is VmDeleteReply.Deleted) exitProcess(2)
            }
            "check-inventory" -> {
                require(args.size == 1) { USAGE }
                val runtime = currentUserRuntime()
                val compartments = configuredCompartments(runtime.uid, System.getenv("MYTOP_PODMAN_CONTAINER_ID") != null)
                encodeCompartmentInventory(compartments)
                println("Inventory valid: ${compartments.size} compartments.")
            }
            "reload-inventory" -> {
                require(args.size <= 2) { USAGE }
                val runtime = currentUserRuntime()
                val socket = args.getOrNull(1)?.let { Path.of(it) } ?: runtime.path.resolve(SERVICE_SOCKET)
                val record = exchange(runtime, socket, "reload-inventory", 5_000_000_000L, MAX_STATUS_REPLY_BYTES)
                val reply = try {
                    json.decodeFromString(InventoryReloadReply.serializer(), record)
                } catch (error: kotlinx.serialization.SerializationException) {
                    throw UnconfirmedAgentReply("The container service returned an invalid inventory reload reply", error)
                }
                println(json.encodeToString(InventoryReloadReply.serializer(), reply))
                if (reply is InventoryReloadReply.Rejected) exitProcess(2)
            }
            MEMORY_PLAN, MEMORY_APPLY -> {
                val count = if (args[0] == MEMORY_PLAN) 2 else 4
                require(args.size in count + 1..count + 2) {
                    "Usage: $MEMORY_PLAN [SOCKET] ID MIB or $MEMORY_APPLY [SOCKET] ID MIB TOKEN $PERSISTENT_MEMORY_CONFIRMATION"
                }
                val command = (listOf(args[0]) + args.takeLast(count)).joinToString(" ")
                requireNotNull(parseMemoryRequest(command)) { "Invalid memory limit or missing explicit persistence confirmation" }
                val runtime = currentUserRuntime()
                val socket = if (args.size == count + 2) Path.of(args[1]) else runtime.path.resolve(SERVICE_SOCKET)
                val record = exchange(runtime, socket, command, 60_000_000_000L)
                val reply = try {
                    json.decodeFromString(PersistentMemoryReply.serializer(), record)
                } catch (error: kotlinx.serialization.SerializationException) {
                    throw UnconfirmedAgentReply("The service did not confirm the memory-limit request; inspect before retrying", error)
                }
                println(json.encodeToString(PersistentMemoryReply.serializer(), reply))
                when (reply) {
                    is PersistentMemoryReply.Rejected -> exitProcess(2)
                    is PersistentMemoryReply.Unknown -> exitProcess(3)
                    else -> Unit
                }
            }
            CPU_PLAN, CPU_APPLY -> {
                val count = if (args[0] == CPU_PLAN) 2 else 4
                require(args.size in count + 1..count + 2) {
                    "Usage: $CPU_PLAN [SOCKET] ID SHARES or $CPU_APPLY [SOCKET] ID SHARES TOKEN $PERSISTENT_CPU_CONFIRMATION"
                }
                val command = (listOf(args[0]) + args.takeLast(count)).joinToString(" ")
                requireNotNull(parseCpuRequest(command)) { "Invalid CPU shares or missing explicit persistence confirmation" }
                val runtime = currentUserRuntime()
                val socket = if (args.size == count + 2) Path.of(args[1]) else runtime.path.resolve(SERVICE_SOCKET)
                val record = exchange(runtime, socket, command, 60_000_000_000L)
                val reply = try {
                    json.decodeFromString(PersistentCpuReply.serializer(), record)
                } catch (error: kotlinx.serialization.SerializationException) {
                    throw UnconfirmedAgentReply("The service did not confirm the CPU-share request; inspect before retrying", error)
                }
                println(json.encodeToString(PersistentCpuReply.serializer(), reply))
                when (reply) {
                    is PersistentCpuReply.Rejected -> exitProcess(2)
                    is PersistentCpuReply.Unknown -> exitProcess(3)
                    else -> Unit
                }
            }
            COMPARTMENT_RESOURCE_OBSERVATIONS -> {
                require(args.size in 2..3) { "Usage: rainbow-virtd $COMPARTMENT_RESOURCE_OBSERVATIONS [SOCKET] COMPARTMENT_ID" }
                val id = requireNotNull(resourceCompartmentId("$COMPARTMENT_RESOURCE_OBSERVATIONS ${args.last()}")) {
                    "Invalid compartment ID"
                }
                val runtime = currentUserRuntime()
                val socket = if (args.size == 3) Path.of(args[1]) else runtime.path.resolve(SERVICE_SOCKET)
                val record = exchange(runtime, socket, "$COMPARTMENT_RESOURCE_OBSERVATIONS $id", 12_000_000_000L)
                val reply = try {
                    json.decodeFromString(CompartmentResourceObservationReply.serializer(), record)
                } catch (error: kotlinx.serialization.SerializationException) {
                    throw UnconfirmedAgentReply("The service did not return compartment resource observations", error)
                }
                if (reply is CompartmentResourceObservationReply.BoundReadings && reply.compartmentId != id) {
                    throw UnconfirmedAgentReply("The service returned a different compartment")
                }
                println(json.encodeToString(CompartmentResourceObservationReply.serializer(), reply))
                if (reply is CompartmentResourceObservationReply.Unavailable) exitProcess(2)
            }
            RESOURCE_OBSERVATIONS -> {
                require(args.size <= 2) { USAGE }
                val runtime = currentUserRuntime()
                val socket = args.getOrNull(1)?.let { Path.of(it) } ?: runtime.path.resolve(SERVICE_SOCKET)
                val record = exchange(runtime, socket, RESOURCE_OBSERVATIONS, IO_TIMEOUT_NS)
                val reply = try {
                    json.decodeFromString(ResourceObservationReport.serializer(), record)
                } catch (error: kotlinx.serialization.SerializationException) {
                    throw UnconfirmedAgentReply("The service did not return resource observations", error)
                }
                println(json.encodeToString(ResourceObservationReport.serializer(), reply))
            }
            RESOURCE_POLICY_PREVIEW -> {
                require(args.size in 6..7) {
                    "Usage: rainbow-virtd $RESOURCE_POLICY_PREVIEW [SOCKET] KIND VISIBILITY BACKGROUND_POLICY CPU_PRESSURE MEMORY_PRESSURE"
                }
                val runtime = currentUserRuntime()
                val socket = if (args.size == 7) Path.of(args[1]) else runtime.path.resolve(SERVICE_SOCKET)
                val command = (listOf(RESOURCE_POLICY_PREVIEW) + args.takeLast(5)).joinToString(" ")
                val scenario = requireNotNull(parseResourcePolicyScenario(command)) { "Invalid resource policy scenario" }
                val record = exchange(runtime, socket, command, IO_TIMEOUT_NS)
                val reply = try {
                    json.decodeFromString(ResourcePolicyReply.serializer(), record)
                } catch (error: kotlinx.serialization.SerializationException) {
                    throw UnconfirmedAgentReply("The service did not return a resource policy preview", error)
                }
                if (reply is ResourcePolicyReply.Preview && reply.scenario != scenario) {
                    throw UnconfirmedAgentReply("The service returned a different resource policy scenario")
                }
                println(json.encodeToString(ResourcePolicyReply.serializer(), reply))
                if (reply is ResourcePolicyReply.Invalid) exitProcess(1)
            }
            "compartment-statuses" -> {
                require(args.size <= 2) { USAGE }
                val runtime = currentUserRuntime()
                val socket = args.getOrNull(1)?.let { Path.of(it) } ?: runtime.path.resolve(SERVICE_SOCKET)
                val record = exchange(runtime, socket, "compartment-statuses", 10_000_000_000L, MAX_STATUS_REPLY_BYTES)
                val states = try {
                    json.decodeFromString<List<CompartmentStatus>>(record)
                } catch (error: kotlinx.serialization.SerializationException) {
                    throw UnconfirmedAgentReply("The container service returned an invalid workload status list", error)
                }
                println(json.encodeToString(states))
            }
            "compartments" -> {
                require(args.size <= 2) { USAGE }
                val runtime = currentUserRuntime()
                val socket = args.getOrNull(1)?.let { Path.of(it) } ?: runtime.path.resolve(SERVICE_SOCKET)
                val entries = json.decodeFromString<List<Compartment>>(exchange(runtime, socket, "compartments", IO_TIMEOUT_NS))
                println(json.encodeToString(entries))
            }
            "compartment-execution-current" -> {
                require(args.size == 4) { "Specify one compartment ID, VM UUID, and execution ID" }
                validateCompartmentId(args[1])
                CompartmentRuntime(CompartmentBackend.LIBVIRT_QEMU_SESSION, args[2])
                require(isContainerId(args[3])) { "Use the full execution ID from the previous report" }
                val runtime = currentUserRuntime()
                when (exchange(runtime, runtime.path.resolve(SERVICE_SOCKET), args.joinToString(" "), 4_000_000_000L)) {
                    "current" -> Unit
                    "unavailable" -> exitProcess(2)
                    else -> throw UnconfirmedAgentReply("The container agent did not confirm the VM execution")
                }
            }
            "integrated-quadlet" -> {
                require(args.size in 2..3 && (args.size == 2 || args[2] == "--install")) {
                    "Usage: rainbow-virtd integrated-quadlet SPEC.json [--install]"
                }
                val runtime = inventoryEditingUser()
                val specPath = Path.of(args[1])
                require(Files.isRegularFile(specPath) && Files.size(specPath) <= 64 * 1024) { "Use a spec file of at most 64 KiB" }
                val spec = json.decodeFromString(IntegratedSpec.serializer(), Files.readString(specPath))
                val session = SessionFacts(
                    runtime.uid, System.getProperty("user.home"), runtime.path.toString(),
                    System.getenv("WAYLAND_DISPLAY")?.takeIf { !it.contains('/') },
                )
                val configHome = System.getenv("XDG_CONFIG_HOME")?.takeIf { it.startsWith("/") }?.let { Path.of(it) }
                    ?: Path.of(session.home, ".config")
                val reply = quadletForSpec(
                    spec, session, configHome, install = args.size == 3,
                    hostReady = integratedHostRequirements(probeHostCapabilities(), readContainersPolicy(RealHost)),
                )
                println(json.encodeToString(QuadletReply.serializer(), reply))
                if (reply is QuadletReply.Refused) exitProcess(2)
            }
            "integrated-adopt" -> {
                require(args.size == 3) { "Usage: rainbow-virtd integrated-adopt NAME COMPARTMENT_ID" }
                val runtime = inventoryEditingUser()
                val reply = adoptIntegratedContainer(
                    args[1], args[2],
                    run = { command -> runProvider(command, null, 20, 4096, listOf("CONTAINER_HOST", "CONTAINER_CONNECTION")) },
                    enroll = { compartment ->
                        try {
                            val inspect = compartmentBackend(compartment.runtime).execute(EngineRequest.Inspect(listOf(compartment.runtime.instanceId)))
                            if (inspect !is ContainerLifecycleReply.Completed) "Could not verify the container."
                            else {
                                enrollCompartment(compartment, runtime.uid) { encodeCompartmentInventory(it) }
                                null
                            }
                        } catch (error: IllegalArgumentException) {
                            error.message ?: "Could not enroll the container."
                        }
                    },
                )
                println(json.encodeToString(IntegratedCreateReply.serializer(), reply))
                if (reply !is IntegratedCreateReply.Created) exitProcess(2)
            }
            "integrated-create" -> {
                require(args.size == 3) { "Usage: rainbow-virtd integrated-create SPEC.json COMPARTMENT_ID" }
                val runtime = inventoryEditingUser()
                val specPath = Path.of(args[1])
                require(Files.isRegularFile(specPath) && Files.size(specPath) <= 64 * 1024) { "Use a spec file of at most 64 KiB" }
                val spec = json.decodeFromString(IntegratedSpec.serializer(), Files.readString(specPath))
                val session = SessionFacts(
                    runtime.uid, System.getProperty("user.home"), runtime.path.toString(),
                    System.getenv("WAYLAND_DISPLAY")?.takeIf { !it.contains('/') },
                )
                val reply = IntegratedProvisioner(
                    run = { command -> runProvider(command, null, 120, 4096, listOf("CONTAINER_HOST", "CONTAINER_CONNECTION")) },
                    enroll = { compartment ->
                        try {
                            val inspect = compartmentBackend(compartment.runtime).execute(EngineRequest.Inspect(listOf(compartment.runtime.instanceId)))
                            if (inspect !is ContainerLifecycleReply.Completed) "Could not verify the new container."
                            else {
                                enrollCompartment(compartment, runtime.uid) { encodeCompartmentInventory(it) }
                                null
                            }
                        } catch (error: IllegalArgumentException) {
                            error.message ?: "Could not enroll the container."
                        }
                    },
                ).create(spec, args[2], session, integratedHostRequirements(probeHostCapabilities(), readContainersPolicy(RealHost)))
                println(json.encodeToString(IntegratedCreateReply.serializer(), reply))
                if (reply !is IntegratedCreateReply.Created) exitProcess(2)
            }
            "distrobox-create" -> {
                require(args.size == 3) { "Usage: rainbow-virtd distrobox-create SPEC.json COMPARTMENT_ID" }
                val runtime = inventoryEditingUser()
                val specPath = Path.of(args[1])
                require(Files.isRegularFile(specPath) && Files.size(specPath) <= 64 * 1024) { "Use a spec file of at most 64 KiB" }
                val spec = json.decodeFromString(DistroboxSpec.serializer(), Files.readString(specPath))
                val policy = readContainersPolicy(RealHost)
                val reply = DistroboxProvisioner(
                    distrobox = findDistrobox(RealHost),
                    engine = distroboxEngine(RealHost),
                    query = { command -> runProvider(command, null, 30, 4096, listOf("CONTAINER_HOST", "CONTAINER_CONNECTION")) },
                    runLong = ::runQuietly,
                    enroll = { compartment ->
                        try {
                            enrollCompartment(compartment, runtime.uid) { encodeCompartmentInventory(it) }
                            null
                        } catch (error: IllegalArgumentException) {
                            error.message ?: "Could not enroll the box."
                        }
                    },
                ).create(spec, args[2]) { request ->
                    val trust = imageTrust(request.image, policy)
                    if (mayFetch(trust, request.acceptUnverifiedImage)) null
                    else "Image ${request.image}: ${trust.detail}. Set acceptUnverifiedImage to fetch it anyway, or pull a signed image first."
                }
                println(json.encodeToString(IntegratedCreateReply.serializer(), reply))
                if (reply !is IntegratedCreateReply.Created) exitProcess(2)
            }
            "providers" -> {
                require(args.size <= 2) { "Usage: rainbow-virtd providers [SOCKET]" }
                val runtime = currentUserRuntime()
                val socket = args.getOrNull(1)?.let { Path.of(it) } ?: runtime.path.resolve(SERVICE_SOCKET)
                val record = exchange(runtime, socket, "providers", 25_000_000_000L)
                val reply = try {
                    json.decodeFromString(ProvidersReply.serializer(), record)
                } catch (error: kotlinx.serialization.SerializationException) {
                    throw UnconfirmedAgentReply("The container service returned an invalid providers reply", error)
                }
                println(json.encodeToString(ProvidersReply.serializer(), reply))
                if (reply is ProvidersReply.Unavailable) exitProcess(2)
            }
            "compartment-enter" -> {
                require(args.size in 3..4) { "Usage: rainbow-virtd compartment-enter [SOCKET] ID INSTANCE" }
                val id = args[args.size - 2].also(::validateCompartmentId)
                val instanceId = args.last().also(::validateRuntimeId)
                val runtime = currentUserRuntime()
                val socket = if (args.size == 4) Path.of(args[1]) else runtime.path.resolve(SERVICE_SOCKET)
                val record = exchange(runtime, socket, "compartment-enter $id $instanceId", 13_000_000_000L)
                val reply = try {
                    json.decodeFromString(CompartmentEnterReply.serializer(), record)
                } catch (error: kotlinx.serialization.SerializationException) {
                    throw UnconfirmedAgentReply("The container service returned an invalid enter reply", error)
                }
                println(json.encodeToString(CompartmentEnterReply.serializer(), reply))
                if (reply is CompartmentEnterReply.Unavailable) exitProcess(2)
            }
            "compartment-distrobox" -> {
                // Pass socket explicitly with --socket; operation and optional literal desktop path are positional.
                val explicitSocket = args.getOrNull(1) == "--socket"
                val positional = args.drop(if (explicitSocket) 3 else 1)
                require(positional.size in 3..4) { "Usage: rainbow-virtd compartment-distrobox [--socket SOCKET] ID INSTANCE OPERATION [DESKTOP_FILE]" }
                validateCompartmentId(positional[0])
                validateRuntimeId(positional[1])
                require(positional[2] in setOf("upgrade", "list-apps", "export-app", "unexport-app"))
                require(positional.getOrNull(3)?.let(::validDistroboxDesktopPath) != false) { "Use an exact guest desktop file" }
                val runtime = currentUserRuntime()
                val socket = if (explicitSocket) Path.of(args[2]) else runtime.path.resolve(SERVICE_SOCKET)
                val record = exchange(runtime, socket, "compartment-distrobox " + positional.joinToString(" "), 70_000_000_000L)
                val reply = json.decodeFromString(CompartmentDistroboxReply.serializer(), record)
                println(json.encodeToString(CompartmentDistroboxReply.serializer(), reply))
                if (reply is CompartmentDistroboxReply.Unavailable) exitProcess(2)
            }
            "compose-enroll" -> {
                require(args.size in 2..3 && (args.size == 2 || args[2] == "--dry-run")) {
                    "Usage: rainbow-virtd compose-enroll PROJECT [--dry-run]"
                }
                val runtime = inventoryEditingUser()
                val projects = (discoverComposeProjects() as? ComposeProjectsReply.Projects)?.projects
                    ?: throw IllegalStateException("Podman could not list the Compose containers")
                val project = projects.firstOrNull { it.name == args[1] }
                    ?: throw IllegalArgumentException("No Compose project named ${args[1]} has containers")
                val current = configuredCompartments(runtime.uid, hasLegacyContainer = false, allowMissingOverride = true)
                val plan = composeEnrollmentPlan(project, current)
                if (args.size == 2) {
                    for (compartment in plan.enroll) {
                        val inspect = compartmentBackend(compartment.runtime).execute(EngineRequest.Inspect(listOf(compartment.runtime.instanceId)))
                        require(inspect is ContainerLifecycleReply.Completed) { "Could not verify ${compartment.id}; nothing further was enrolled" }
                        enrollCompartment(compartment, runtime.uid) { encodeCompartmentInventory(it) }
                    }
                }
                println(json.encodeToString(ComposeEnrollmentPlan.serializer(), plan))
            }
            "snapshot-create", "snapshot-list", "snapshot-delete", "snapshot-revert" -> {
                val verb = args[0].removePrefix("snapshot-")
                val needsName = verb != "list"
                val confirm = verb == "revert" && args.lastOrNull() == "--confirm"
                val positional = if (confirm) args.dropLast(1) else args.toList()
                require(positional.size == if (needsName) 3 else 2) { "Usage: rainbow-virtd ${args[0]} COMPARTMENT_ID${if (needsName) " NAME" else ""}${if (verb == "revert") " --confirm" else ""}" }
                val runtime = inventoryEditingUser()
                val compartment = configuredCompartments(runtime.uid, hasLegacyContainer = false, allowMissingOverride = true)
                    .firstOrNull { it.id == positional[1] } ?: throw IllegalArgumentException("No compartment with ID ${positional[1]}")
                val name = positional.getOrNull(2).orEmpty()
                val reply: SnapshotReply = if (compartment.runtime.backend.isPodmanFamily) {
                    require(verb != "revert") { "Podman snapshots are images: create a new container from the snapshot instead of reverting" }
                    val podman = PodmanSnapshots { command -> runProvider(command, null, 600, 64 * 1024, listOf("CONTAINER_HOST", "CONTAINER_CONNECTION")) }
                    when (verb) {
                        "create" -> podman.create(compartment, name)
                        "list" -> podman.list(compartment.id)
                        else -> podman.delete(compartment.id, name)
                    }
                } else {
                    val vm = LibvirtSnapshots(compartment.runtime.backend.libvirtConnection ?: LibvirtConnection.SESSION) { command, stdin -> runProvider(command, stdin, 600, 64 * 1024) }
                    val uuid = compartment.runtime.instanceId
                    when (verb) {
                        "create" -> vm.create(uuid, name, "Mytop snapshot of ${compartment.id}")
                        "list" -> vm.list(uuid)
                        "delete" -> vm.delete(uuid, name)
                        else -> vm.revert(uuid, name, confirm)
                    }
                }
                println(json.encodeToString(SnapshotReply.serializer(), reply))
                if (reply is SnapshotReply.Refused || reply is SnapshotReply.Failed) exitProcess(2)
            }
            "compartment-metrics", "compartment-events" -> {
                require(args.size <= 2) { "Usage: rainbow-virtd ${args[0]}${if (args[0] == "compartment-events") " [SECONDS]" else ""}" }
                val runtime = inventoryEditingUser()
                val enrolled = configuredCompartments(runtime.uid, hasLegacyContainer = false, allowMissingOverride = true)
                val observer = WorkloadObserver { command -> runProvider(command, null, 30, 512 * 1024, listOf("CONTAINER_HOST", "CONTAINER_CONNECTION")) }
                val reply = if (args[0] == "compartment-metrics") {
                    observer.metrics(enrolled)
                } else {
                    observer.events(enrolled, args.getOrNull(1)?.toIntOrNull() ?: 600)
                }
                println(json.encodeToString(MetricsReply.serializer(), reply))
                if (reply is MetricsReply.Failed) exitProcess(2)
            }
            "image-trust" -> {
                require(args.size == 2) { "Usage: rainbow-virtd image-trust IMAGE" }
                println(json.encodeToString(ImageTrust.serializer(), imageTrust(args[1], readContainersPolicy(RealHost))))
            }
            "docker-context" -> {
                require(args.size in 2..3 && args[1] == "install") { "Usage: rainbow-virtd docker-context install [NAME]" }
                val runtime = inventoryEditingUser()
                val reply = installDockerContext(
                    Path.of(System.getProperty("user.home")), runtime.path.toString(), args.getOrNull(2) ?: "mytop-podman",
                )
                println(json.encodeToString(ContextInstallReply.serializer(), reply))
                if (reply is ContextInstallReply.Refused) exitProcess(2)
            }
            "podman-socket" -> {
                require(args.size == 2 && args[1] in setOf("status", "enable")) { "Usage: rainbow-virtd podman-socket status|enable" }
                val supervisor = PodmanSocketSupervisor(currentUserRuntime().uid)
                if (args[1] == "enable") {
                    val failure = supervisor.enable()
                    if (failure != null) {
                        System.err.println("rainbow-virtd: $failure")
                        exitProcess(2)
                    }
                }
                println(json.encodeToString(PodmanSocketStatus.serializer(), supervisor.status()))
            }
            "docker-compat" -> {
                require(args.size == 1) { "Usage: rainbow-virtd docker-compat" }
                println(json.encodeToString(DockerCompatReport.serializer(), probeDockerCompat(RealHost)))
            }
            "compose-projects" -> {
                require(args.size == 1) { "Usage: rainbow-virtd compose-projects" }
                val reply = discoverComposeProjects()
                println(json.encodeToString(ComposeProjectsReply.serializer(), reply))
                if (reply is ComposeProjectsReply.Unavailable) exitProcess(2)
            }
            "vm-define" -> {
                require(args.size == 2) { "Usage: rainbow-virtd vm-define SPEC.json" }
                val specPath = Path.of(args[1])
                require(Files.isRegularFile(specPath) && Files.size(specPath) <= 64 * 1024) { "Use a VM spec file of at most 64 KiB" }
                val spec = json.decodeFromString(VmSpec.serializer(), Files.readString(specPath))
                // The spec names its connection and nothing else decides it: session and system are separate managers
                // and separate probes, so a system request can only be defined on, or refused by, qemu:///system.
                val reply = VmProvisioner(
                    RealDiskFiles,
                    LibvirtDomainManager(spec.connection),
                    runCommand = { command -> runProvider(command, null, seconds = 600, maxBytes = 4096).exitCode == 0 },
                ).define(spec, probeHostCapabilities(), probeLibvirt(spec.connection))
                println(json.encodeToString(VmDefineReply.serializer(), reply))
                if (reply !is VmDefineReply.Defined) exitProcess(2)
            }
            "libvirt-capabilities", LIBVIRT_CAPABILITIES_SYSTEM -> {
                require(args.size <= 2) { "Usage: rainbow-virtd ${args[0]} [SOCKET]" }
                val expected = if (args[0] == LIBVIRT_CAPABILITIES_SYSTEM) LibvirtConnection.SYSTEM else LibvirtConnection.SESSION
                val runtime = currentUserRuntime()
                val socket = args.getOrNull(1)?.let { Path.of(it) } ?: runtime.path.resolve(SERVICE_SOCKET)
                val record = exchange(runtime, socket, args[0], 25_000_000_000L)
                val reply = try {
                    json.decodeFromString(LibvirtCapabilityReply.serializer(), record)
                } catch (error: kotlinx.serialization.SerializationException) {
                    throw UnconfirmedAgentReply("The container service returned an invalid libvirt capability reply", error)
                }
                // A report for the other connection is never relayed as this one's.
                if (reply is LibvirtCapabilityReply.Report && reply.report.connection != expected) {
                    throw UnconfirmedAgentReply("The service answered for ${reply.report.connection.uri}, not ${expected.uri}")
                }
                println(json.encodeToString(LibvirtCapabilityReply.serializer(), reply))
                if (reply is LibvirtCapabilityReply.Unavailable) exitProcess(2)
            }
            "host-capabilities" -> {
                require(args.size <= 2) { "Usage: rainbow-virtd host-capabilities [SOCKET]" }
                val runtime = currentUserRuntime()
                val socket = args.getOrNull(1)?.let { Path.of(it) } ?: runtime.path.resolve(SERVICE_SOCKET)
                val record = exchange(runtime, socket, "host-capabilities", IO_TIMEOUT_NS)
                val reply = try {
                    json.decodeFromString(HostCapabilityReply.serializer(), record)
                } catch (error: kotlinx.serialization.SerializationException) {
                    throw UnconfirmedAgentReply("The container service returned an invalid host capability reply", error)
                }
                println(json.encodeToString(HostCapabilityReply.serializer(), reply))
                if (reply is HostCapabilityReply.Unavailable) exitProcess(2)
            }
            "compartment-capabilities" -> {
                val hasExecution = args.size >= 5 && args[args.lastIndex - 1] == "--execution"
                val positionalCount = if (hasExecution) args.size - 2 else args.size
                require(positionalCount in 3..4) { "Specify a compartment ID and expected runtime ID, optionally preceded by the socket path" }
                val id = args[positionalCount - 2].also(::validateCompartmentId)
                val instanceId = args[positionalCount - 1].also(::validateRuntimeId)
                val executionId = if (hasExecution) args.last().also {
                    require(isContainerId(it)) { "Use the full execution ID from the previous capabilities report" }
                } else null
                val runtime = currentUserRuntime()
                val socket = if (positionalCount == 4) Path.of(args[1]) else runtime.path.resolve(SERVICE_SOCKET)
                val command = listOfNotNull("compartment-capabilities", id, instanceId, executionId).joinToString(" ")
                val record = exchange(runtime, socket, command, 13_000_000_000L)
                val reply = try {
                    json.decodeFromString(CompartmentCapabilitiesReply.serializer(), record)
                } catch (error: kotlinx.serialization.SerializationException) {
                    throw UnconfirmedAgentReply("The container service returned an invalid capabilities reply", error)
                }
                if (reply is CompartmentCapabilitiesReply.Report &&
                    (reply.compartmentId != id || reply.capabilities.runtime.instanceId != instanceId ||
                        (executionId != null && reply.executionId != executionId))
                ) {
                    throw UnconfirmedAgentReply("The agent reported on a different compartment, runtime, or execution")
                }
                println(json.encodeToString(CompartmentCapabilitiesReply.serializer(), reply))
                if (reply is CompartmentCapabilitiesReply.Unavailable) exitProcess(2)
            }
            "compartment-vm-config" -> {
                require(args.size in 3..4) { "Usage: rainbow-virtd compartment-vm-config [SOCKET] ID INSTANCE" }
                val id = args[args.size - 2].also(::validateCompartmentId)
                val uuid = CompartmentRuntime(CompartmentBackend.LIBVIRT_QEMU_SESSION, args.last()).instanceId
                val runtime = currentUserRuntime()
                val socket = if (args.size == 4) Path.of(args[1]) else runtime.path.resolve(SERVICE_SOCKET)
                val record = exchange(runtime, socket, "compartment-vm-config $id $uuid", 13_000_000_000L)
                val reply = try {
                    json.decodeFromString(CompartmentVmConfigurationReply.serializer(), record)
                } catch (error: kotlinx.serialization.SerializationException) {
                    throw UnconfirmedAgentReply("The container service returned an invalid VM configuration reply", error)
                }
                if (reply is CompartmentVmConfigurationReply.Report && (reply.compartmentId != id || reply.instanceId != uuid)) {
                    throw UnconfirmedAgentReply("The agent returned a different VM configuration")
                }
                println(json.encodeToString(CompartmentVmConfigurationReply.serializer(), reply))
                if (reply is CompartmentVmConfigurationReply.Unavailable) exitProcess(2)
            }
            "compartment-display", "compartment-console" -> {
                val hasExecution = args.size >= 5 && args[args.lastIndex - 1] == "--execution"
                val positionalCount = if (hasExecution) args.size - 2 else args.size
                require(positionalCount in 3..4) { "Specify a compartment ID and expected VM UUID, optionally preceded by the socket path" }
                val id = args[positionalCount - 2].also(::validateCompartmentId)
                val instanceId = CompartmentRuntime(CompartmentBackend.LIBVIRT_QEMU_SESSION, args[positionalCount - 1]).instanceId
                val executionId = if (hasExecution) args.last().also {
                    require(isContainerId(it)) { "Use the full execution ID from the previous capabilities report" }
                } else null
                val runtime = currentUserRuntime()
                val socket = if (positionalCount == 4) Path.of(args[1]) else runtime.path.resolve(SERVICE_SOCKET)
                val display = args[0] == "compartment-display"
                val command = listOfNotNull(args[0], id, instanceId, executionId).joinToString(" ")
                // Every preview observes the VM before and after reading from libvirt.
                val limit = if (display) MAX_DISPLAY_REPLY_BYTES else MAX_REPLY_BYTES
                val record = exchange(runtime, socket, command, VM_PREVIEW_REPLY_TIMEOUT_NS, limit)
                if (display) {
                    val reply = try {
                        json.decodeFromString(DisplayPreviewReply.serializer(), record)
                    } catch (error: kotlinx.serialization.SerializationException) {
                        throw UnconfirmedAgentReply("The container service returned an invalid display reply", error)
                    }
                    if (reply is DisplayPreviewReply.Captured &&
                        (reply.compartmentId != id || reply.instanceId != instanceId || reply.mimeType !in supportedDisplayFormats)
                    ) {
                        throw UnconfirmedAgentReply("The agent returned a different VM or unsupported display image")
                    }
                    if (reply is DisplayPreviewReply.Captured && executionId != null && reply.executionId != executionId) {
                        throw UnconfirmedAgentReply("The agent did not confirm the selected VM execution for the display preview")
                    }
                    println(record)
                    if (reply is DisplayPreviewReply.Unavailable) exitProcess(2)
                } else {
                    val reply = try {
                        json.decodeFromString(SerialConsoleReply.serializer(), record)
                    } catch (error: kotlinx.serialization.SerializationException) {
                        throw UnconfirmedAgentReply("The container service returned an invalid console reply", error)
                    }
                    if (reply is SerialConsoleReply.Captured && (reply.compartmentId != id || reply.instanceId != instanceId)) {
                        throw UnconfirmedAgentReply("The agent returned output for a different compartment or VM")
                    }
                    if (reply is SerialConsoleReply.Captured && executionId != null && reply.executionId != executionId) {
                        throw UnconfirmedAgentReply("The agent did not confirm the selected VM execution for the serial preview")
                    }
                    println(json.encodeToString(SerialConsoleReply.serializer(), reply))
                    if (reply is SerialConsoleReply.Unavailable) exitProcess(2)
                }
            }
            "compartment-start", "compartment-inspect", "compartment-stop", "compartment-pause", "compartment-resume" -> {
                val hasExecution = args.size >= 6 && args[args.lastIndex - 1] == "--execution"
                val instanceEnd = if (hasExecution) args.size - 2 else args.size
                val hasInstance = instanceEnd >= 4 && args[instanceEnd - 2] == "--instance"
                val instanceId = if (hasInstance) args[instanceEnd - 1].also(::validateRuntimeId) else null
                val operation = args[0].removePrefix("compartment-")
                val execution = if (hasExecution) args.last().also {
                    require(operation in setOf("pause", "resume", "stop") && hasInstance && isContainerId(it)) {
                        "Use --execution EXECUTION with --instance for VM pause, resume, or stop"
                    }
                } else null
                require(operation == "inspect" || instanceId != null) {
                    "$operation requires --instance INSTANCE from the selected compartment"
                }
                val positionalCount = if (hasInstance) instanceEnd - 2 else instanceEnd
                require(positionalCount in 2..3) { "Specify one compartment ID, optionally preceded by the socket path" }
                val id = args[positionalCount - 1].also(::validateCompartmentId)
                val runtime = currentUserRuntime()
                val socket = if (positionalCount == 3) Path.of(args[1]) else runtime.path.resolve(SERVICE_SOCKET)
                val command = listOfNotNull(args[0], id, instanceId, execution).joinToString(" ")
                val budget = if (args[0] == "compartment-inspect") 10L else 30L
                val record = exchange(runtime, socket, command, budget * 1_000_000_000L)
                val reply = decodeLifecycleReply(record)
                if (reply is ContainerLifecycleReply.Completed) {
                    validateLifecycleReply(reply, operation, instanceId)
                }
                printLifecycleReply(reply)
            }
            "start", "inspect", "stop" -> {
                require(args.size in 2..3 && isContainerId(args.last())) { "Specify one full lowercase container ID, optionally preceded by the socket path" }
                val socket = if (args.size == 3) Path.of(args[1]) else null
                val request = checkNotNull(lifecycleRequest(args[0], args.last()))
                printLifecycleReply(executeLinuxContainerRequest(request, socket))
            }
            else -> error(USAGE)
        }
    } catch (error: UnconfirmedAgentReply) {
        System.err.println("rainbow-virtd: ${error.message}")
        exitProcess(4)
    } catch (error: Exception) {
        System.err.println("rainbow-virtd: ${error.message}")
        exitProcess(1)
    }
}

private fun validateCompartmentId(id: String) {
    require(Regex("[a-z][a-z0-9-]{0,63}").matches(id)) { "Use a lowercase compartment ID of up to 64 characters" }
}

private fun validateRuntimeId(instanceId: String) {
    if (!isContainerId(instanceId)) CompartmentRuntime(CompartmentBackend.LIBVIRT_QEMU_SESSION, instanceId)
}

private data class UserRuntime(val path: Path, val owner: UserPrincipal, val uid: Long)

private fun currentUserRuntime(): UserRuntime {
    check(System.getProperty("os.name") == "Linux") { "This service requires Linux" }
    SocketChannel.open(StandardProtocolFamily.UNIX).use { probe ->
        check(SO_PEERCRED in probe.supportedOptions()) { "Unix peer credentials are unavailable" }
    }
    val path = Path.of(requireNotNull(System.getenv("XDG_RUNTIME_DIR")) { "XDG_RUNTIME_DIR is required" })
    require(path.isAbsolute) { "XDG_RUNTIME_DIR must be absolute" }
    val normalized = path.normalize()
    val owner = privateDirectoryOwner(normalized)
    val uidLine = Files.readAllLines(Path.of("/proc/self/status")).firstOrNull { it.startsWith("Uid:") }
    val effectiveUid = uidLine?.substringAfter(':')?.trim()?.split(Regex("\\s+"))?.getOrNull(1)?.toLongOrNull()
    val ownerUid = Files.getAttribute(normalized, "unix:uid", LinkOption.NOFOLLOW_LINKS) as Int
    require(effectiveUid == Integer.toUnsignedLong(ownerUid)) {
        "XDG_RUNTIME_DIR must be owned by the current user"
    }
    return UserRuntime(normalized, owner, Integer.toUnsignedLong(ownerUid))
}

private fun privateDirectoryOwner(path: Path): UserPrincipal {
    val attributes = Files.readAttributes(path, PosixFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    require(attributes.isDirectory && attributes.permissions() == privatePermissions) {
        "$path must be a private directory with mode 0700"
    }
    return attributes.owner()
}

private fun endpointInRuntime(runtime: UserRuntime, socket: Path): Path {
    require(socket.isAbsolute) { "The agent socket path must be absolute" }
    val endpoint = socket.normalize()
    val directory = endpoint.parent
    require(directory != null && directory.parent == runtime.path && endpoint.fileName.toString() == "agent.sock") {
        "Expected agent.sock inside a private subdirectory of XDG_RUNTIME_DIR"
    }
    require(privateDirectoryOwner(directory) == runtime.owner) { "The agent directory belongs to another user" }
    return endpoint
}

private fun printLifecycleReply(reply: ContainerLifecycleReply) {
    println(json.encodeToString(ContainerLifecycleReply.serializer(), reply))
    when (reply) {
        is ContainerLifecycleReply.Completed -> Unit
        is ContainerLifecycleReply.Invalid -> exitProcess(1)
        is ContainerLifecycleReply.Unavailable -> exitProcess(2)
        is ContainerLifecycleReply.Failed -> exitProcess(3)
    }
}

@Serializable
private data class InventoryEditReply(
    val compartmentId: String,
    val instanceId: String,
    val restartRequired: Boolean = true,
)

private fun inventoryEditingUser(): UserRuntime {
    val runtime = currentUserRuntime()
    require(runtime.uid != 0L) { "Edit the compartment inventory as the non-root session user" }
    require(System.getenv("MYTOP_PODMAN_CONTAINER_ID") == null) {
        "Remove the legacy MYTOP_PODMAN_CONTAINER_ID setting before editing compartments"
    }
    return runtime
}

private fun parseCompartmentRuntime(backendName: String, instanceId: String): CompartmentRuntime =
    CompartmentRuntime(parseCompartmentBackend(backendName), instanceId)

private fun parseRequirements(flags: List<String>): Set<CompartmentGuarantee> =
    flags.chunked(2).map { (flag, name) ->
        require(flag == "--require") { "Expected --require GUARANTEE after the runtime ID" }
        parseRequirement(name)
    }.toSet()

private fun parseRequirement(name: String): CompartmentGuarantee =
    CompartmentGuarantee.entries.firstOrNull { it.name == name }
        ?: throw IllegalArgumentException("Unknown isolation guarantee: $name")

private fun parseCompartmentBackend(name: String): CompartmentBackend =
    CompartmentBackend.entries.firstOrNull { it.name == name }
        ?: error("Use ROOTLESS_PODMAN, LIBVIRT_QEMU_SESSION or LIBVIRT_QEMU_SYSTEM as the backend")

private fun encodeCompartmentInventory(compartments: List<Compartment>): String {
    val record = json.encodeToString(compartments)
    require(record.toByteArray(Charsets.UTF_8).size < MAX_REPLY_BYTES) { "Compartment list exceeds the reply limit" }
    return record
}

internal fun compartmentBackend(runtime: CompartmentRuntime): ManagedContainerBackend = when (runtime.backend) {
    CompartmentBackend.ROOTLESS_PODMAN -> RootlessPodman(runtime.instanceId)
    CompartmentBackend.LIBVIRT_QEMU_SESSION -> LibvirtQemuSession(runtime.instanceId)
    CompartmentBackend.LIBVIRT_QEMU_SYSTEM -> LibvirtQemuSession(runtime.instanceId, LibvirtConnection.SYSTEM)
    CompartmentBackend.INTEGRATED_CONTAINER -> IntegratedContainer(runtime.instanceId)
}

private fun serve(runtime: UserRuntime, requestedSocket: Path?, backend: ManagedContainerBackend?) {
    val inventory = RunningInventory(
        { required -> configuredCompartments(runtime.uid, backend != null, requireDefaultFile = required) },
        ::encodeCompartmentInventory,
        ::compartmentBackend,
    )
    var temporaryDirectory: Path? = null
    try {
        temporaryDirectory = if (requestedSocket == null) {
            Files.createTempDirectory(runtime.path, "mt-", PosixFilePermissions.asFileAttribute(privatePermissions))
        } else {
            null
        }
        val socket = endpointInRuntime(runtime, requestedSocket ?: checkNotNull(temporaryDirectory).resolve("agent.sock"))
        ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { listener ->
            // Binding is exclusive. Never unlink a path on startup, even after a crash.
            listener.bind(UnixDomainSocketAddress.of(socket))
            val socketKey = checkNotNull(fileKey(socket)) { "Cannot identify the bound agent socket" }
            val workers = ThreadPoolExecutor(SERVICE_WORKERS, SERVICE_WORKERS, 0, TimeUnit.SECONDS, SynchronousQueue())
            val cpuPlans = PersistentCpuPlans()
            val memoryPlans = PersistentMemoryPlans()
            val previewSlots = Semaphore(MAX_VM_PREVIEWS)
            val statusOverviewSlot = Semaphore(MAX_STATUS_OVERVIEWS)
            val cleaned = AtomicBoolean()
            val cleanup = Thread({
                if (cleaned.compareAndSet(false, true)) {
                    try {
                        listener.close()
                    } catch (error: IOException) {
                        System.err.println("rainbow-virtd: could not close the listener: ${error.message}")
                    }
                    workers.shutdownNow()
                    try {
                        workers.awaitTermination(2, TimeUnit.SECONDS)
                    } catch (_: InterruptedException) {
                        // Still retire the socket so a later start can bind it.
                        Thread.currentThread().interrupt()
                    }
                    try {
                        backend?.close()
                        inventory.close()
                    } finally {
                        try {
                            if (fileKey(socket) == socketKey) Files.deleteIfExists(socket)
                            temporaryDirectory?.let { Files.deleteIfExists(it) }
                        } catch (error: IOException) {
                            System.err.println("rainbow-virtd: cleanup failed: ${error.message}")
                        }
                    }
                }
            }, "rainbow-virtd-cleanup")
            val process = Runtime.getRuntime()
            try {
                process.addShutdownHook(cleanup)
                println(socket)
                System.out.flush()
                while (listener.isOpen) {
                    val peer = try {
                        listener.accept()
                    } catch (error: AsynchronousCloseException) {
                        if (cleaned.get()) break
                        throw error
                    }
                    try {
                        workers.execute {
                            peer.use {
                                try {
                                    servePeer(peer, runtime.owner, backend, inventory, previewSlots, statusOverviewSlot, cpuPlans, memoryPlans)
                                } catch (_: IOException) {
                                    // A disconnected client should not stop the service.
                                } catch (_: InterruptedException) {
                                    Thread.currentThread().interrupt()
                                }
                            }
                        }
                    } catch (_: RejectedExecutionException) {
                        peer.close()
                    }
                }
            } finally {
                cleanup.run()
                runCatching { process.removeShutdownHook(cleanup) }
            }
        }
    } finally {
        try {
            // Startup can fail before the listener registers a shutdown hook.
            inventory.close()
        } finally {
            temporaryDirectory?.let { runCatching { Files.deleteIfExists(it) } }
        }
    }
}

private fun fileKey(path: Path): Any? =
    try {
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey()
    } catch (_: java.nio.file.NoSuchFileException) {
        null
    }

/**
 * Queries the Linux agent at the socket path it printed at startup.
 * Throws on an invalid path, authentication failure, or transport error.
 * A valid reply can report that the server's observations are unavailable.
 */
fun queryLinuxEngineInfo(socket: Path): EngineInfoReply = queryInfo(currentUserRuntime(), socket)

/** Queries the standard user service socket inside XDG_RUNTIME_DIR. */
fun queryLinuxEngineInfo(): EngineInfoReply {
    val runtime = currentUserRuntime()
    return queryInfo(runtime, runtime.path.resolve(SERVICE_SOCKET))
}

private fun queryInfo(runtime: UserRuntime, socket: Path): EngineInfoReply =
    json.decodeFromString(EngineInfoReply.serializer(), exchange(runtime, socket, "info", IO_TIMEOUT_NS))

/** Discovers the managed container through the authenticated service without invoking Podman. */
fun queryManagedContainer(socket: Path? = null): ManagedContainer {
    val runtime = currentUserRuntime()
    val record = exchange(runtime, socket ?: runtime.path.resolve(SERVICE_SOCKET), "managed-container", IO_TIMEOUT_NS)
    val reply = try {
        json.decodeFromString(ManagedContainer.serializer(), record)
    } catch (error: kotlinx.serialization.SerializationException) {
        throw UnconfirmedAgentReply("The container service returned an invalid discovery reply", error)
    }
    if (reply.id?.let(::isContainerId) == false) {
        throw UnconfirmedAgentReply("The container service returned an invalid managed container ID")
    }
    return reply
}

/**
 * Sends Start, Inspect, or Stop for one full container ID to the authenticated Linux agent.
 * A null [socket] uses the standard user service endpoint. Transport failures throw.
 */
fun executeLinuxContainerRequest(request: EngineRequest, socket: Path? = null): ContainerLifecycleReply {
    if (request !is EngineRequest.Lifecycle) return ContainerLifecycleReply.Invalid("Expected start, inspect, or stop")
    val verb = request.operation
    val id = request.containers.singleOrNull()?.takeIf(::isContainerId)
        ?: return ContainerLifecycleReply.Invalid("Expected one full lowercase container ID")
    val runtime = currentUserRuntime()
    // These are client reply budgets. Each backend controls its own execution deadline.
    val replyTimeoutSeconds = if (request is EngineRequest.Inspect) 10L else 30L
    val record = exchange(
        runtime, socket ?: runtime.path.resolve(SERVICE_SOCKET), "$verb $id",
        replyTimeoutSeconds * 1_000_000_000L,
    )
    val reply = decodeLifecycleReply(record)
    if (reply is ContainerLifecycleReply.Completed) {
        validateLifecycleReply(reply, verb, id)
    }
    return reply
}

private fun decodeLifecycleReply(record: String): ContainerLifecycleReply = try {
    json.decodeFromString(ContainerLifecycleReply.serializer(), record)
} catch (error: kotlinx.serialization.SerializationException) {
    throw UnconfirmedAgentReply("The container service returned an invalid lifecycle reply", error)
}

private fun validateLifecycleReply(
    reply: ContainerLifecycleReply.Completed,
    operation: String,
    expectedRuntimeId: String? = null,
) {
    if (reply.operation != operation || (expectedRuntimeId != null && reply.containerId != expectedRuntimeId)) {
        throw UnconfirmedAgentReply("The container service confirmed a different operation or runtime")
    }
    if (operation == "inspect" && reply.state?.matches(containerStateName) != true) {
        throw UnconfirmedAgentReply("The container service did not confirm a valid runtime state")
    }
}

private class UnconfirmedAgentReply(message: String, cause: Throwable? = null) : IOException(message, cause)

private fun exchange(
    runtime: UserRuntime,
    socket: Path,
    command: String,
    replyTimeout: Long,
    maxReplyBytes: Int = MAX_REPLY_BYTES,
): String {
    if (command == "daemon-capabilities") return exchangeRaw(runtime, socket, command, replyTimeout, maxReplyBytes)
    // Ask once what the daemon speaks. An older daemon does not know the question and the client then declares nothing.
    val declares = negotiated.getOrPut(socket) {
        try {
            val hello = json.decodeFromString(DaemonHello.serializer(), exchangeRaw(runtime, socket, "daemon-capabilities", IO_TIMEOUT_NS))
            hello.protocol >= DAEMON_PROTOCOL
        } catch (_: kotlinx.serialization.SerializationException) {
            false
        }
    }
    return exchangeRaw(runtime, socket, if (declares) "@proto=$DAEMON_PROTOCOL $command" else command, replyTimeout, maxReplyBytes)
}

private fun exchangeRaw(
    runtime: UserRuntime,
    socket: Path,
    command: String,
    replyTimeout: Long,
    maxReplyBytes: Int = MAX_REPLY_BYTES,
): String {
    val endpoint = endpointInRuntime(runtime, socket)
    val socketMode = Files.getAttribute(endpoint, "unix:mode", LinkOption.NOFOLLOW_LINKS) as Int
    require((socketMode and UNIX_TYPE_MASK) == UNIX_SOCKET_TYPE) { "The agent path is not a Unix socket" }
    require(Files.getOwner(endpoint, LinkOption.NOFOLLOW_LINKS) == runtime.owner) { "The agent socket belongs to another user" }

    return SocketChannel.open(StandardProtocolFamily.UNIX).use { peer ->
        peer.configureBlocking(false)
        Selector.open().use { selector ->
            val key = peer.register(selector, SelectionKey.OP_CONNECT)
            if (!peer.connect(UnixDomainSocketAddress.of(endpoint))) {
                val deadline = System.nanoTime() + IO_TIMEOUT_NS
                while (!peer.finishConnect()) {
                    check(waitReady(selector, deadline)) { "The agent did not accept the connection" }
                }
            }
            check(peer.getOption(SO_PEERCRED)?.user() == runtime.owner) { "The agent socket peer belongs to another user" }
            key.interestOps(SelectionKey.OP_WRITE)
            check(writeRecord(peer, selector, command)) { "The agent did not read the request" }
            key.interestOps(SelectionKey.OP_READ)
            val reply = try {
                readRecord(peer, selector, maxReplyBytes, replyTimeout)
            } catch (error: IOException) {
                throw UnconfirmedAgentReply("The agent connection failed before a reply was confirmed", error)
            }
            reply ?: throw UnconfirmedAgentReply("No complete agent reply was received")
        }
    }
}

private fun servePeer(
    peer: SocketChannel,
    owner: UserPrincipal,
    backend: ManagedContainerBackend?,
    inventory: RunningInventory,
    previewSlots: Semaphore,
    statusOverviewSlot: Semaphore,
    cpuPlans: PersistentCpuPlans,
    memoryPlans: PersistentMemoryPlans,
) {
    val credentials = peer.getOption(SO_PEERCRED)
    if (credentials?.user() != owner) return
    peer.configureBlocking(false)
    Selector.open().use { selector ->
        val key = peer.register(selector, SelectionKey.OP_READ)
        val line = readRecord(peer, selector, MAX_REQUEST_BYTES) ?: return
        val declared = parseClientRequest(line)
        if (declared == null) {
            key.interestOps(SelectionKey.OP_WRITE)
            writeRecord(
                peer, selector,
                json.encodeToString(ContainerLifecycleReply.serializer(), ContainerLifecycleReply.Invalid("Malformed client declaration")),
            )
            return
        }
        val command = declared.command
        val protocol = declared.protocol
        if (command == "reload-inventory") {
            val reply = if (backend == null) inventory.reload() else InventoryReloadReply.Rejected(
                "The service is configured for a legacy managed container. Remove that setting before using compartments.",
            )
            key.interestOps(SelectionKey.OP_WRITE)
            val shown = if (reply is InventoryReloadReply.Reloaded) {
                reply.copy(compartments = visibleCompartments(protocol, reply.compartments))
            } else {
                reply
            }
            writeRecord(peer, selector, json.encodeToString(InventoryReloadReply.serializer(), shown))
            return
        }
        val record = inventory.withSnapshot { snapshot ->
            // A client that did not declare support for a kind cannot address it: it answers as an unknown ID.
            val bindings = visibleBindings(protocol, snapshot.bindings)
            if (command.startsWith("compartment-display ") || command.startsWith("compartment-console ")) {
                // Keep workers available for lifecycle and inventory requests while previews run.
                val allowed = previewSlots.tryAcquire()
                return@withSnapshot try {
                    val arguments = command.substringAfter(' ')
                    if (command.startsWith("compartment-display ")) {
                        json.encodeToString(
                            DisplayPreviewReply.serializer(),
                            if (allowed) {
                                forSelectedVm(arguments, bindings, { DisplayPreviewReply.Unavailable(it) }) { compartment, vm, expectedExecution ->
                                    vm.previewDisplay(compartment.id, expectedExecution)
                                }
                            } else {
                                DisplayPreviewReply.Unavailable(PREVIEWS_BUSY)
                            },
                        )
                    } else {
                        json.encodeToString(
                            SerialConsoleReply.serializer(),
                            if (allowed) {
                                forSelectedVm(arguments, bindings, { SerialConsoleReply.Unavailable(it) }) { compartment, vm, expectedExecution ->
                                    vm.previewSerial(compartment.id, expectedExecution)
                                }
                            } else {
                                SerialConsoleReply.Unavailable(PREVIEWS_BUSY)
                            },
                        )
                    }
                } finally {
                    if (allowed) previewSlots.release()
                }
            }
            when (command) {
                "info" -> infoJson.encodeToString(EngineInfoReply.serializer(), infoFor(protocol, dispatch(EngineRequest.Info)))
                "daemon-capabilities" -> json.encodeToString(DaemonHello.serializer(), daemonHello())
                RESOURCE_OBSERVATIONS -> json.encodeToString(
                    ResourceObservationReport.serializer(),
                    collectResourceObservations(observeCurrentCgroup()),
                )
                "managed-container" -> json.encodeToString(ManagedContainer.serializer(), ManagedContainer(backend?.allowedId))
                // Two commands, two connections: "libvirt-capabilities" is the user session, exactly as before, and the
                // system daemon has its own name, so one can never answer for the other.
                "libvirt-capabilities", LIBVIRT_CAPABILITIES_SYSTEM -> {
                    val connection = if (command == LIBVIRT_CAPABILITIES_SYSTEM) LibvirtConnection.SYSTEM else LibvirtConnection.SESSION
                    // Share the preview slots so capability queries cannot starve lifecycle requests.
                    val allowed = previewSlots.tryAcquire()
                    try {
                        json.encodeToString(
                            LibvirtCapabilityReply.serializer(),
                            if (allowed) probeLibvirt(connection) else LibvirtCapabilityReply.Unavailable("The service is busy with VM queries. Try again shortly."),
                        )
                    } finally {
                        if (allowed) previewSlots.release()
                    }
                }
                "providers" -> {
                    // Asks Podman and Distrobox, so it shares the preview slots and cannot starve lifecycle requests.
                    val allowed = previewSlots.tryAcquire()
                    try {
                        json.encodeToString(
                            ProvidersReply.serializer(),
                            if (!allowed) {
                                ProvidersReply.Unavailable("The service is busy. Try again shortly.")
                            } else {
                                try {
                                    ProvidersReply.Report(providersReport(RealHost, probeHostCapabilities(), snapshot.entries, ::providerQuery, systemProbe = { probeLibvirtSystem() }))
                                } catch (_: RuntimeException) {
                                    ProvidersReply.Unavailable("The provider probe failed")
                                }
                            },
                        )
                    } finally {
                        if (allowed) previewSlots.release()
                    }
                }
                "host-capabilities" -> json.encodeToString(
                    HostCapabilityReply.serializer(),
                    try {
                        HostCapabilityReply.Report(probeHostCapabilities())
                    } catch (_: RuntimeException) {
                        HostCapabilityReply.Unavailable("The host capability probe failed")
                    },
                )
                "compartments" -> {
                    val visible = visibleCompartments(protocol, snapshot.entries)
                    if (visible.size == snapshot.entries.size) snapshot.record else encodeCompartmentInventory(visible)
                }
                "compartment-statuses" -> {
                    val observe = statusOverviewSlot.tryAcquire()
                    try {
                        val statuses = compartmentStatuses(visibleCompartments(protocol, snapshot.entries), observe)
                        json.encodeToString(statuses)
                    } finally {
                        if (observe) statusOverviewSlot.release()
                    }
                }
                else -> when {
                    command.substringBefore(' ') in setOf(MEMORY_PLAN, MEMORY_APPLY) -> {
                        val request = parseMemoryRequest(command)
                        val binding = request?.id?.let(bindings::get)
                        val reply = when {
                            request == null -> PersistentMemoryReply.Rejected(PersistentMemoryReason.INVALID_REQUEST)
                            binding == null -> PersistentMemoryReply.Rejected(PersistentMemoryReason.COMPARTMENT_NOT_VISIBLE)
                            binding.second !is RootlessPodman -> PersistentMemoryReply.Rejected(PersistentMemoryReason.BACKEND_NOT_SUPPORTED)
                            !previewSlots.tryAcquire() -> PersistentMemoryReply.Rejected(PersistentMemoryReason.PROVIDER_BUSY)
                            else -> try {
                                val provider = binding.second as RootlessPodman
                                val enrolled = { inventory.stillCurrent(snapshot) && inventory.stillBound(binding.first.id, binding.first.runtime, provider) }
                                if (request.token == null) memoryPlans.plan(binding.first, snapshot, provider, request.memoryMiB, enrolled)
                                else memoryPlans.apply(binding.first, snapshot, provider, request, enrolled)
                            } finally {
                                previewSlots.release()
                            }
                        }
                        json.encodeToString(PersistentMemoryReply.serializer(), reply)
                    }
                    command.substringBefore(' ') in setOf(CPU_PLAN, CPU_APPLY) -> {
                        val request = parseCpuRequest(command)
                        val binding = request?.id?.let(bindings::get)
                        val reply = when {
                            request == null -> PersistentCpuReply.Rejected(PersistentCpuReason.INVALID_REQUEST)
                            binding == null -> PersistentCpuReply.Rejected(PersistentCpuReason.COMPARTMENT_NOT_VISIBLE)
                            binding.second !is RootlessPodman -> PersistentCpuReply.Rejected(PersistentCpuReason.BACKEND_NOT_SUPPORTED)
                            !previewSlots.tryAcquire() -> PersistentCpuReply.Rejected(PersistentCpuReason.PROVIDER_BUSY)
                            else -> try {
                                val provider = binding.second as RootlessPodman
                                val enrolled = { inventory.stillCurrent(snapshot) && inventory.stillBound(binding.first.id, binding.first.runtime, provider) }
                                if (request.token == null) cpuPlans.plan(binding.first, snapshot, provider, request.shares, enrolled)
                                else cpuPlans.apply(binding.first, snapshot, provider, request, enrolled)
                            } finally {
                                previewSlots.release()
                            }
                        }
                        json.encodeToString(PersistentCpuReply.serializer(), reply)
                    }
                    command.substringBefore(' ') == COMPARTMENT_RESOURCE_OBSERVATIONS -> {
                        val binding = resourceCompartmentId(command)?.let(bindings::get)
                        val reply = when {
                            binding == null -> CompartmentResourceObservationReply.Unavailable(ResourceReadingReason.COMPARTMENT_NOT_VISIBLE)
                            binding.second !is RootlessPodman -> CompartmentResourceObservationReply.Unavailable(ResourceReadingReason.BACKEND_NOT_SUPPORTED)
                            !previewSlots.tryAcquire() -> CompartmentResourceObservationReply.Unavailable(ResourceReadingReason.PROVIDER_BUSY)
                            else -> try {
                                val provider = binding.second as RootlessPodman
                                observeCompartmentResources(
                                    binding.first, provider::inspectResourceIdentity,
                                    { inventory.stillCurrent(snapshot) && inventory.stillBound(binding.first.id, binding.first.runtime, provider) },
                                )
                            } finally {
                                previewSlots.release()
                            }
                        }
                        json.encodeToString(CompartmentResourceObservationReply.serializer(), reply)
                    }
                    command.substringBefore(' ') == RESOURCE_POLICY_PREVIEW -> json.encodeToString(
                        ResourcePolicyReply.serializer(), resourcePolicyCommand(command),
                    )
                    command.startsWith("compartment-execution-current ") -> {
                        val current = forSelectedVm(command.substringAfter(' '), bindings, { false }) { compartment, vm, expected ->
                            expected != null && vm.observeExecution()?.id == expected &&
                                inventory.stillBound(compartment.id, compartment.runtime, vm)
                        }
                        if (current) "current" else "unavailable"
                    }
                    command.startsWith("compartment-distrobox ") -> json.encodeToString(
                        CompartmentDistroboxReply.serializer(),
                        compartmentDistrobox(command.substringAfter(' '), bindings),
                    )
                    command.startsWith("compartment-enter ") -> json.encodeToString(
                        CompartmentEnterReply.serializer(),
                        compartmentEnter(command.substringAfter(' '), bindings),
                    )
                    command.startsWith("compartment-vm-config ") -> json.encodeToString(
                        CompartmentVmConfigurationReply.serializer(),
                        forSelectedVm<CompartmentVmConfigurationReply>(command.substringAfter(' '), bindings, { CompartmentVmConfigurationReply.Unavailable(it) }) { compartment, vm, execution ->
                            if (execution != null) CompartmentVmConfigurationReply.Unavailable("Specify only the selected enrolled VM UUID.")
                            else readVmConfiguration(compartment, compartment.runtime.instanceId, {
                                inventory.stillCurrent(snapshot) && inventory.stillBound(compartment.id, compartment.runtime, vm)
                            })
                        },
                    )
                    command.startsWith("compartment-capabilities ") -> json.encodeToString(
                        CompartmentCapabilitiesReply.serializer(),
                        compartmentCapabilities(command.substringAfter(' '), bindings),
                    )
                    command.startsWith("desktop-") -> desktopCommand(command, protocol, snapshot, bindings, statusOverviewSlot)
                    else -> json.encodeToString(
                        ContainerLifecycleReply.serializer(),
                        if (command.startsWith("compartment-")) {
                            compartmentLifecycle(command, bindings).also { recordLifecycleFailure(command, bindings, it) }
                        } else {
                            lifecycle(command, backend)
                        },
                    )
                }
            }
        }
        key.interestOps(SelectionKey.OP_WRITE)
        writeRecord(peer, selector, record)
    }
}

private val desktopJournal = DesktopEventJournal()

// The JDK does not give the peer's PID, so polkit is asked about this process. See DesktopAuthorization.kt.
private val desktopAuthorizer = DesktopAuthorizer { action ->
    val pid = ProcessHandle.current().pid()
    val start = runCatching { processStartTime(Files.readString(Path.of("/proc/$pid/stat"))) }.getOrNull()
    start != null && runProvider(pkcheckCommand(action, pid, start), null, seconds = 120, maxBytes = 1024).exitCode == 0
}

private fun desktopError(message: String): String = desktopJson.encodeToString(DesktopError.serializer(), DesktopError(message))

private fun recordLifecycleFailure(
    command: String,
    bindings: Map<String, Pair<Compartment, ManagedContainerBackend>>,
    reply: ContainerLifecycleReply,
) {
    val reason = when (reply) {
        is ContainerLifecycleReply.Failed -> reply.reason
        is ContainerLifecycleReply.Unavailable -> reply.reason
        else -> return
    }
    val compartment = bindings[command.substringAfter(' ', "").substringBefore(' ')]?.first ?: return
    desktopJournal.recordFailure(compartment.id, compartment.name, reason)
}

private fun desktopCommand(
    command: String,
    protocol: Int,
    snapshot: InventorySnapshot,
    bindings: Map<String, Pair<Compartment, ManagedContainerBackend>>,
    observeSlot: Semaphore,
): String {
    val operation = DesktopOperation.forCommand(command) ?: return desktopError("Unknown desktop command")
    val authorization = desktopAuthorizer.authorize(operation)
    if (authorization is Authorization.Denied) return desktopError(authorization.reason)
    val args = command.substringAfter(' ', "").split(' ').filter { it.isNotEmpty() }
    return when (operation) {
        DesktopOperation.CAPABILITIES -> desktopJson.encodeToString(DesktopCapabilities.serializer(), desktopCapabilities())
        DesktopOperation.SNAPSHOT -> {
            val entries = visibleCompartments(protocol, snapshot.entries)
            if (!observeSlot.tryAcquire()) return desktopError("The daemon is still observing workloads. Try again shortly.")
            val workloads = try {
                desktopWorkloads(entries, compartmentStatuses(entries, true))
            } finally {
                observeSlot.release()
            }
            desktopJournal.observe(workloads)
            val read = desktopJournal.read(args.firstOrNull()?.toLongOrNull())
            desktopJson.encodeToString(DesktopSnapshot.serializer(), DesktopSnapshot(read.cursor, read.reset, workloads, read.events))
        }
        DesktopOperation.ISOLATION -> {
            if (args.size != 2) return desktopError("Use desktop-isolation ID INSTANCE")
            val kind = bindings[args[0]]?.first?.runtime?.backend
            val reply = when (val report = compartmentCapabilities("${args[0]} ${args[1]}", bindings)) {
                is CompartmentCapabilitiesReply.Report -> isolationPanel(report, checkNotNull(kind))
                is CompartmentCapabilitiesReply.Unavailable -> DesktopIsolationReply.Unavailable(report.reason)
            }
            desktopJson.encodeToString(DesktopIsolationReply.serializer(), reply)
        }
        DesktopOperation.VALIDATE -> {
            if (args.size != 2) return desktopError("Use desktop-validate vm|container NAME")
            val dir = System.getenv("XDG_RUNTIME_DIR")?.let { Path.of(it, "rainbow-virtd", "specs") }
                ?: return desktopError("No user runtime directory")
            val text = readStagedSpec(dir, args[1]) ?: return desktopError("No staged spec named ${args[1]}")
            desktopJson.encodeToString(DesktopValidateReply.serializer(), validateSpec(args[0], text, libvirt = { connection -> if (args[0] == "vm") probeLibvirt(connection) else null }) { probeHostCapabilities() })
        }
        DesktopOperation.SYSTEM_VM, DesktopOperation.ROOTFUL_CONTAINER -> desktopError("Not supported by this daemon")
    }
}

private fun <T> forSelectedVm(
    arguments: String,
    bindings: Map<String, Pair<Compartment, ManagedContainerBackend>>,
    unavailable: (String) -> T,
    onMatch: (Compartment, LibvirtQemuSession, String?) -> T,
): T {
    val fields = arguments.split(' ', limit = 3)
    val (compartment, backend) = bindings[fields[0]] ?: return unavailable("Unknown compartment ID")
    val vm = backend as? LibvirtQemuSession ?: return unavailable("A VM is required")
    if (compartment.runtime.instanceId != fields.getOrNull(1)) {
        return unavailable("The selected VM differs from the enrolled UUID. Refresh the compartment list.")
    }
    val expectedExecution = fields.getOrNull(2)
    if (expectedExecution != null && !isContainerId(expectedExecution)) return unavailable(EXECUTION_CHANGED)
    return onMatch(compartment, vm, expectedExecution)
}

private fun capabilitiesFor(runtime: CompartmentRuntime): CompartmentCapabilities {
    val residualAuthority = when (runtime.backend) {
        CompartmentBackend.ROOTLESS_PODMAN, CompartmentBackend.INTEGRATED_CONTAINER ->
            setOf(CompartmentResidualAuthority.SHARED_HOST_KERNEL)
        CompartmentBackend.LIBVIRT_QEMU_SESSION, CompartmentBackend.LIBVIRT_QEMU_SYSTEM -> emptySet()
    }
    return CompartmentCapabilities(runtime, emptySet(), residualAuthority)
}

/** Short provider queries for `providers` and `compartment-enter`: ten seconds, 64 KiB, never a remote engine. */
private fun providerQuery(command: List<String>): ProviderOutput =
    runProvider(command, null, 10, 64 * 1024, listOf("CONTAINER_HOST", "CONTAINER_CONNECTION"))

private fun compartmentDistrobox(
    arguments: String,
    bindings: Map<String, Pair<Compartment, ManagedContainerBackend>>,
): CompartmentDistroboxReply {
    val fields = arguments.split(' ')
    if (fields.size !in 3..4) return CompartmentDistroboxReply.Unavailable("Specify an enrolled Distrobox ID, runtime ID and operation.")
    val compartment = bindings[fields[0]]?.first ?: return CompartmentDistroboxReply.Unavailable("Unknown compartment ID")
    return distroboxOperation(compartment, fields[1], fields[2], fields.getOrNull(3), findDistrobox(RealHost), distroboxEngine(RealHost)) { argv ->
        runProvider(argv, null, 20, 64 * 1024, listOf("CONTAINER_HOST", "CONTAINER_CONNECTION"))
    }
}

private fun compartmentEnter(
    arguments: String,
    bindings: Map<String, Pair<Compartment, ManagedContainerBackend>>,
): CompartmentEnterReply {
    val fields = arguments.split(' ')
    if (fields.size != 2) return CompartmentEnterReply.Unavailable("Specify a compartment ID and its runtime ID")
    val compartment = bindings[fields[0]]?.first ?: return CompartmentEnterReply.Unavailable("Unknown compartment ID")
    if (compartment.runtime.instanceId != fields[1]) {
        return CompartmentEnterReply.Unavailable("The selected workload differs from the enrolled runtime. Refresh the compartment list.")
    }
    return enterCommand(compartment, findDistrobox(RealHost), ::providerQuery)
}

private fun compartmentCapabilities(
    arguments: String,
    bindings: Map<String, Pair<Compartment, ManagedContainerBackend>>,
): CompartmentCapabilitiesReply {
    val fields = arguments.split(' ', limit = 3)
    val id = fields[0]
    val (compartment, backend) = bindings[id] ?: return CompartmentCapabilitiesReply.Unavailable("Unknown compartment ID")
    val runtime = compartment.runtime
    if (fields.getOrNull(1) != runtime.instanceId) {
        return CompartmentCapabilitiesReply.Unavailable("The selected workload differs from the enrolled runtime. Refresh the compartment list.")
    }
    val vm = backend as? LibvirtQemuSession
    val expectedExecution = fields.getOrNull(2)
    if (expectedExecution != null && (vm == null || !isContainerId(expectedExecution))) {
        return CompartmentCapabilitiesReply.Unavailable(EXECUTION_CHANGED)
    }
    val inspection = vm?.inspectExecution(expectedExecution) ?: backend.inspectRuntime()
    val observation = inspection.observation
    val executionId = observation?.executionId
    if (expectedExecution != null && executionId != expectedExecution) {
        return CompartmentCapabilitiesReply.Unavailable(EXECUTION_CHANGED)
    }
    val baseline = capabilitiesFor(runtime)
    val effectiveObservation = observation.takeIf { vm == null || executionId != null }
    val capabilities = baseline.copy(
        effectiveGuarantees = effectiveObservation?.effectiveGuarantees.orEmpty(),
        residualAuthority = baseline.residualAuthority + effectiveObservation?.residualAuthority.orEmpty(),
    )
    val reply = inspection.reply
    val unavailableReason = when (reply) {
        is ContainerLifecycleReply.Completed -> when {
            reply.state == null -> "The backend returned no runtime state"
            vm != null && observation?.providerDomainId != null && executionId == null -> EXECUTION_CHANGED
            else -> null
        }
        is ContainerLifecycleReply.Invalid -> reply.reason
        is ContainerLifecycleReply.Unavailable -> reply.reason
        is ContainerLifecycleReply.Failed -> reply.reason
    }
    return CompartmentCapabilitiesReply.Report(
        compartment.id,
        capabilities,
        compartment.requiredGuarantees,
        compartment.unmetRequirements(capabilities),
        observation?.state,
        unavailableReason,
        observation?.plannedGuarantees.orEmpty(),
        observation?.plannedResidualAuthority.orEmpty(),
        executionId,
    )
}

private fun compartmentLifecycle(
    command: String,
    bindings: Map<String, Pair<Compartment, ManagedContainerBackend>>,
): ContainerLifecycleReply {
    val arguments = command.substringAfter(' ', "").split(' ', limit = 3)
    val id = arguments[0]
    val (compartment, backend) = bindings[id] ?: return ContainerLifecycleReply.Invalid("Unknown compartment ID")
    if (arguments.size > 1 && arguments[1] != compartment.runtime.instanceId) {
        return ContainerLifecycleReply.Invalid("The selected workload differs from the enrolled runtime. Refresh the compartment list.")
    }
    val verb = command.substringBefore(' ').removePrefix("compartment-")
    val execution = arguments.getOrNull(2)
    val vm = backend as? LibvirtQemuSession
    if (execution != null && (vm == null || verb !in setOf("pause", "resume", "stop", "force-stop") || !isContainerId(execution))) {
        return ContainerLifecycleReply.Invalid("Execution binding is available only for VM pause, resume, and stop")
    }
    if (verb != "inspect" && arguments.size < 2) {
        return ContainerLifecycleReply.Invalid("$verb requires the expected runtime ID")
    }
    if (execution != null && vm != null && verb != "resume") {
        return vm.mutateObserved(verb, emptySet(), execution)
    }
    if (verb == "pause") return backend.pause()
    val request = lifecycleRequest(verb, compartment.runtime.instanceId)
    if (verb == "resume" || request is EngineRequest.Start) {
        val checks = if (vm == null) emptySet() else compartment.requiredGuarantees.intersect(
            setOf(CompartmentGuarantee.SEPARATE_KERNEL, CompartmentGuarantee.MEDIATED_FILES),
        )
        val unmet = compartment.unmetRequirements(capabilitiesFor(compartment.runtime)) - checks
        if (unmet.isNotEmpty()) {
            return ContainerLifecycleReply.Unavailable("Unmet guarantees: ${unmet.map { it.name }.sorted().joinToString()}")
        }
        if (verb == "resume") {
            return if (execution != null && vm != null) {
                vm.mutateObserved(verb, checks, execution)
            } else {
                backend.resume(checks)
            }
        }
        if (request is EngineRequest.Start && vm != null && checks.isNotEmpty()) return vm.startWithChecks(request, checks)
    }
    return request?.let(backend::execute)
        ?: ContainerLifecycleReply.Invalid("Expected compartment-start, compartment-inspect, compartment-stop, compartment-pause, or compartment-resume")
}

private fun lifecycle(command: String, backend: ManagedContainerBackend?): ContainerLifecycleReply {
    val verb = command.substringBefore(' ')
    val id = command.substringAfter(' ', "")
    val request = lifecycleRequest(verb, id)
        ?: return ContainerLifecycleReply.Invalid("Expected start, inspect, or stop")
    if (!isContainerId(id)) return ContainerLifecycleReply.Invalid("Expected one full lowercase container ID")
    return backend?.execute(request) ?: ContainerLifecycleReply.Unavailable("No managed container backend is configured")
}

private fun lifecycleRequest(verb: String, id: String): EngineRequest.Lifecycle? = when (verb) {
    "start" -> EngineRequest.Start(listOf(id))
    "inspect" -> EngineRequest.Inspect(listOf(id))
    "stop" -> EngineRequest.Stop(listOf(id))
    else -> null
}

private fun writeRecord(peer: SocketChannel, selector: Selector, record: String): Boolean {
    val bytes = ByteBuffer.wrap((record + "\n").toByteArray(Charsets.UTF_8))
    val deadline = System.nanoTime() + IO_TIMEOUT_NS
    while (bytes.hasRemaining()) {
        if (System.nanoTime() - deadline >= 0) return false
        if (peer.write(bytes) == 0 && !waitReady(selector, deadline)) return false
    }
    return true
}

private fun readRecord(peer: SocketChannel, selector: Selector, maxBytes: Int, timeout: Long = IO_TIMEOUT_NS): String? {
    val bytes = ByteBuffer.allocate(maxBytes)
    val deadline = System.nanoTime() + timeout
    var checked = 0
    while (bytes.hasRemaining()) {
        if (System.nanoTime() - deadline >= 0) return null
        when (peer.read(bytes)) {
            -1 -> return null
            0 -> if (!waitReady(selector, deadline)) return null
        }
        while (checked < bytes.position()) {
            if (bytes.get(checked) == '\n'.code.toByte()) {
                return String(bytes.array(), 0, checked, Charsets.UTF_8)
            }
            checked++
        }
    }
    return null
}

private fun waitReady(selector: Selector, deadline: Long): Boolean {
    while (!Thread.currentThread().isInterrupted) {
        val remaining = deadline - System.nanoTime()
        if (remaining <= 0) return false
        if (selector.select((remaining / 1_000_000L).coerceAtLeast(1)) != 0) {
            selector.selectedKeys().clear()
            return true
        }
    }
    return false
}
