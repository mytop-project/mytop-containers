package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.CameraRoute
import dev.droidtop.shared.containers.engine.CapabilityEvidence
import dev.droidtop.shared.containers.engine.CapabilityStatus
import dev.droidtop.shared.containers.engine.EvidenceBasis
import dev.droidtop.shared.containers.engine.HostCapability
import dev.droidtop.shared.containers.engine.HostCapabilityReport
import dev.droidtop.shared.containers.engine.HostDistribution
import dev.droidtop.shared.containers.engine.HostToolEvidence
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission

/** The host surface the probe reads, so tests can supply a fake host. */
internal interface HostView {
    fun exists(path: String): Boolean
    fun readText(path: String): String?
    /** True when the service user can open [path] for reading and, when [write], writing. */
    fun accessible(path: String, write: Boolean): Boolean
    fun list(dir: String): List<String>
    fun env(name: String): String?
    /**
     * True only for [path] as an exact, symlink-free regular executable owned by root that no one else can write. Fake hosts
     * keep this default, so nothing is trusted unless a host says so.
     */
    fun trustedExecutable(path: String): Boolean = false
    /** The `--help` text of the executable at [path], bounded in time and size, or null if it did not answer cleanly. */
    fun helpText(path: String): String? = null
    /** [path] with every symlink resolved, or null when it cannot be (or a fake host does not model links). */
    fun realPath(path: String): String? = null
    /** Whether an executable at an exact path can be run by the service user. */
    fun executable(path: String): Boolean = exists(path)
    /** Import the same system Python modules used by the VM backend and viewers, without starting a guest. */
    fun pythonModules(): Map<String, Boolean>? = null
}

internal object RealHost : HostView {
    override fun exists(path: String) = Files.exists(Path.of(path))
    override fun readText(path: String): String? = try {
        Files.readString(Path.of(path))
    } catch (_: IOException) {
        null
    }
    override fun accessible(path: String, write: Boolean): Boolean {
        val p = Path.of(path)
        return Files.isReadable(p) && (!write || Files.isWritable(p))
    }
    override fun list(dir: String): List<String> = try {
        Files.newDirectoryStream(Path.of(dir)).use { entries -> entries.map { it.toString() }.sorted() }
    } catch (_: IOException) {
        emptyList()
    }
    override fun env(name: String): String? = System.getenv(name)
    override fun trustedExecutable(path: String): Boolean = try {
        val file = Path.of(path)
        val owner = Files.getAttribute(file, "unix:uid", LinkOption.NOFOLLOW_LINKS) as Int
        val mode = Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS)
        file.isAbsolute && file.toRealPath() == file && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.isExecutable(file) &&
            owner == 0 && PosixFilePermission.GROUP_WRITE !in mode && PosixFilePermission.OTHERS_WRITE !in mode
    } catch (_: IOException) {
        false
    } catch (_: UnsupportedOperationException) {
        false
    } catch (_: RuntimeException) {
        false
    }
    override fun helpText(path: String): String? = try {
        runProvider(listOf(path, "--help"), null, 5, 256 * 1024).takeIf { it.exitCode == 0 }?.stdout
    } catch (_: IOException) {
        null
    }
    override fun executable(path: String): Boolean = Files.isRegularFile(Path.of(path)) && Files.isExecutable(Path.of(path))
    override fun pythonModules(): Map<String, Boolean>? {
        if (!executable("/usr/bin/python3")) return emptyMap()
        return try {
            val result = runProvider(listOf("/usr/bin/python3", "-I", "-c", PYTHON_TOOL_PROBE), seconds = 4, maxBytes = 8192)
            if (result.exitCode != 0) null else Json.decodeFromString<Map<String, Boolean>>(result.stdout)
        } catch (_: IOException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }
    override fun realPath(path: String): String? = try {
        Path.of(path).toRealPath().toString()
    } catch (_: IOException) {
        null
    } catch (_: RuntimeException) {
        null
    }
}

