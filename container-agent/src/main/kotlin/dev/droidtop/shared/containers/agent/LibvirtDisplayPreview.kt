package dev.droidtop.shared.containers.agent

import java.io.IOException
import java.nio.ByteBuffer
import java.util.Base64
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

private const val MAX_IMAGE_BYTES = 8 * 1024 * 1024
private const val MAX_HEADER_BYTES = 32
internal const val MAX_DISPLAY_REPLY_BYTES = ((MAX_IMAGE_BYTES + 2) / 3) * 4 + 1024
internal val supportedDisplayFormats = setOf("image/png", "image/x-portable-pixmap")

@Serializable
internal sealed interface DisplayPreviewReply {
    @Serializable
    @SerialName("captured")
    data class Captured(
        val compartmentId: String,
        val instanceId: String,
        val mimeType: String,
        val imageBase64: String,
        val executionId: String? = null,
    ) : DisplayPreviewReply

    @Serializable
    @SerialName("unavailable")
    data class Unavailable(val reason: String) : DisplayPreviewReply
}

/** Capture screen zero from one active, enrolled VM on its libvirt session connection. */
internal fun captureLibvirtDisplay(
    compartmentId: String,
    instanceId: String,
    expectedDomainId: Int,
    startProcess: (ProcessBuilder) -> Process,
    connection: dev.droidtop.shared.containers.engine.LibvirtConnection = dev.droidtop.shared.containers.engine.LibvirtConnection.SESSION,
): DisplayPreviewReply {
    val process = try {
        startProcess(ProcessBuilder("/usr/bin/python3", "-I", "-c", libvirtScript(SCREENSHOT, connection), instanceId, expectedDomainId.toString()))
    } catch (_: IOException) {
        return DisplayPreviewReply.Unavailable("Could not start the local libvirt display provider")
    }
    val output = FutureTask {
        process.inputStream.use { it.readNBytes(MAX_IMAGE_BYTES + MAX_HEADER_BYTES + 1) }
    }
    return try {
        process.outputStream.close()
        thread(name = "libvirt-display-output", isDaemon = true) { output.run() }
        if (!process.waitFor(8, TimeUnit.SECONDS)) {
            return DisplayPreviewReply.Unavailable("The VM display request timed out")
        }
        val bytes = output.get(1, TimeUnit.SECONDS)
        val code = process.exitValue()
        if (code == IMAGE_TOO_LARGE_EXIT || bytes.size > MAX_IMAGE_BYTES + MAX_HEADER_BYTES) {
            return DisplayPreviewReply.Unavailable("The VM display exceeded the 8 MiB preview limit")
        }
        if (code == EXECUTION_CHANGED_EXIT) return DisplayPreviewReply.Unavailable(EXECUTION_CHANGED)
        if (code != 0) {
            return DisplayPreviewReply.Unavailable("Could not capture the active VM display. See the service log.")
        }
        val delimiter = (0 until minOf(bytes.size, MAX_HEADER_BYTES)).firstOrNull { bytes[it] == '\n'.code.toByte() }
            ?: return DisplayPreviewReply.Unavailable("The libvirt provider did not identify the preview format")
        val mime = String(bytes, 0, delimiter, Charsets.US_ASCII)
        val imageStart = delimiter + 1
        val imageLength = bytes.size - imageStart
        if (mime !in supportedDisplayFormats || imageLength !in 1..MAX_IMAGE_BYTES) {
            return DisplayPreviewReply.Unavailable("The libvirt provider returned an unsupported preview image")
        }
        val image = preparePreviewImage(bytes, imageStart, mime)
            ?: return DisplayPreviewReply.Unavailable("The VM display is invalid or exceeds the preview dimension limit")
        DisplayPreviewReply.Captured(
            compartmentId,
            instanceId,
            mime,
            Base64.getEncoder().encodeToString(image),
        )
    } catch (_: IOException) {
        DisplayPreviewReply.Unavailable("Could not read the local libvirt display provider's output")
    } catch (_: TimeoutException) {
        DisplayPreviewReply.Unavailable("The libvirt display provider did not finish delivering the image")
    } catch (_: ExecutionException) {
        DisplayPreviewReply.Unavailable("Could not read the local libvirt display provider's output")
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        DisplayPreviewReply.Unavailable("The VM display request was interrupted")
    } finally {
        if (process.isAlive) process.destroyForcibly()
        output.cancel(true)
        runCatching { process.inputStream.close() }
    }
}

