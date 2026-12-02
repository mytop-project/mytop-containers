package dev.droidtop.shared.containers.agent

import java.io.Closeable
import java.io.IOException
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

internal data class VmExecution(val id: String, val domainId: Int)

/** Active QEMU IDs are meaningful only while this private provider connection is alive. */
internal class LibvirtExecutionObserver(private val enrolledUuid: String) : Closeable {
    private data class Session(
        val process: Process,
        var activation: VmExecution? = null,
    )

    private val lock = ReentrantLock()
    private var session: Session? = null
    private var retiring: Process? = null
    private var closed = false

    fun observe(): VmExecution? {
        // Another request may be checking this VM at the same time.
        // Allow a brief handoff without blocking behind a stalled provider indefinitely.
        val acquired = try {
            lock.tryLock(1200, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return null
        }
        if (!acquired) return null
        try {
            if (closed || retiring?.isAlive == true) return null
            retiring = null
            if (session?.process?.isAlive == false) retireSession()
            val current = session ?: openSession().also { session = it }
            val process = current.process
            val line = FutureTask { readDomainId(process) }
            try {
                thread(name = "libvirt-execution-observer", isDaemon = true) { line.run() }
                process.outputStream.write('\n'.code)
                process.outputStream.flush()
                val response = line.get(1200, TimeUnit.MILLISECONDS)
                if (response == "-") {
                    current.activation = null
                    return null
                }
                val domainId = response.toIntOrNull()?.takeIf { it > 0 }
                    ?: throw IOException("Invalid provider activation")
                current.activation?.takeIf { it.domainId == domainId }?.let { return it }
                val evidence = "libvirt-qemu-session:${UUID.randomUUID()}:$enrolledUuid:$domainId"
                val digest = MessageDigest.getInstance("SHA-256").digest(evidence.toByteArray(Charsets.US_ASCII))
                return VmExecution(HexFormat.of().formatHex(digest), domainId).also {
                    current.activation = it
                }
            } finally {
                line.cancel(true)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            retireSession()
            return null
        } catch (_: IOException) {
            retireSession()
            return null
        } catch (_: ExecutionException) {
            retireSession()
            return null
        } catch (_: TimeoutException) {
            retireSession()
            return null
        } finally {
            lock.unlock()
        }
    }

    fun invalidateActivation() = lock.withLock {
        session?.activation = null
    }

    override fun close() = lock.withLock {
        closed = true
        retireSession()
    }

    private fun openSession(): Session = Session(
        ProcessBuilder("/usr/bin/python3", "-I", "-u", "-c", OBSERVE_EXECUTION, enrolledUuid)
            .redirectError(ProcessBuilder.Redirect.INHERIT).start(),
    )

    private fun retireSession() {
        val old = session?.process ?: return
        session = null
        if (old.isAlive) {
            old.destroyForcibly()
            retiring = old
        }
        runCatching { old.outputStream.close() }
    }

    private fun readDomainId(process: Process): String {
        val result = StringBuilder()
        repeat(12) {
            val byte = process.inputStream.read()
            if (byte == '\n'.code) return result.toString()
            if (byte == -1) throw IOException("Provider observation connection closed")
            result.append(byte.toChar())
        }
        throw IOException("Provider activation reply exceeded the byte limit")
    }
}

private val OBSERVE_EXECUTION = """
    import sys
    import libvirt

    uuid = sys.argv[1]
    connection = libvirt.openReadOnly("qemu:///session")
    try:
        if connection.getType() != "QEMU" or connection.getURI() != "qemu:///session":
            raise RuntimeError("The observer could not identify the local QEMU session")
        for _ in sys.stdin:
            try:
                domain = connection.lookupByUUIDString(uuid)
                active_id = domain.ID() if domain.UUIDString() == uuid and domain.isActive() else -1
            except libvirt.libvirtError as error:
                if error.get_error_code() != libvirt.VIR_ERR_NO_DOMAIN:
                    raise
                active_id = -1
            print(active_id if active_id > 0 else "-")
    finally:
        connection.close()
""".trimIndent()
