package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.EngineInfoReply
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
private const val MAX_REPLY_BYTES = 16 * 1024
private const val IO_TIMEOUT_NS = 2_000_000_000L
private const val UNIX_TYPE_MASK = 0xf000
private const val UNIX_SOCKET_TYPE = 0xc000
private const val USAGE = "Usage: mytop-container-agent [info SOCKET | --help]"
private val privatePermissions = PosixFilePermissions.fromString("rwx------")
private val json = Json { encodeDefaults = true }

fun main(args: Array<String>) {
    if (args.contentEquals(arrayOf("--help"))) {
        println(USAGE)
        println("With no arguments, start the service and print its socket path.")
        return
    }
    try {
        require(args.isEmpty() || (args.size == 2 && args[0] == "info")) { USAGE }
        if (args.isEmpty()) {
            serve(currentUserRuntime())
        } else {
            when (val reply = queryLinuxEngineInfo(Path.of(args[1]))) {
                is EngineInfoReply.Info -> println(json.encodeToString(EngineInfoReply.serializer(), reply))
                is EngineInfoReply.Unavailable -> {
                    System.err.println("mytop-container-agent: ${reply.reason}")
                    exitProcess(2)
                }
                is EngineInfoReply.Invalid -> error(reply.reason)
            }
        }
    } catch (error: Exception) {
        System.err.println("mytop-container-agent: ${error.message}")
        exitProcess(1)
    }
}

private data class UserRuntime(val path: Path, val owner: UserPrincipal)

private fun currentUserRuntime(): UserRuntime {
    check(System.getProperty("os.name") == "Linux") { "This service requires Linux" }
    SocketChannel.open(StandardProtocolFamily.UNIX).use { probe ->
        check(SO_PEERCRED in probe.supportedOptions()) { "Unix peer credentials are unavailable" }
    }
    val path = Path.of(requireNotNull(System.getenv("XDG_RUNTIME_DIR")) { "XDG_RUNTIME_DIR is required" })
    require(path.isAbsolute) { "XDG_RUNTIME_DIR must be absolute" }
    val normalized = path.normalize()
    val owner = privateDirectoryOwner(normalized)
    val uidLine = Files.readAllLines(Path.of("/proc/self/status")).firstOrNull { it.startsWith("Uid:") }
    val effectiveUid = uidLine?.substringAfter(':')?.trim()?.split(Regex("\\s+"))?.getOrNull(1)?.toLongOrNull()
    val ownerUid = Files.getAttribute(normalized, "unix:uid", LinkOption.NOFOLLOW_LINKS) as Int
    require(effectiveUid == Integer.toUnsignedLong(ownerUid)) {
        "XDG_RUNTIME_DIR must be owned by the current user"
    }
    return UserRuntime(normalized, owner)
}

private fun privateDirectoryOwner(path: Path): UserPrincipal {
    val attributes = Files.readAttributes(path, PosixFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    require(attributes.isDirectory && attributes.permissions() == privatePermissions) {
        "$path must be a private directory with mode 0700"
    }
    return attributes.owner()
}

private fun serve(runtime: UserRuntime) {
    val directory = Files.createTempDirectory(runtime.path, "mt-", PosixFilePermissions.asFileAttribute(privatePermissions))
    val socket = directory.resolve("agent.sock")
    try {
        val owner = Files.getOwner(directory, LinkOption.NOFOLLOW_LINKS)
        require(owner == runtime.owner) { "The service directory must be owned by the current user" }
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

/**
 * Queries the Linux agent at the socket path it printed at startup.
 * Throws on an invalid path, authentication failure, or transport error.
 * A valid reply can report that the server's observations are unavailable.
 */
fun queryLinuxEngineInfo(socket: Path): EngineInfoReply {
    val runtime = currentUserRuntime()
    require(socket.isAbsolute) { "The agent socket path must be absolute" }
    val endpoint = socket.normalize()
    val directory = endpoint.parent
    require(directory != null && directory.parent == runtime.path && endpoint.fileName.toString() == "agent.sock") {
        "Expected the agent socket path printed by the service in XDG_RUNTIME_DIR"
    }
    require(privateDirectoryOwner(directory) == runtime.owner) { "The agent directory belongs to another user" }
    val socketMode = Files.getAttribute(endpoint, "unix:mode", LinkOption.NOFOLLOW_LINKS) as Int
    require((socketMode and UNIX_TYPE_MASK) == UNIX_SOCKET_TYPE) { "The agent path is not a Unix socket" }
    require(Files.getOwner(endpoint, LinkOption.NOFOLLOW_LINKS) == runtime.owner) { "The agent socket belongs to another user" }

    return SocketChannel.open(StandardProtocolFamily.UNIX).use { peer ->
        peer.configureBlocking(false)
        Selector.open().use { selector ->
            val key = peer.register(selector, SelectionKey.OP_CONNECT)
            if (!peer.connect(UnixDomainSocketAddress.of(endpoint))) {
                val deadline = System.nanoTime() + IO_TIMEOUT_NS
                while (!peer.finishConnect()) {
                    check(waitReady(selector, deadline)) { "The agent did not accept the connection" }
                }
            }
            check(peer.getOption(SO_PEERCRED)?.user() == runtime.owner) { "The agent socket peer belongs to another user" }
            key.interestOps(SelectionKey.OP_WRITE)
            check(writeRecord(peer, selector, "info")) { "The agent did not read the request" }
            key.interestOps(SelectionKey.OP_READ)
            val record = checkNotNull(readRecord(peer, selector, MAX_REPLY_BYTES)) { "No complete agent reply was received" }
            json.decodeFromString(EngineInfoReply.serializer(), record)
        }
    }
}

private fun servePeer(peer: SocketChannel, owner: UserPrincipal) {
    val credentials = peer.getOption(SO_PEERCRED)
    if (credentials?.user() != owner) return
    peer.configureBlocking(false)
    Selector.open().use { selector ->
        val key = peer.register(selector, SelectionKey.OP_READ)
        val command = readRecord(peer, selector, MAX_REQUEST_BYTES) ?: return
        val reply = if (command == "info") dispatch(EngineRequest.Info) else EngineInfoReply.Invalid("Expected the info command")
        key.interestOps(SelectionKey.OP_WRITE)
        writeRecord(peer, selector, json.encodeToString(EngineInfoReply.serializer(), reply))
    }
}

private fun writeRecord(peer: SocketChannel, selector: Selector, record: String): Boolean {
    val bytes = ByteBuffer.wrap((record + "\n").toByteArray(Charsets.UTF_8))
    val deadline = System.nanoTime() + IO_TIMEOUT_NS
    while (bytes.hasRemaining()) {
        if (peer.write(bytes) == 0 && !waitReady(selector, deadline)) return false
    }
    return true
}

private fun readRecord(peer: SocketChannel, selector: Selector, maxBytes: Int): String? {
    val bytes = ByteBuffer.allocate(maxBytes)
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