// Use the system interpreter, not a user Python environment. Imports do not open a display or a libvirt connection.
private val PYTHON_TOOL_PROBE = """
import json
def check(kind):
    try:
        if kind == "libvirt":
            import libvirt
        else:
            import gi
            gi.require_version("Gtk", "3.0")
            if kind == "spice":
                gi.require_version("SpiceClientGLib", "2.0")
                gi.require_version("SpiceClientGtk", "3.0")
                from gi.repository import Gtk, SpiceClientGLib, SpiceClientGtk
            else:
                gi.require_version("GtkVnc", "2.0")
                from gi.repository import Gtk, GtkVnc
        return True
    except Exception:
        return False
print(json.dumps({kind: check(kind) for kind in ("libvirt", "spice", "vnc")}))
""".trimIndent()

internal fun hostDistribution(host: HostView): HostDistribution? {
    val release = host.readText("/etc/os-release") ?: host.readText("/usr/lib/os-release") ?: return null
    val id = release.lineSequence().firstOrNull { it.startsWith("ID=") }?.substringAfter('=')?.trim()
        ?.removeSurrounding("\"")?.removeSurrounding("'")?.lowercase() ?: return null
    if (!Regex("[a-z0-9][a-z0-9_-]{0,63}").matches(id)) return null
    return HostDistribution(id, host.exists("/run/ostree-booted"))
}

internal fun probeStackTools(host: HostView): List<HostToolEvidence> {
    fun tool(id: String, path: String): HostToolEvidence {
        val found = host.executable(path)
        return HostToolEvidence(id, if (found) CapabilityStatus.AVAILABLE else CapabilityStatus.UNAVAILABLE,
            if (found) "Executable at $path" else "No executable at $path")
    }
    val modules = host.pythonModules()
    fun module(id: String, key: String, label: String): HostToolEvidence {
        val status = when {
            !host.executable("/usr/bin/python3") -> CapabilityStatus.UNAVAILABLE
            modules == null || !modules.containsKey(key) -> CapabilityStatus.UNKNOWN
            modules[key] == true -> CapabilityStatus.AVAILABLE
            else -> CapabilityStatus.UNAVAILABLE
        }
        return HostToolEvidence(id, status, when (status) {
            CapabilityStatus.AVAILABLE -> "$label imports with system Python"
            CapabilityStatus.UNKNOWN -> "System Python could not verify $label"
            CapabilityStatus.UNAVAILABLE -> "$label is not available to system Python"
        })
    }
    val helper = listOf("/usr/bin/pasta", "/usr/bin/slirp4netns").firstOrNull(host::executable)
    val runtime = host.env("XDG_RUNTIME_DIR")?.takeIf { it.startsWith("/") }?.trimEnd('/')
    val display = host.env("WAYLAND_DISPLAY")?.takeIf { Regex("wayland-[0-9]+").matches(it) }
    val wayland = runtime != null && display != null && host.accessible("$runtime/$display", true)
    return listOf(
        HostToolEvidence("WAYLAND_SOCKET", if (wayland) CapabilityStatus.AVAILABLE else CapabilityStatus.UNAVAILABLE,
            if (wayland) "The desktop Wayland socket is accessible" else "No accessible session Wayland socket was reported"),
        tool("QEMU_IMG", "/usr/bin/qemu-img"),
        module("LIBVIRT_PYTHON", "libvirt", "libvirt bindings"),
        module("SPICE_VIEWER", "spice", "SPICE viewer bindings"),
        module("VNC_VIEWER", "vnc", "VNC viewer bindings"),
        HostToolEvidence("ROOTLESS_NETWORK", if (helper != null) CapabilityStatus.AVAILABLE else CapabilityStatus.UNAVAILABLE,
            if (helper != null) "Found $helper; Podman still checks its network configuration" else "Neither pasta nor slirp4netns was found"),
    )
}

private val USB_DEVICE_DIR_FILES = listOf("busnum", "devnum")

/** What an interface class code of a USB device says its function is, for the person told the guest gets all of them. */
private fun usbFunctionName(classCode: String): String? = when (classCode.trim().lowercase()) {
    "0e" -> null
    "01" -> "audio, such as a microphone"
    "03" -> "input, such as buttons"
    "08" -> "storage"
    "ff" -> "a vendor-specific function"
    "" -> "a function the probe could not read"
    else -> "another function (USB class ${classCode.trim().lowercase()})"
}

