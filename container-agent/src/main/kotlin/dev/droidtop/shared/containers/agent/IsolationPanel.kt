package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.CompartmentBackend
import dev.droidtop.shared.containers.engine.CompartmentCapabilitiesReply
import dev.droidtop.shared.containers.engine.CompartmentGuarantee
import dev.droidtop.shared.containers.engine.CompartmentResidualAuthority
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal enum class ClaimVerdict {
    /** The daemon observed this guarantee on the running instance. */
    PROVEN,

    /** Not observed. This is the absence of evidence, never a statement that the guarantee is violated or holds. */
    NOT_PROVEN,
}

@Serializable
internal data class IsolationClaim(
    val guarantee: CompartmentGuarantee,
    val required: Boolean,
    val verdict: ClaimVerdict,
    val evidence: String,
)

@Serializable
internal data class IsolationResidual(val authority: CompartmentResidualAuthority, val planned: Boolean, val text: String)

@Serializable
internal sealed interface DesktopIsolationReply {
    @Serializable
    @SerialName("panel")
    data class Panel(
        val compartmentId: String,
        val kind: CompartmentBackend,
        val runtimeState: String?,
        val claims: List<IsolationClaim>,
        val residual: List<IsolationResidual>,
        val unmet: Set<CompartmentGuarantee>,
        val note: String,
    ) : DesktopIsolationReply

    @Serializable
    @SerialName("unavailable")
    data class Unavailable(val reason: String) : DesktopIsolationReply
}

internal const val ISOLATION_NOTE =
    "Only guarantees the daemon observed are marked proven. A guarantee that is not proven is not claimed, even if it may hold."

internal fun residualText(authority: CompartmentResidualAuthority): String = when (authority) {
    CompartmentResidualAuthority.SHARED_HOST_KERNEL -> "Shares the host kernel: a kernel flaw affects the host."
    CompartmentResidualAuthority.HOST_FILESYSTEM_PASSTHROUGH -> "Has host files passed through."
    CompartmentResidualAuthority.EXTERNAL_FILESYSTEM_SERVICE -> "Reaches files through an external filesystem service."
    CompartmentResidualAuthority.SHARED_HOME_DIRECTORY -> "Shares your home directory."
    CompartmentResidualAuthority.SHARED_USER_RUNTIME_DIR -> "Shares your user runtime directory."
    CompartmentResidualAuthority.SHARED_DISPLAY_SOCKET -> "Shares the display socket: it can see and inject into your windows."
    CompartmentResidualAuthority.SHARED_AUDIO_SOCKET -> "Shares the audio socket."
    CompartmentResidualAuthority.HOST_DEVICE_NODES -> "Has host device nodes."
    CompartmentResidualAuthority.HOST_GPU_DRI -> "Has direct access to the GPU render nodes."
    CompartmentResidualAuthority.HOST_GPU_NVIDIA -> "Has direct access to the NVIDIA devices."
    CompartmentResidualAuthority.CONTAINER_ENGINE_SOCKET -> "Holds a container engine socket: it can start containers with the engine's access."
    CompartmentResidualAuthority.HOST_NAMESPACES -> "Shares host namespaces."
    CompartmentResidualAuthority.PRIVILEGED_CONTAINER -> "Runs privileged."
    CompartmentResidualAuthority.RELAXED_CONFINEMENT -> "Runs with confinement relaxed."
    CompartmentResidualAuthority.HOST_INTEGRATION_UNVERIFIED ->
        "Its configuration could not be read, so none of the sharing listed here can be ruled out."
}

internal fun isolationPanel(report: CompartmentCapabilitiesReply.Report, kind: CompartmentBackend): DesktopIsolationReply.Panel {
    val observed = report.runtimeState != null && report.runtimeUnavailableReason == null
    val effective = report.capabilities.effectiveGuarantees
    val claims = CompartmentGuarantee.entries.map { guarantee ->
        val proven = observed && guarantee in effective
        val evidence = when {
            proven -> "Observed on the running instance" + (report.executionId?.let { " (execution ${it.take(12)})" } ?: "")
            guarantee in report.plannedGuarantees -> "Planned for the next start; not enforced yet"
            !observed -> report.runtimeUnavailableReason ?: "The workload was not observed"
            else -> "No evidence from the daemon"
        }
        IsolationClaim(guarantee, guarantee in report.requiredGuarantees, if (proven) ClaimVerdict.PROVEN else ClaimVerdict.NOT_PROVEN, evidence)
    }
    val residual = report.capabilities.residualAuthority.sorted().map { IsolationResidual(it, false, residualText(it)) } +
        (report.plannedResidualAuthority - report.capabilities.residualAuthority).sorted().map { IsolationResidual(it, true, residualText(it)) }
    return DesktopIsolationReply.Panel(
        report.compartmentId, kind, report.runtimeState, claims, residual,
        report.requiredGuarantees.filter { g -> claims.first { it.guarantee == g }.verdict != ClaimVerdict.PROVEN }.toSet(),
        ISOLATION_NOTE,
    )
}
