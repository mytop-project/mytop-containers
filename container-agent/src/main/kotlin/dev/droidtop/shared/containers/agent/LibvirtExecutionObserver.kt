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
internal class LibvirtExecutionObserver(
    private val enrolledUuid: String,
    private val connection: dev.droidtop.shared.containers.engine.LibvirtConnection = dev.droidtop.shared.containers.engine.LibvirtConnection.SESSION,
) : Closeable {
    private data class Session(
        val process: Process,
        var activation: VmExecution? = null,
        var providerGeneration: Long? = null,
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
            val line = FutureTask { readActivation(process) }
            try {
                thread(name = "libvirt-execution-observer", isDaemon = true) { line.run() }
                process.outputStream.write('\n'.code)
                process.outputStream.flush()
                val response = line.get(1200, TimeUnit.MILLISECONDS)
                if (response == "-") {
                    current.activation = null
                    return null
                }
                val domainId = response.substringBefore(':').toIntOrNull()?.takeIf { it > 0 }
                    ?: throw IOException("Invalid provider activation")
                val providerGeneration = response.substringAfter(':', "").toLongOrNull()?.takeIf { it >= 0 }
                    ?: throw IOException("Invalid provider lifecycle generation")
                current.activation?.takeIf {
                    it.domainId == domainId && current.providerGeneration == providerGeneration
                }?.let { return it }
                current.providerGeneration = providerGeneration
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
        ProcessBuilder("/usr/bin/python3", "-I", "-u", "-c", libvirtScript(OBSERVE_EXECUTION, connection), enrolledUuid)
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

    private fun readActivation(process: Process): String {
        val result = StringBuilder()
        repeat(32) {
            val byte = process.inputStream.read()
            if (byte == '\n'.code) return result.toString()
            if (byte == -1) throw IOException("Provider observation connection closed")
            result.append(byte.toChar())
        }
        throw IOException("Provider activation reply exceeded the byte limit")
    }
}

private val OBSERVE_EXECUTION = """
    import os
    import sys
    import libvirt

    uuid = sys.argv[1]
    generation = 0
    running = True
    query = False

    def lifecycle(_connection, domain, event, _detail, _opaque):
        global generation, running
        if event not in (libvirt.VIR_DOMAIN_EVENT_STARTED, libvirt.VIR_DOMAIN_EVENT_STOPPED):
            return
        try:
            if domain.UUIDString() == uuid:
                generation += 1
        except libvirt.libvirtError:
            running = False

    def closed(_connection, _reason, _opaque):
        global running
        running = False

    def request(_watch, fd, events, _opaque):
        global running, query
        if not events & libvirt.VIR_EVENT_HANDLE_READABLE:
            running = False
            return
        query = os.read(fd, 1) == b"\n"
        if not query:
            running = False

    def dispatch_queued_events():
        # A synchronous lookup can queue lifecycle callbacks on this connection.
        # Run an additional event-loop pass before committing that observation.
        timer = libvirt.virEventAddTimeout(0, lambda *_: None, None)
        try:
            libvirt.virEventRunDefaultImpl()
        finally:
            libvirt.virEventRemoveTimeout(timer)

    libvirt.virEventRegisterDefaultImpl()
    connection = libvirt.openReadOnly("qemu:///session")
    try:
        if connection.getType() != "QEMU" or connection.getURI() != "qemu:///session":
            raise RuntimeError("The observer could not identify the local QEMU session")
        connection.registerCloseCallback(closed, None)
        subscription = connection.domainEventRegisterAny(None, libvirt.VIR_DOMAIN_EVENT_ID_LIFECYCLE, lifecycle, None)
        watch = libvirt.virEventAddHandle(sys.stdin.fileno(), libvirt.VIR_EVENT_HANDLE_READABLE, request, None)
        try:
            while running:
                if not query:
                    libvirt.virEventRunDefaultImpl()
                if not running or not query:
                    continue
                query = False
                observed_generation = generation
                try:
                    domain = connection.lookupByUUIDString(uuid)
                    active_id = domain.ID() if domain.UUIDString() == uuid and domain.isActive() else -1
                except libvirt.libvirtError as error:
                    if error.get_error_code() != libvirt.VIR_ERR_NO_DOMAIN:
                        raise
                    active_id = -1
                dispatch_queued_events()
                if not running:
                    break
                if observed_generation != generation:
                    # Re-read after the event rather than pairing an old lookup with it.
                    query = True
                    continue
                print(f"{active_id}:{generation}" if active_id > 0 else "-")
        finally:
            libvirt.virEventRemoveHandle(watch)
            if running:
                connection.domainEventDeregisterAny(subscription)
    finally:
        connection.close()
""".trimIndent()