/**
 * Maps each probed video node to the one USB device sysfs says carries it. `/sys/class/video4linux/videoN/device` is the
 * USB interface; its ancestor with `busnum` and `devnum` is the device, and `/dev/bus/usb/BBB/DDD` is built from those two
 * numbers. A node that does not resolve that way is reported with a reason and no USB node, so a camera that is not USB
 * is never given a USB route it does not have. The USB node must also be one the service can open ([usb]).
 */
internal fun cameraRoutes(host: HostView, videos: List<String>, usb: List<String>): List<CameraRoute> = videos.map { node ->
    val name = node.substringAfterLast('/')
    fun none(reason: String) = CameraRoute(node, reason = reason)
    val link = host.realPath("/sys/class/video4linux/$name/device")
        ?: return@map none("This computer does not say which device $node belongs to, so it cannot be given to a virtual machine.")
    var dir: String? = link
    var depth = 0
    while (dir != null && dir.startsWith("/sys/") && depth++ < 8 && !USB_DEVICE_DIR_FILES.all { host.exists("$dir/$it") }) {
        dir = dir.substringBeforeLast('/', "").takeIf { it.isNotEmpty() }
    }
    if (dir == null || !dir.startsWith("/sys/") || !USB_DEVICE_DIR_FILES.all { host.exists("$dir/$it") })
        return@map none("$node is not a USB camera (built-in, PCI or virtual), and a virtual machine can be given a USB device only.")
    val bus = host.readText("$dir/busnum")?.trim()?.toIntOrNull()
    val device = host.readText("$dir/devnum")?.trim()?.toIntOrNull()
    if (bus == null || device == null || bus !in 0..999 || device !in 0..999)
        return@map none("The USB bus position of $node could not be read.")
    val usbNode = "/dev/bus/usb/%03d/%03d".format(bus, device)
    if (usbNode !in usb)
        return@map none("The USB device of $node ($usbNode) is not one this computer lets the service use.")
    val deviceName = dir.substringAfterLast('/')
    val carries = host.list(dir)
        .filter { Regex("${Regex.escape(deviceName)}:[0-9]+\\.[0-9]+").matches(it.substringAfterLast('/')) }
        .mapNotNull { usbFunctionName(host.readText("$it/bInterfaceClass").orEmpty()) }
        .distinct()
    val product = host.readText("$dir/product")?.trim()?.takeIf { it.isNotEmpty() && it.length <= 128 && it.none(Char::isISOControl) }
    CameraRoute(node, usbNode, product, carries)
}

private val QEMU_MODULE_DIRS = listOf("/usr/lib64/qemu-kvm", "/usr/lib/qemu", "/usr/lib64/qemu", "/usr/lib/x86_64-linux-gnu/qemu")
private val QEMU_BINARIES = listOf("/usr/bin/qemu-system-x86_64", "/usr/bin/qemu-kvm", "/usr/libexec/qemu-kvm")
internal val VIRTIOFSD = listOf("/usr/libexec/virtiofsd", "/usr/lib/qemu/virtiofsd", "/usr/lib/virtiofsd", "/usr/bin/virtiofsd")
private val FIRMWARE_DIRS = listOf("/etc/qemu/firmware", "/usr/share/qemu/firmware")

