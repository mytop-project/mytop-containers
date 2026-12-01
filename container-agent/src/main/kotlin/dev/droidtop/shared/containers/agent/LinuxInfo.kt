package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.EngineFeature
import dev.droidtop.shared.containers.engine.EngineFeatures
import dev.droidtop.shared.containers.engine.EngineRequest
import dev.droidtop.shared.containers.engine.FeatureState
import dev.droidtop.shared.containers.engine.LinuxKernelFacts
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal sealed interface AgentReply {
    @Serializable
    @SerialName("info")
    data class Info(val observations: EngineFeatures, val controllersRead: Boolean) : AgentReply

    @Serializable
    @SerialName("unavailable")
    data class Unavailable(val reason: String) : AgentReply

    @Serializable
    @SerialName("invalid")
    data class Invalid(val reason: String) : AgentReply
}

internal fun dispatch(request: EngineRequest): AgentReply = when (request) {
    EngineRequest.Info -> readInfo()
    else -> AgentReply.Unavailable("No Linux execution backend is configured")
}

private fun readInfo(): AgentReply {
    return try {
        val bootId = Files.readString(Path.of("/proc/sys/kernel/random/boot_id")).trim()
        if (bootId.isEmpty()) return AgentReply.Unavailable("The Linux boot ID is empty")
        val namespaces = Files.newDirectoryStream(Path.of("/proc/self/ns")).use { entries ->
            entries.mapTo(mutableSetOf()) { it.fileName.toString() }
        }
        val filesystems = Files.readString(Path.of("/proc/filesystems"))
        val states = EngineFeature.entries.associateWith { feature ->
            FeatureState(kernel = LinuxKernelFacts.supports(feature, namespaces, filesystems))
        }
        val rawControllers = if (states.getValue(EngineFeature.CGROUPS).kernel) {
            readCurrentControllers()
        } else {
            null
        }
        val controllers = rawControllers?.let(LinuxKernelFacts::parseControllers).orEmpty()
        AgentReply.Info(EngineFeatures(bootId, states, controllers), controllersRead = rawControllers != null)
    } catch (_: IOException) {
        AgentReply.Unavailable("Required Linux procfs observations could not be read")
    }
}

private fun readCurrentControllers(): String? {
    val paths = try {
        LinuxKernelFacts.cgroup2ControllerPaths(
            Files.readString(Path.of("/proc/self/cgroup")),
            Files.readString(Path.of("/proc/self/mountinfo")),
        )
    } catch (_: IOException) {
        return null
    }
    return paths.firstNotNullOfOrNull { path ->
        try {
            Files.readString(Path.of(path))
        } catch (_: IOException) {
            null
        }
    }
}
