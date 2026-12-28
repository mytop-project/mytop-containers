package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.CompartmentGuarantee
import dev.droidtop.shared.containers.engine.CompartmentResidualAuthority
import dev.droidtop.shared.containers.engine.ContainerLifecycleReply
import dev.droidtop.shared.containers.engine.EngineRequest
import java.io.IOException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread

private const val MAX_OUTPUT = 4096

internal data class RuntimeObservation(
    val state: String,
    val effectiveGuarantees: Set<CompartmentGuarantee> = emptySet(),
    val plannedGuarantees: Set<CompartmentGuarantee> = emptySet(),
    val residualAuthority: Set<CompartmentResidualAuthority> = emptySet(),
    val plannedResidualAuthority: Set<CompartmentResidualAuthority> = emptySet(),
    val executionId: String? = null,
    val providerDomainId: Int? = null,
    val podmanResourceIdentity: PodmanResourceIdentity? = null,
    val podmanCpuShares: Int? = null,
    val podmanMemoryBytes: Long? = null,
    val podmanCombinedMemorySwapBytes: Long? = null,
)

/** A bounded subprocess provider with one operation in flight per runtime. */
internal abstract class ProcessLifecycleBackend(
    final override val allowedId: String,
    private val providerName: String,
) : ManagedContainerBackend {
    private val operationLock = ReentrantLock()
    @Volatile
    private var activeProcess: Process? = null
    @Volatile
    private var closed = false

    override fun close() {
        closed = true
        activeProcess?.destroyForcibly()
    }

    override fun hasRunningHelper(): Boolean = activeProcess?.isAlive == true

    override fun execute(request: EngineRequest.Lifecycle): ContainerLifecycleReply = executeOperation(request)

    override fun inspectRuntime(): BackendInspection {
        var observation: RuntimeObservation? = null
        val reply = executeOperation(EngineRequest.Inspect(listOf(allowedId))) { observation = it }
        return BackendInspection(reply, observation)
    }

    protected fun executeOperation(
        request: EngineRequest.Lifecycle,
        processBuilder: ProcessBuilder = command(request),
        confirmsOutput: (String) -> Boolean = { true },
        onInspect: (RuntimeObservation) -> Unit = {},
    ): ContainerLifecycleReply {
        if (request.containers.singleOrNull() != allowedId) {
            return ContainerLifecycleReply.Invalid("Only the configured runtime ID is allowed")
        }
        return executeRuntimeOperation(
            request.operation, processBuilder, { failedOperation(request, it) }, confirmsOutput, onInspect,
        )
    }

    protected fun executeRuntimeOperation(
        operation: String,
        processBuilder: ProcessBuilder,
        onFailure: (Int) -> ContainerLifecycleReply,
        confirmsOutput: (String) -> Boolean = { true },
        onInspect: (RuntimeObservation) -> Unit = {},
    ): ContainerLifecycleReply = withRuntimeOperation({ ContainerLifecycleReply.Failed(it) }) {
        runOperation(operation, processBuilder, onFailure, confirmsOutput, onInspect)
    }

    /** Own one runtime operation until its helper exits, including after forced cancellation. */
    protected fun <T> withRuntimeOperation(busy: (String) -> T, operation: () -> T): T {
        if (!operationLock.tryLock()) {
            return busy("A $providerName operation is already running. Try again after it completes")
        }
        return try {
            if (closed) {
                busy("The local $providerName provider is stopping")
            } else if (activeProcess?.isAlive == true) {
                busy("The previous $providerName process is still stopping. Try again once it exits")
            } else {
                activeProcess = null
                operation()
            }
        } finally {
            if (activeProcess?.isAlive != true) activeProcess = null
            operationLock.unlock()
        }
    }

    protected fun startRuntimeProcess(command: ProcessBuilder): Process {
        check(operationLock.isHeldByCurrentThread && activeProcess == null)
        if (closed) throw IOException("The local $providerName provider is stopping")
        return command.redirectError(ProcessBuilder.Redirect.INHERIT).start().also { process ->
            activeProcess = process
            // Retirement can race with starting the subprocess.
            if (closed) {
                process.destroyForcibly()
                throw IOException("The local $providerName provider is stopping")
            }
        }
    }

    /** What the provider said was wrong in the last failed operation, or null. Operations are serialized per runtime. */
    @Volatile
    protected var lastProviderText: String? = null

    protected abstract fun command(request: EngineRequest.Lifecycle): ProcessBuilder

    protected open fun decodeObservation(output: String): RuntimeObservation? =
        output.takeIf(containerStateName::matches)?.let { RuntimeObservation(it) }

    protected abstract fun failureReason(request: EngineRequest.Lifecycle): String

    protected open fun failedOperation(request: EngineRequest.Lifecycle, code: Int): ContainerLifecycleReply =
        ContainerLifecycleReply.Failed(failureReason(request), code)

    private fun runOperation(
        operation: String,
        processBuilder: ProcessBuilder,
        onFailure: (Int) -> ContainerLifecycleReply,
        confirmsOutput: (String) -> Boolean,
        onInspect: (RuntimeObservation) -> Unit,
    ): ContainerLifecycleReply {
        val process = try {
            startRuntimeProcess(processBuilder)
        } catch (_: IOException) {
            return ContainerLifecycleReply.Unavailable("Could not start the local $providerName provider")
        }

        val output = FutureTask {
            process.inputStream.use { stream ->
                stream.readNBytes(MAX_OUTPUT + 1).also { if (it.size > MAX_OUTPUT) process.destroyForcibly() }
            }
        }
        try {
            process.outputStream.close()
            thread(name = "runtime-output", isDaemon = true) { output.run() }
            val timeoutSeconds = if (operation == "inspect") 5L else 25L
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                return ContainerLifecycleReply.Failed("$providerName timed out. The runtime state is unconfirmed")
            }
            val bytes = output.get(1, TimeUnit.SECONDS)
            if (bytes.size > MAX_OUTPUT) return ContainerLifecycleReply.Failed("$providerName exceeded the output limit")
            val code = process.exitValue()
            if (code != 0) {
                // The provider's own words for a failure, when it gave them, so a person is not told to "check the log".
                lastProviderText = providerErrorText(bytes.toString(Charsets.UTF_8))
                return onFailure(code)
            }
            val result = bytes.toString(Charsets.UTF_8).trim()
            if (!confirmsOutput(result)) return ContainerLifecycleReply.Failed("$providerName did not confirm the operation for the enrolled runtime")
            val state = if (operation == "inspect") {
                val observation = decodeObservation(result)
                    ?: return ContainerLifecycleReply.Failed("$providerName returned an invalid runtime observation")
                onInspect(observation)
                observation.state
            } else null
            return ContainerLifecycleReply.Completed(operation, allowedId, state)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return ContainerLifecycleReply.Failed("The $providerName request was interrupted. Refresh the runtime state before retrying")
        } catch (_: TimeoutException) {
            return ContainerLifecycleReply.Failed("$providerName output did not close. The runtime state is unconfirmed")
        } catch (_: java.util.concurrent.ExecutionException) {
            return ContainerLifecycleReply.Failed("Could not read ${providerName}'s result. The runtime state is unconfirmed")
        } catch (_: IOException) {
            return ContainerLifecycleReply.Failed("Could not exchange data with $providerName")
        } finally {
            if (process.isAlive) process.destroyForcibly()
            output.cancel(true)
        }
    }
}

private const val PROVIDER_ERROR_MARKER = "libvirt-error: "

/**
 * The provider's own error message from its output: the first line that starts with the marker, without control characters,
 * on one line and short enough to show. Null when it gave none.
 */
internal fun providerErrorText(output: String): String? =
    output.lineSequence()
        .firstOrNull { it.startsWith(PROVIDER_ERROR_MARKER) }
        ?.removePrefix(PROVIDER_ERROR_MARKER)
        ?.filterNot { it.isISOControl() }
        ?.trim()
        ?.take(200)
        ?.takeIf { it.isNotEmpty() }

/** A failure sentence that carries the provider's reason when there is one. */
internal fun failureWithReason(prefix: String, providerText: String?, fallback: String): String =
    if (providerText == null) fallback else "$prefix: ${providerText.trimEnd('.')}."
