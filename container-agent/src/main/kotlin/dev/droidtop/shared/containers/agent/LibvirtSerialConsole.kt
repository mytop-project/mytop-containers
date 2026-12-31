package dev.droidtop.shared.containers.agent

import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal sealed interface SerialConsoleReply {
    @Serializable
    @SerialName("captured")
    data class Captured(
        val compartmentId: String,
        val instanceId: String,
        val outputBase64: String,
        val executionId: String? = null,
    ) : SerialConsoleReply

    @Serializable
    @SerialName("unavailable")
    data class Unavailable(val reason: String) : SerialConsoleReply
}

private const val MAX_CONSOLE_BYTES = 1024

/** Observe the configured serial device of one active, enrolled VM. */
internal fun sampleLibvirtSerialConsole(
    compartmentId: String,
    instanceId: String,
    expectedDomainId: Int,
    startProcess: (ProcessBuilder) -> Process,
    connection: dev.droidtop.shared.containers.engine.LibvirtConnection = dev.droidtop.shared.containers.engine.LibvirtConnection.SESSION,
): SerialConsoleReply {
    val process = try {
        startProcess(ProcessBuilder("/usr/bin/python3", "-I", "-c", libvirtScript(SERIAL_CONSOLE, connection), instanceId, expectedDomainId.toString()))
    } catch (_: IOException) {
        return SerialConsoleReply.Unavailable("Could not start the local libvirt console provider")
    }
    return try {
        process.outputStream.close()
        if (!process.waitFor(8, TimeUnit.SECONDS)) {
            SerialConsoleReply.Unavailable("The libvirt console request timed out")
        } else if (process.exitValue() == EXECUTION_CHANGED_EXIT) {
            SerialConsoleReply.Unavailable(EXECUTION_CHANGED)
        } else if (process.exitValue() != 0) {
            SerialConsoleReply.Unavailable("Could not read a safe serial console from the active VM. See the service log.")
        } else {
            val bytes = process.inputStream.use { it.readNBytes(MAX_CONSOLE_BYTES + 1) }
            if (bytes.size > MAX_CONSOLE_BYTES) {
                SerialConsoleReply.Unavailable("The libvirt console output exceeded its limit")
            } else {
                SerialConsoleReply.Captured(compartmentId, instanceId, Base64.getEncoder().encodeToString(bytes))
            }
        }
    } catch (_: IOException) {
        SerialConsoleReply.Unavailable("Could not read the local libvirt console provider's output")
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        SerialConsoleReply.Unavailable("The libvirt console request was interrupted")
    } finally {
        if (process.isAlive) process.destroyForcibly()
        runCatching { process.inputStream.close() }
    }
}

private val SERIAL_CONSOLE = """
    import sys
    import time
    import libvirt

    domain_uuid, expected_domain_id = sys.argv[1:]
    connection = libvirt.open("qemu:///session")
    try:
        if connection.getType() != "QEMU" or connection.getURI() != "qemu:///session":
            raise RuntimeError("The connection is not the expected QEMU user session")
        domain = connection.lookupByUUIDString(domain_uuid)
        if domain.UUIDString() != domain_uuid or not domain.isActive():
            sys.exit($EXECUTION_CHANGED_EXIT)
        active_id = domain.ID()
        if active_id <= 0 or active_id != int(expected_domain_id):
            sys.exit($EXECUTION_CHANGED_EXIT)
        stream = connection.newStream(libvirt.VIR_STREAM_NONBLOCK)
        try:
            domain.openConsole(None, stream, libvirt.VIR_DOMAIN_CONSOLE_SAFE)
            current = connection.lookupByUUIDString(domain_uuid)
            if current.UUIDString() != domain_uuid or not current.isActive() or current.ID() != active_id:
                sys.exit($EXECUTION_CHANGED_EXIT)
            deadline = time.monotonic() + 3.0
            remaining = $MAX_CONSOLE_BYTES
            output = bytearray()
            while remaining and time.monotonic() < deadline:
                chunk = stream.recv(remaining)
                if chunk == -2:
                    time.sleep(0.05)
                elif not chunk:
                    break
                else:
                    output.extend(chunk)
                    remaining -= len(chunk)
            current = connection.lookupByUUIDString(domain_uuid)
            if current.UUIDString() != domain_uuid or not current.isActive() or current.ID() != active_id:
                sys.exit($EXECUTION_CHANGED_EXIT)
            sys.stdout.buffer.write(output)
        finally:
            stream.abort()
    except libvirt.libvirtError as error:
        if error.get_error_code() == libvirt.VIR_ERR_NO_DOMAIN:
            sys.exit($EXECUTION_CHANGED_EXIT)
        raise
    finally:
        connection.close()
""".trimIndent()