/** Probes the host and reports each capability with the evidence behind it. */
internal fun probeHostCapabilities(host: HostView = RealHost): HostCapabilityReport {
    val firmware = firmwareFacts(host)
    val bridges = allowedBridges(host)
    val daemon = probeVirtiofsd(host)
    val videos = host.list("/dev").filter { Regex("/dev/video[0-9]+").matches(it) && host.accessible(it, true) }.take(64)
    val usb = host.list("/dev/bus/usb").filter { Regex("/dev/bus/usb/[0-9]{3}").matches(it) }
        .flatMap(host::list).filter { Regex("/dev/bus/usb/[0-9]{3}/[0-9]{3}").matches(it) && host.accessible(it, true) }.take(128)
    val pipewire = host.env("XDG_RUNTIME_DIR")?.let { host.accessible("$it/pipewire-0", true) } == true
    fun observed(cap: HostCapability, available: Boolean, detail: String) = evidence(cap,
        if (available) CapabilityStatus.AVAILABLE else CapabilityStatus.UNAVAILABLE, EvidenceBasis.OBSERVED, detail)
    return HostCapabilityReport(
        tools = probeStackTools(host),
        distribution = hostDistribution(host),
        bridges = bridges.names,
        videoNodes = videos,
        usbNodes = usb,
        cameras = cameraRoutes(host, videos, usb),
        virtiofsd = daemon.facts,
        evidence = listOf(
            probeKvm(host),
            probeNested(host),
            probeQemu(host),
            probeLibvirtSession(host),
            probeLibvirtSystem(host),
            probeSwtpm(host),
            probeUefi(firmware),
            probeSecureBoot(firmware),
            probeVirtiofs(host),
            daemonEvidence(HostCapability.VIRTIOFS_TRANSLATE_IDS, daemon, "--translate-uid and --translate-gid") { it.translateIds },
            daemonEvidence(
                HostCapability.VIRTIOFS_READONLY, daemon, "--readonly",
                "; qemu:///system also needs libvirt 11 or newer, which is checked when the VM is created",
            ) { it.readOnly },
            probeModule(host, HostCapability.SPICE, "ui-spice-core.so", "SPICE display module"),
            probeVnc(host),
            probeModule(host, HostCapability.USB_REDIRECT, "hw-usb-redirect.so", "USB redirection module"),
            probeNvidiaCdi(host),
            probeNvidiaNodes(host),
            probeRenderNode(host),
            observed(HostCapability.VIDEO_DEVICE, videos.isNotEmpty(), "${videos.size} accessible video nodes"),
            observed(HostCapability.USB_DEVICE, usb.isNotEmpty(), "${usb.size} accessible USB device nodes"),
            observed(HostCapability.PIPEWIRE_SOCKET, pipewire, if (pipewire) "PipeWire socket accessible" else "No accessible PipeWire socket"),
            probeModule(host, HostCapability.VIRTIO_GL, "hw-display-virtio-gpu-gl.so", "virtio GPU OpenGL module"),
            SEED_ISO_TOOLS.firstOrNull(host::trustedExecutable)?.let {
                evidence(HostCapability.SEED_ISO, CapabilityStatus.AVAILABLE, EvidenceBasis.OBSERVED, "Found $it")
            } ?: evidence(HostCapability.SEED_ISO, CapabilityStatus.UNAVAILABLE, EvidenceBasis.OBSERVED, "Install xorriso to create NoCloud media"),
            probeBridgeHelper(host, bridges),
        ),
    )
}

private fun evidence(capability: HostCapability, status: CapabilityStatus, basis: EvidenceBasis, detail: String) =
    CapabilityEvidence(capability, status, basis, detail)

private fun probeKvm(host: HostView): CapabilityEvidence {
    val cap = HostCapability.KVM_DEVICE
    if (!host.exists("/dev/kvm")) {
        val flags = cpuVirtualizationFlag(host.readText("/proc/cpuinfo"))
        val why = when (flags) {
            null -> "/dev/kvm is absent and the CPU flags could not be read"
            false -> "/dev/kvm is absent and the CPU reports no vmx or svm flag"
            true -> "/dev/kvm is absent although the CPU reports hardware virtualization; enable it in firmware or load the kvm module"
        }
        return evidence(cap, CapabilityStatus.UNAVAILABLE, EvidenceBasis.OBSERVED, why)
    }
    return if (host.accessible("/dev/kvm", write = true)) {
        evidence(cap, CapabilityStatus.AVAILABLE, EvidenceBasis.OBSERVED, "/dev/kvm opens read-write for the service user")
    } else {
        evidence(cap, CapabilityStatus.UNAVAILABLE, EvidenceBasis.OBSERVED, "/dev/kvm exists but the service user cannot open it read-write; check the kvm group")
    }
}

/** True or false when /proc/cpuinfo can be read, null when it cannot. */
internal fun cpuVirtualizationFlag(cpuinfo: String?): Boolean? {
    if (cpuinfo == null) return null
    val flags = cpuinfo.lineSequence().firstOrNull { it.startsWith("flags") }?.substringAfter(':')?.trim()?.split(' ')
        ?: return null
    return "vmx" in flags || "svm" in flags
}

/** Reads a KVM module's `nested` parameter; the kernel writes `Y`/`N` or `1`/`0` depending on version. */
internal fun parseNestedParameter(text: String?): Boolean? = when (text?.trim()) {
    "Y", "y", "1" -> true
    "N", "n", "0" -> false
    else -> null
}

