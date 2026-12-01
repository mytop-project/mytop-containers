package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.ContainerLifecycleReply
import dev.droidtop.shared.containers.engine.EngineRequest
import java.io.IOException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread

private val fullId = Regex("[a-f0-9]{64}")
private val stateName = Regex("[a-z][a-z-]{0,31}")
private const val MAX_OUTPUT = 4096
internal fun podmanTimeoutSeconds(operation: String): Long = if (operation == "inspect") 5L else 25L

internal fun isContainerId(id: String): Boolean = fullId.matches(id)

internal class RootlessPodman(val allowedId: String) {
    private val operationLock = ReentrantLock()
    private var activeProcess: Process? = null

    init {
        require(isContainerId(allowedId)) { "Configure Podman with a full 64-character lowercase container ID" }
    }

    fun execute(request: EngineRequest): ContainerLifecycleReply {
        val (operation, operands) = when (request) {
            is EngineRequest.Start -> "start" to request.containers
            is EngineRequest.Inspect -> "inspect" to request.containers
            is EngineRequest.Stop -> "stop" to request.containers
            else -> return ContainerLifecycleReply.Invalid("Expected start, inspect, or stop")
        }
        if (operands.singleOrNull() != allowedId) {
            return ContainerLifecycleReply.Invalid("Only the configured container ID is allowed")
        }
        if (!operationLock.tryLock()) {
            return ContainerLifecycleReply.Failed("A Podman operation is already running. Try again after it completes")
        }
        return try {
            if (activeProcess?.isAlive == true) {
                ContainerLifecycleReply.Failed("The previous Podman process is still stopping. Try again once it exits")
            } else {
                activeProcess = null
                runOperation(operation)
            }
        } finally {
            operationLock.unlock()
        }
    }

    private fun runOperation(operation: String): ContainerLifecycleReply {
        val args = when (operation) {
            "inspect" -> listOf("inspect", "--format", "{{.State.Status}}")
            "stop" -> listOf("stop", "--time", "10")
            else -> listOf("start")
        }
        val process = try {
            ProcessBuilder(listOf("/usr/bin/podman", "--remote=false", "container") + args + listOf("--", allowedId))
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .apply {
                    environment().remove("CONTAINER_HOST")
                    environment().remove("CONTAINER_CONNECTION")
                }
                .start()
        } catch (_: IOException) {
            return ContainerLifecycleReply.Unavailable("Could not start local Podman at /usr/bin/podman")
        }

        activeProcess = process
        val output = FutureTask {
            process.inputStream.use { stream ->
                stream.readNBytes(MAX_OUTPUT + 1).also { if (it.size > MAX_OUTPUT) process.destroyForcibly() }
            }
        }
        try {
            process.outputStream.close()
            thread(name = "podman-output", isDaemon = true) { output.run() }
            if (!process.waitFor(podmanTimeoutSeconds(operation), TimeUnit.SECONDS)) {
                return ContainerLifecycleReply.Failed("Podman timed out. The container state is unconfirmed")
            }
            val bytes = output.get(1, TimeUnit.SECONDS)
            if (bytes.size > MAX_OUTPUT) return ContainerLifecycleReply.Failed("Podman exceeded the output limit")
            val code = process.exitValue()
            if (code != 0) return ContainerLifecycleReply.Failed("Podman rejected the operation", code)
            val state = if (operation == "inspect") {
                bytes.toString(Charsets.UTF_8).trim().takeIf(stateName::matches)
                    ?: return ContainerLifecycleReply.Failed("Podman returned an invalid container state")
            } else null
            return ContainerLifecycleReply.Completed(operation, allowedId, state)
        } catch (_: TimeoutException) {
            return ContainerLifecycleReply.Failed("Podman output did not close. The container state is unconfirmed")
        } catch (_: java.util.concurrent.ExecutionException) {
            return ContainerLifecycleReply.Failed("Could not read Podman's result. The container state is unconfirmed")
        } catch (_: IOException) {
            return ContainerLifecycleReply.Failed("Could not exchange data with Podman")
        } finally {
            if (process.isAlive) process.destroyForcibly()
            // Forced termination is asynchronous. Leave the process tracked
            // until it exits so a retry cannot overlap the previous operation.
            if (!process.isAlive) activeProcess = null
            output.cancel(true)
        }
    }
}
