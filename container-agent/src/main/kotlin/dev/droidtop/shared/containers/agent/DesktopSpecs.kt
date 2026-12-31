package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.LibvirtCapabilityReply
import dev.droidtop.shared.containers.engine.LibvirtConnection
import dev.droidtop.shared.containers.engine.HostCapabilityReport
import dev.droidtop.shared.containers.engine.IntegratedGpu
import dev.droidtop.shared.containers.engine.IntegratedSpec
import dev.droidtop.shared.containers.engine.VmSpec
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import kotlinx.serialization.Serializable

@Serializable
internal data class DesktopValidateReply(val ok: Boolean, val problems: List<String>)

private val STAGED_NAME = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}")
private const val MAX_SPEC_BYTES = 64 * 1024

/** The settings page writes a spec into [dir], then asks to validate it by name: a spec does not fit in a request line. */
internal fun readStagedSpec(dir: Path, name: String): String? {
    if (!STAGED_NAME.matches(name)) return null
    val file = dir.resolve("$name.json")
    if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAX_SPEC_BYTES) return null
    return Files.readString(file)
}

/** Checks a spec with the same constructors and host requirements creation uses. Creates nothing. */
internal fun validateSpec(
    kind: String,
    text: String,
    /** Asks the connection the spec names, so a system spec is judged by `qemu:///system` and never by the session. */
    libvirt: (LibvirtConnection) -> LibvirtCapabilityReply? = { null },
    serviceIdentity: () -> ServiceIdentity? = { readServiceIdentity() },
    host: () -> HostCapabilityReport,
): DesktopValidateReply = try {
    when (kind) {
        "vm" -> {
            val spec = desktopJson.decodeFromString(VmSpec.serializer(), text)
            val hostReport = host()
            // The same two-witness decision vm-define makes, so the form and Create cannot disagree about UEFI.
            val reply = libvirt(spec.connection)
            val guest = (reply as? LibvirtCapabilityReply.Report)?.report?.guest(spec.arch.libvirtName)
            val mismatch = (reply as? LibvirtCapabilityReply.Report)?.report?.connection?.takeIf { it != spec.connection }
                ?.let { listOf("The capability report is for ${it.uri}, not ${spec.connection.uri}") }.orEmpty()
            val unavailable = (reply as? LibvirtCapabilityReply.Unavailable)?.let { listOf("libvirt: ${it.reason}") }.orEmpty()
            val version = (reply as? LibvirtCapabilityReply.Report)?.report?.libvirtVersion
            val identity = if (spec.connection == LibvirtConnection.SYSTEM && usesHostFolders(spec)) serviceIdentity() else null
            val missing = requiredHostCapabilities(spec).filterNot(hostReport::usable).toSet()
            val unmet = mismatch + unavailable + unmetHostRequirements(spec, hostReport, guest) +
                systemShareProblems(spec, hostReport, version, identity, missing) +
                ((reply as? LibvirtCapabilityReply.Report)?.let { unmetGuestRequirements(spec, it.report, hostReport) }.orEmpty())
            DesktopValidateReply(unmet.isEmpty(), unmet)
        }
        "container" -> {
            val spec = desktopJson.decodeFromString(IntegratedSpec.serializer(), text)
            // Devices and sound are judged by the same fresh probe creation uses, so a stale or never-granted node is
            // reported here instead of after the person presses Create.
            // A spec that asks for no device or sound needs no probe at all.
            val usesDevices = spec.audio || spec.devices.isNotEmpty() || spec.gpu != IntegratedGpu.NONE
            val unmet = if (usesDevices) integratedDeviceProblems(host(), spec) else emptyList()
            DesktopValidateReply(unmet.isEmpty(), unmet)
        }
        else -> DesktopValidateReply(false, listOf("Unknown spec kind"))
    }
} catch (error: IllegalArgumentException) {
    // SerializationException is an IllegalArgumentException; constructors report their own readable rule.
    DesktopValidateReply(false, listOf(error.message?.lineSequence()?.firstOrNull() ?: "The spec is not valid"))
}