private fun probeNested(host: HostView): CapabilityEvidence {
    val cap = HostCapability.NESTED_VIRTUALIZATION
    for (module in listOf("kvm_intel", "kvm_amd")) {
        val path = "/sys/module/$module/parameters/nested"
        val value = host.readText(path) ?: continue
        return when (parseNestedParameter(value)) {
            true -> evidence(cap, CapabilityStatus.AVAILABLE, EvidenceBasis.OBSERVED, "$module nested=${value.trim()}")
            false -> evidence(cap, CapabilityStatus.UNAVAILABLE, EvidenceBasis.OBSERVED, "$module nested=${value.trim()}")
            null -> evidence(cap, CapabilityStatus.UNKNOWN, EvidenceBasis.OBSERVED, "$module reported an unrecognized nested value")
        }
    }
    return evidence(cap, CapabilityStatus.UNKNOWN, EvidenceBasis.OBSERVED, "No kvm_intel or kvm_amd module parameter is readable")
}

private fun probeQemu(host: HostView): CapabilityEvidence {
    val found = QEMU_BINARIES.firstOrNull(host::exists)
    return if (found != null) {
        evidence(HostCapability.QEMU_SYSTEM, CapabilityStatus.AVAILABLE, EvidenceBasis.OBSERVED, "Found $found")
    } else {
        evidence(HostCapability.QEMU_SYSTEM, CapabilityStatus.UNAVAILABLE, EvidenceBasis.OBSERVED, "No qemu-system-x86_64 or qemu-kvm binary found")
    }
}

private fun runtimeDir(host: HostView): String? =
    host.env("XDG_RUNTIME_DIR")?.takeIf { it.startsWith("/") }?.trimEnd('/')

private fun probeLibvirtSession(host: HostView): CapabilityEvidence {
    val cap = HostCapability.LIBVIRT_SESSION
    val dir = runtimeDir(host)
        ?: return evidence(cap, CapabilityStatus.UNKNOWN, EvidenceBasis.OBSERVED, "XDG_RUNTIME_DIR is not an absolute path")
    val sockets = listOf("$dir/libvirt/virtqemud-sock", "$dir/libvirt/libvirt-sock")
    val found = sockets.firstOrNull(host::exists)
    return if (found != null) {
        evidence(cap, CapabilityStatus.AVAILABLE, EvidenceBasis.OBSERVED, "qemu:///session socket $found exists")
    } else {
        // libvirt starts per-user daemons on demand through socket activation, so a missing socket is not final.
        val installed = host.exists("/usr/bin/virsh") || host.exists("/usr/sbin/virtqemud") || host.exists("/usr/sbin/libvirtd")
        evidence(
            cap,
            if (installed) CapabilityStatus.UNKNOWN else CapabilityStatus.UNAVAILABLE,
            EvidenceBasis.INFERRED,
            if (installed) "No session socket yet; libvirt is installed and may start its user daemon on first use"
            else "No session socket and no libvirt client or daemon is installed",
        )
    }
}

private fun probeLibvirtSystem(host: HostView): CapabilityEvidence {
    val cap = HostCapability.LIBVIRT_SYSTEM
    val socket = listOf("/run/libvirt/virtqemud-sock", "/run/libvirt/libvirt-sock").firstOrNull(host::exists)
        ?: return evidence(cap, CapabilityStatus.UNAVAILABLE, EvidenceBasis.OBSERVED, "No qemu:///system socket under /run/libvirt")
    return if (host.accessible(socket, write = true)) {
        evidence(cap, CapabilityStatus.AVAILABLE, EvidenceBasis.OBSERVED, "$socket is reachable by file permission; whether libvirt authorizes this user is decided by opening qemu:///system, not by this check")
    } else {
        evidence(cap, CapabilityStatus.UNAVAILABLE, EvidenceBasis.OBSERVED, "$socket exists but the service user cannot open it; the libvirt group grants that")
    }
}