private val pngHeader = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
private val ppmHeader = Regex("""\AP6[ \t\r\n]+([0-9]{1,4})[ \t\r\n]+([0-9]{1,4})[ \t\r\n]+255(?:\r\n|[ \t\r\n])""")

private fun preparePreviewImage(bytes: ByteArray, offset: Int, mime: String): ByteArray? {
    val size = bytes.size - offset
    if (mime == "image/png") {
        if (size < 33 || pngHeader.indices.any { bytes[offset + it] != pngHeader[it] }) return null
        val header = ByteBuffer.wrap(bytes)
        if (header.getInt(offset + 8) != 13 || header.getInt(offset + 12) != 0x49484452) return null // IHDR
        if (!boundedDimensions(header.getInt(offset + 16), header.getInt(offset + 20))) return null
        return bytes.copyOfRange(offset, bytes.size)
    }

    val checkedHeader = String(bytes, offset, minOf(size, 128), Charsets.US_ASCII)
    val match = ppmHeader.find(checkedHeader) ?: return null
    val width = match.groupValues[1].toInt()
    val height = match.groupValues[2].toInt()
    if (!boundedDimensions(width, height)) return null
    val headerLength = match.value.length
    val packedRow = 3 * width
    val packedSize = headerLength + packedRow * height
    if (size == packedSize) return bytes.copyOfRange(offset, bytes.size)

    // QEMU can write the four-byte-aligned Pixman stride instead of a packed PPM row.
    val stride = (packedRow + 3) and -4
    if (size != headerLength + stride * height) return null
    val image = ByteArray(packedSize)
    bytes.copyInto(image, 0, offset, offset + headerLength)
    repeat(height) { row ->
        val rowStart = offset + headerLength + row * stride
        bytes.copyInto(image, headerLength + row * packedRow, rowStart, rowStart + packedRow)
    }
    return image
}

private fun boundedDimensions(width: Int, height: Int): Boolean =
    width in 1..4096 && height in 1..4096 && width * height <= 4096 * 2160

private const val IMAGE_TOO_LARGE_EXIT = 80

private val SCREENSHOT = """
    import sys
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
        stream = connection.newStream(0)
        complete = False
        try:
            mime = domain.screenshot(stream, 0, 0)
            if mime not in ("image/png", "image/x-portable-pixmap"):
                raise RuntimeError("The libvirt display format is unsupported")
            sys.stdout.buffer.write(mime.encode("ascii") + b"\n")
            remaining = $MAX_IMAGE_BYTES
            while True:
                chunk = stream.recv(min(65536, remaining + 1))
                if not chunk:
                    break
                if len(chunk) > remaining:
                    sys.exit($IMAGE_TOO_LARGE_EXIT)
                sys.stdout.buffer.write(chunk)
                remaining -= len(chunk)
            stream.finish()
            complete = True
            current = connection.lookupByUUIDString(domain_uuid)
            if current.UUIDString() != domain_uuid or not current.isActive() or current.ID() != active_id:
                sys.exit($EXECUTION_CHANGED_EXIT)
        finally:
            if not complete:
                stream.abort()
    except libvirt.libvirtError as error:
        if error.get_error_code() == libvirt.VIR_ERR_NO_DOMAIN:
            sys.exit($EXECUTION_CHANGED_EXIT)
        raise
    finally:
        connection.close()
""".trimIndent()
