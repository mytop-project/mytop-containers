package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.LibvirtCapabilityReply
import dev.droidtop.shared.containers.engine.HostCapabilityReport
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
    libvirt: () -> LibvirtCapabilityReply? = { null },
    host: () -> HostCapabilityReport,
): DesktopValidateReply = try {
    when (kind) {
        "vm" -> {
            val spec = desktopJson.decodeFromString(VmSpec.serializer(), text)
            val hostReport = host()
            // The same two-witness decision vm-define makes, so the form and Create cannot disagree about UEFI.
            val reply = libvirt()
            val guest = (reply as? LibvirtCapabilityReply.Report)?.report?.guest(spec.arch.libvirtName)
            val unmet = unmetHostRequirements(spec, hostReport, guest) +
                ((reply as? LibvirtCapabilityReply.Report)?.let { unmetGuestRequirements(spec, it.report, hostReport) }.orEmpty())
            DesktopValidateReply(unmet.isEmpty(), unmet)
        }
        "container" -> {
            desktopJson.decodeFromString(IntegratedSpec.serializer(), text)
            DesktopValidateReply(true, emptyList())
        }
        else -> DesktopValidateReply(false, listOf("Unknown spec kind"))
    }
} catch (error: IllegalArgumentException) {
    // SerializationException is an IllegalArgumentException; constructors report their own readable rule.
    DesktopValidateReply(false, listOf(error.message?.lineSequence()?.firstOrNull() ?: "The spec is not valid"))
}