private fun probeSwtpm(host: HostView): CapabilityEvidence {
    val dirs = listOf("/usr/bin", "/usr/local/bin")
    val tpm = dirs.map { "$it/swtpm" }.firstOrNull(host::exists)
    val setup = dirs.map { "$it/swtpm_setup" }.firstOrNull(host::exists)
    return when {
        tpm != null && setup != null ->
            evidence(HostCapability.SWTPM, CapabilityStatus.AVAILABLE, EvidenceBasis.OBSERVED, "Found $tpm and $setup")
        tpm != null ->
            evidence(HostCapability.SWTPM, CapabilityStatus.UNAVAILABLE, EvidenceBasis.OBSERVED, "swtpm is installed but swtpm_setup is missing")
        else ->
            evidence(HostCapability.SWTPM, CapabilityStatus.UNAVAILABLE, EvidenceBasis.OBSERVED, "swtpm is not installed")
    }
}

/** What the QEMU firmware descriptors for x86_64 UEFI say. */
internal data class FirmwareFacts(val uefiFiles: List<String>, val secureBootFiles: List<String>, val unreadable: Int)

private val lenientJson = Json { ignoreUnknownKeys = true }

/**
 * Parses one QEMU firmware descriptor (docs/interop/firmware.json). Returns a pair of
 * (offers x86_64 UEFI, offers secure boot with enrolled keys), or null when the text is not a descriptor.
 */
