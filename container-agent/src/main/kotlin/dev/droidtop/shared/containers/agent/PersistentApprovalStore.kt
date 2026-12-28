package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.CompartmentRuntime
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.HexFormat
import java.util.concurrent.TimeUnit

/** Shared in-memory, one-use, action-specific approval mechanism. A daemon restart revokes all plans. */
internal class PersistentApprovalStore<T>(private val now: () -> Long = System::nanoTime) {
    data class Token(val secret: String, val id: String, val expiresInSeconds: Int)
    data class Entry<T>(val runtime: CompartmentRuntime, val payload: T, val deadline: Long)
    private val plans = LinkedHashMap<String, Entry<T>>()
    private val random = SecureRandom()

    fun expired(entry: Entry<T>): Boolean = now() - entry.deadline >= 0L

    @Synchronized
    fun issue(runtime: CompartmentRuntime, build: (Token) -> T): T? {
        plans.entries.removeIf { expired(it.value) || it.value.runtime == runtime }
        if (plans.size >= 32) return null
        val secret = HexFormat.of().formatHex(ByteArray(16).also(random::nextBytes))
        val id = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(secret.toByteArray(Charsets.UTF_8)))
        val payload = build(Token(secret, id, 120))
        plans[secret] = Entry(runtime, payload, now() + TimeUnit.SECONDS.toNanos(120))
        return payload
    }

    @Synchronized
    fun consume(token: String): Entry<T>? = plans.remove(token)?.takeUnless(::expired)
}
