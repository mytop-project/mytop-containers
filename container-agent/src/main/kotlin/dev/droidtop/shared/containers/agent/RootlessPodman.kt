package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.ContainerLifecycleReply
import dev.droidtop.shared.containers.engine.EngineRequest
import dev.droidtop.shared.containers.engine.ManagedContainer.Companion.isContainerId
import java.io.IOException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread

private const val MAX_OUTPUT = 4096

internal class RootlessPodman(override val allowedId: String) : ManagedContainerBackend {
    private val operationLock = ReentrantLock()
    private var activeProcess: Process? = null

    init {
        require(isContainerId(allowedId)) { "Configure Podman with a full 64-character lowercase container ID" }
    }

    override fun execute(request: EngineRequest.Lifecycle): ContainerLifecycleReply {
        if (request.containers.singleOrNull() != allowedId) {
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
                runOperation(request)
            }
        } finally {
            operationLock.unlock()
        }
    }

    private fun runOperation(request: EngineRequest.Lifecycle): ContainerLifecycleReply {
        val operation = request.operation
        val args = when (request) {
            is EngineRequest.Inspect -> listOf(operation, "--format", "{{.State.Status}}")
            is EngineRequest.Stop -> listOf(operation, "--time", "10")
            is EngineRequest.Start -> listOf(operation)
        }
        val process = try {
            ProcessBuilder(listOf("/usr/bin/podman", "--remote=false", "container") + args + listOf("--", allowedId))
                // Keep Podman diagnostics in the service log, outside the socket reply.
                .redirectError(ProcessBuilder.Redirect.INHERIT)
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
            val timeoutSeconds = if (request is EngineRequest.Inspect) 5L else 25L
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                return ContainerLifecycleReply.Failed("Podman timed out. The container state is unconfirmed")
            }
            val bytes = output.get(1, TimeUnit.SECONDS)
            if (bytes.size > MAX_OUTPUT) return ContainerLifecycleReply.Failed("Podman exceeded the output limit")
            val code = process.exitValue()
            if (code != 0) {
                val reason = if (request is EngineRequest.Inspect) {
                    "Podman could not inspect this container. Check that the configured ID exists in the service user's rootless Podman store"
                } else {
                    "Podman rejected the operation"
                }
                return ContainerLifecycleReply.Failed(reason, code)
            }
            val state = if (operation == "inspect") {
                bytes.toString(Charsets.UTF_8).trim().takeIf(containerStateName::matches)
                    ?: return ContainerLifecycleReply.Failed("Podman returned an invalid container state")
            } else null
            return ContainerLifecycleReply.Completed(operation, allowedId, state)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return ContainerLifecycleReply.Failed("The Podman request was interrupted. Refresh the container state before retrying")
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