internal fun parseFirmwareDescriptor(text: String): Pair<Boolean, Boolean>? = try {
    val root = lenientJson.parseToJsonElement(text).jsonObject
    val interfaces = root.stringList("interface-types")
    val features = root.stringList("features")
    val targets = (root["targets"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.get("architecture")?.jsonPrimitive?.content }
    val uefi = "uefi" in interfaces && "x86_64" in targets
    uefi to (uefi && "secure-boot" in features && "enrolled-keys" in features)
} catch (_: RuntimeException) {
    // Malformed JSON and unexpected element types both surface as runtime exceptions.
    null
}

private fun JsonObject.stringList(key: String): List<String> =
    (this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content }.orEmpty()

private fun firmwareFacts(host: HostView): FirmwareFacts {
    val seen = mutableSetOf<String>()
    val uefi = mutableListOf<String>()
    val secure = mutableListOf<String>()
    var unreadable = 0
    // /etc overrides /usr/share by file name, as libvirt resolves them.
    for (dir in FIRMWARE_DIRS) {
        for (path in host.list(dir).filter { it.endsWith(".json") }) {
            val name = path.substringAfterLast('/')
            if (!seen.add(name)) continue
            val parsed = host.readText(path)?.let(::parseFirmwareDescriptor)
            if (parsed == null) {
                unreadable++
                continue
            }
            if (parsed.first) uefi += name
            if (parsed.second) secure += name
        }
    }
    return FirmwareFacts(uefi, secure, unreadable)
}

private fun probeUefi(facts: FirmwareFacts): CapabilityEvidence =
    if (facts.uefiFiles.isNotEmpty()) {
        evidence(HostCapability.OVMF_UEFI, CapabilityStatus.AVAILABLE, EvidenceBasis.OBSERVED, "x86_64 UEFI descriptors: ${facts.uefiFiles.joinToString()}")
    } else {
        evidence(
            HostCapability.OVMF_UEFI, CapabilityStatus.UNAVAILABLE, EvidenceBasis.OBSERVED,
            "No x86_64 UEFI firmware descriptor found" + if (facts.unreadable > 0) " (${facts.unreadable} unreadable)" else "",
        )
    }

private fun probeSecureBoot(facts: FirmwareFacts): CapabilityEvidence =
    if (facts.secureBootFiles.isNotEmpty()) {
        evidence(HostCapability.OVMF_SECURE_BOOT, CapabilityStatus.AVAILABLE, EvidenceBasis.OBSERVED, "Secure boot with enrolled keys: ${facts.secureBootFiles.joinToString()}")
    } else {
        evidence(HostCapability.OVMF_SECURE_BOOT, CapabilityStatus.UNAVAILABLE, EvidenceBasis.OBSERVED, "No descriptor offers secure boot with enrolled keys")
    }

private fun probeVirtiofs(host: HostView): CapabilityEvidence {
    val found = VIRTIOFSD.firstOrNull(host::exists)
    return if (found != null) {
        evidence(HostCapability.VIRTIOFS, CapabilityStatus.AVAILABLE, EvidenceBasis.OBSERVED, "Found $found")
    } else {
        evidence(HostCapability.VIRTIOFS, CapabilityStatus.UNAVAILABLE, EvidenceBasis.OBSERVED, "virtiofsd is not installed")
    }
}

private fun probeModule(host: HostView, capability: HostCapability, file: String, label: String): CapabilityEvidence {
    val dir = QEMU_MODULE_DIRS.firstOrNull { host.exists("$it/$file") }
    return if (dir != null) {
        evidence(capability, CapabilityStatus.AVAILABLE, EvidenceBasis.OBSERVED, "Found $dir/$file")
    } else if (QEMU_BINARIES.none(host::exists)) {
        evidence(capability, CapabilityStatus.UNKNOWN, EvidenceBasis.INFERRED, "QEMU is not installed, so the $label could not be checked")
    } else {
        evidence(capability, CapabilityStatus.UNAVAILABLE, EvidenceBasis.OBSERVED, "$file is not installed under any QEMU module directory")
    }
}

private fun probeVnc(host: HostView): CapabilityEvidence =
    if (QEMU_BINARIES.any(host::exists)) {
        evidence(HostCapability.VNC, CapabilityStatus.AVAILABLE, EvidenceBasis.INFERRED, "VNC is built into the QEMU emulator; its build options were not queried")
    } else {
        evidence(HostCapability.VNC, CapabilityStatus.UNKNOWN, EvidenceBasis.INFERRED, "QEMU is not installed")
    }

private val CDI_SPECS = listOf("/etc/cdi/nvidia.yaml", "/var/run/cdi/nvidia.yaml", "/run/cdi/nvidia.yaml", "/etc/cdi/nvidia.json")

private fun probeNvidiaCdi(host: HostView): CapabilityEvidence {
    val cap = HostCapability.NVIDIA_CDI
    val spec = CDI_SPECS.firstOrNull(host::exists)
    if (spec != null) return evidence(cap, CapabilityStatus.AVAILABLE, EvidenceBasis.OBSERVED, "CDI spec $spec exists")
    val tool = listOf("/usr/bin/nvidia-ctk", "/usr/local/bin/nvidia-ctk").firstOrNull(host::exists)
    return if (tool != null) {
        evidence(cap, CapabilityStatus.UNAVAILABLE, EvidenceBasis.OBSERVED, "No CDI spec yet; $tool can generate /etc/cdi/nvidia.yaml (a host change, not made here)")
    } else {
        evidence(cap, CapabilityStatus.UNAVAILABLE, EvidenceBasis.OBSERVED, "No NVIDIA CDI spec and no nvidia-ctk to generate one")
    }
}

private fun probeNvidiaNodes(host: HostView): CapabilityEvidence {
    val cap = HostCapability.NVIDIA_DEVICE_NODES
    val control = "/dev/nvidiactl"
    if (!host.exists(control)) return evidence(cap, CapabilityStatus.UNAVAILABLE, EvidenceBasis.OBSERVED, "No $control; the NVIDIA driver is not loaded")
    val gpus = host.list("/dev").filter { Regex("nvidia[0-9]+").matches(it.substringAfterLast('/')) }
    return when {
        !host.accessible(control, write = true) ->
            evidence(cap, CapabilityStatus.UNAVAILABLE, EvidenceBasis.OBSERVED, "$control exists but the service user cannot open it")
        gpus.isEmpty() ->
            evidence(cap, CapabilityStatus.UNAVAILABLE, EvidenceBasis.OBSERVED, "$control opens but no /dev/nvidiaN device exists")
        gpus.none { host.accessible(it, write = true) } ->
            evidence(cap, CapabilityStatus.UNAVAILABLE, EvidenceBasis.OBSERVED, "${gpus.size} NVIDIA device node(s) exist but none opens for the service user")
        else -> evidence(cap, CapabilityStatus.AVAILABLE, EvidenceBasis.OBSERVED, "$control and ${gpus.size} GPU node(s) open for the service user")
    }
}

private fun probeRenderNode(host: HostView): CapabilityEvidence {
    val cap = HostCapability.DRI_RENDER_NODE
    val nodes = host.list("/dev/dri").filter { it.substringAfterLast('/').startsWith("renderD") }
    return when {
        nodes.isEmpty() -> evidence(cap, CapabilityStatus.UNAVAILABLE, EvidenceBasis.OBSERVED, "No DRM render node under /dev/dri")
        nodes.any { host.accessible(it, write = true) } ->
            evidence(cap, CapabilityStatus.AVAILABLE, EvidenceBasis.OBSERVED, "Render node ${nodes.first { host.accessible(it, write = true) }} opens for the service user")
        else -> evidence(cap, CapabilityStatus.UNAVAILABLE, EvidenceBasis.OBSERVED, "${nodes.size} render node(s) exist but none opens for the service user; check the render group")
    }
}

private val BRIDGE_CONF = listOf("/etc/qemu/bridge.conf", "/etc/qemu-kvm/bridge.conf")
private val BRIDGE_HELPERS = listOf("/usr/libexec/qemu-bridge-helper", "/usr/lib/qemu/qemu-bridge-helper", "/usr/lib64/qemu-kvm/qemu-bridge-helper")

/** The bridges a helper policy allows, and whether it could be read. */
internal data class BridgePolicy(val names: List<String>, val readable: Boolean, val source: String?)

/**
 * Parses qemu-bridge-helper's `bridge.conf`: `allow NAME`, `allow all`, `deny NAME`, `deny all` and `include FILE`
 * lines. A deny always wins over an allow for the same bridge, and `allow all` is reported as no name list because
 * the policy then permits any bridge; [includes] resolves included files.
 */
internal fun parseBridgePolicy(text: String, includes: (String) -> String? = { null }, depth: Int = 0): Pair<Set<String>, Set<String>> {
    val allow = mutableSetOf<String>()
    val deny = mutableSetOf<String>()
    for (raw in text.lineSequence()) {
        val line = raw.substringBefore('#').trim()
        val parts = line.split(Regex("\\s+"))
        if (parts.size != 2) continue
        when (parts[0]) {
            "allow" -> allow += parts[1]
            "deny" -> deny += parts[1]
            "include" -> if (depth < 4) includes(parts[1])?.let {
                val (a, d) = parseBridgePolicy(it, includes, depth + 1)
                allow += a
                deny += d
            }
        }
    }
    return allow to deny
}

private fun allowedBridges(host: HostView): BridgePolicy {
    val path = BRIDGE_CONF.firstOrNull(host::exists) ?: return BridgePolicy(emptyList(), false, null)
    val text = host.readText(path) ?: return BridgePolicy(emptyList(), false, path)
    val (allow, deny) = parseBridgePolicy(text, host::readText)
    if ("all" in deny) return BridgePolicy(emptyList(), true, path)
    // `allow all` permits any name, which a name list cannot say; it is reported through the evidence detail.
    val names = allow.filter { it != "all" && it !in deny }.sorted()
    // With `allow all`, list "all" and each denied bridge as "!NAME" so a caller can still tell them apart.
    return BridgePolicy(if ("all" in allow) listOf("all") + deny.sorted().map { "!$it" } else names, true, path)
}

private fun probeBridgeHelper(host: HostView, policy: BridgePolicy): CapabilityEvidence {
    val cap = HostCapability.QEMU_BRIDGE_HELPER
    val helper = BRIDGE_HELPERS.firstOrNull(host::exists)
        ?: return evidence(cap, CapabilityStatus.UNAVAILABLE, EvidenceBasis.OBSERVED, "qemu-bridge-helper is not installed")
    return when {
        policy.source == null -> evidence(cap, CapabilityStatus.UNAVAILABLE, EvidenceBasis.OBSERVED, "$helper exists but no bridge.conf allows any bridge")
        !policy.readable -> evidence(cap, CapabilityStatus.UNKNOWN, EvidenceBasis.OBSERVED, "${policy.source} could not be read")
        policy.names.isEmpty() -> evidence(cap, CapabilityStatus.UNAVAILABLE, EvidenceBasis.OBSERVED, "${policy.source} allows no bridge")
        else -> evidence(
            cap, CapabilityStatus.AVAILABLE, EvidenceBasis.OBSERVED,
            "$helper with ${policy.source} allowing ${policy.names.joinToString()}; the helper must also be setuid, which was not checked",
        )
    }
}
