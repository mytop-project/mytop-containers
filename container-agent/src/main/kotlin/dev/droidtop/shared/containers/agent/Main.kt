package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.EngineRequest
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.attribute.UserPrincipal
import jdk.net.ExtendedSocketOptions.SO_PEERCRED
import kotlinx.serialization.json.Json
import kotlin.system.exitProcess

private const val MAX_REQUEST_BYTES = 64
private const val IO_TIMEOUT_NS = 2_000_000_000L
private val privatePermissions = PosixFilePermissions.fromString("rwx------")
private val json = Json { encodeDefaults = true }

fun main(args: Array<String>) {
    if (args.contentEquals(arrayOf("--help"))) {
        println("mytop-container-agent: serve Linux engine observations over a private local socket")
        return
    }
    try {
        require(args.isEmpty()) { "Usage: mytop-container-agent [--help]" }
        check(System.getProperty("os.name") == "Linux") { "This service requires Linux" }
        SocketChannel.open(StandardProtocolFamily.UNIX).use { probe ->
            check(SO_PEERCRED in probe.supportedOptions()) { "Unix peer credentials are unavailable" }
        }
        val runtimeDir = Path.of(requireNotNull(System.getenv("XDG_RUNTIME_DIR")) { "XDG_RUNTIME_DIR is required" })
        serve(runtimeDir)
    } catch (error: Exception) {
        System.err.println("mytop-container-agent: ${error.message}")
        exitProcess(1)
    }
}

private fun serve(runtimeDir: Path) {
    require(runtimeDir.isAbsolute) { "XDG_RUNTIME_DIR must be absolute" }
    val runtime = Files.readAttributes(runtimeDir, PosixFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    require(runtime.isDirectory && runtime.permissions() == privatePermissions) {
        "XDG_RUNTIME_DIR must be a private directory with mode 0700"
    }
    val directory = Files.createTempDirectory(runtimeDir, "mt-", PosixFilePermissions.asFileAttribute(privatePermissions))
    val socket = directory.resolve("agent.sock")
    try {
        val owner = Files.getOwner(directory, LinkOption.NOFOLLOW_LINKS)
        require(owner == runtime.owner()) { "XDG_RUNTIME_DIR must be owned by the service user" }
        ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { listener ->
            listener.bind(UnixDomainSocketAddress.of(socket))
            directory.toFile().deleteOnExit()
            socket.toFile().deleteOnExit()
            println(socket)
            System.out.flush()
            while (true) {
                listener.accept().use { peer ->
                    try {
                        servePeer(peer, owner)
                    } catch (_: IOException) {
                        // A disconnected client should not stop the service.
                    }
                }
            }
        }
    } finally {
        Files.deleteIfExists(socket)
        Files.deleteIfExists(directory)
    }
}

private fun servePeer(peer: SocketChannel, owner: UserPrincipal) {
    val credentials = peer.getOption(SO_PEERCRED)
    if (credentials?.user() != owner) return
    peer.configureBlocking(false)
    Selector.open().use { selector ->
        val key = peer.register(selector, SelectionKey.OP_READ)
        val command = readCommand(peer, selector) ?: return
        val reply = if (command == "info") dispatch(EngineRequest.Info) else AgentReply.Invalid("Expected the info command")
        val response = ByteBuffer.wrap((json.encodeToString(AgentReply.serializer(), reply) + "\n").toByteArray(Charsets.UTF_8))
        key.interestOps(SelectionKey.OP_WRITE)
        val deadline = System.nanoTime() + IO_TIMEOUT_NS
        while (response.hasRemaining()) {
            if (peer.write(response) == 0 && !waitReady(selector, deadline)) return
        }
    }
}

private fun readCommand(peer: SocketChannel, selector: Selector): String? {
    val bytes = ByteBuffer.allocate(MAX_REQUEST_BYTES)
    val deadline = System.nanoTime() + IO_TIMEOUT_NS
    var checked = 0
    while (bytes.hasRemaining()) {
        when (peer.read(bytes)) {
            -1 -> return null
            0 -> if (!waitReady(selector, deadline)) return null
        }
        while (checked < bytes.position()) {
            if (bytes.get(checked) == '\n'.code.toByte()) {
                return String(bytes.array(), 0, checked, Charsets.UTF_8)
            }
            checked++
        }
    }
    return null
}

private fun waitReady(selector: Selector, deadline: Long): Boolean {
    while (true) {
        val remaining = deadline - System.nanoTime()
        if (remaining <= 0) return false
        if (selector.select((remaining / 1_000_000L).coerceAtLeast(1)) != 0) {
            selector.selectedKeys().clear()
            return true
        }
    }
}
