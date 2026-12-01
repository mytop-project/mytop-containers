package dev.droidtop.shared.containers.engine

/**
 * When a container's own program is started again (docs/SPEC.md 3d, "Restart policies"; mytop-project/tracker#555 D12):
 * Docker's and Podman's `--restart` words, and the page's "Restart when it fails" ([OnFailure] on, [No] off). The
 * one setting the program runner reads.
 */
sealed interface RestartPolicy {
    /** Never started again. `docker run`'s and `podman run`'s default. */
    data object No : RestartPolicy

    /** Started again after a failing exit, up to [maxRetries] quick failures in a row (droidtop's cap when null). */
    data class OnFailure(val maxRetries: Int? = null) : RestartPolicy

    /** Started again after any exit, and with the desktop. */
    data object Always : RestartPolicy

    /** As [Always], except that a program the person stopped stays stopped when the desktop starts again. */
    data object UnlessStopped : RestartPolicy

    /** The policy in Docker's words: `no`, `on-failure`, `on-failure:3`, `always`, `unless-stopped`. */
    fun words(): String = when (this) {
        No -> "no"
        is OnFailure -> if (maxRetries == null) "on-failure" else "on-failure:$maxRetries"
        Always -> "always"
        UnlessStopped -> "unless-stopped"
    }

    /** Whether the program starts with the desktop under this policy. */
    val withDesktop: Boolean get() = this == Always || this == UnlessStopped

    companion object {
        /** droidtop's own default for a container made on its page: a server is expected to stay up. */
        val PAGE_DEFAULT: RestartPolicy = OnFailure()

        /** [words] read back, or null for anything else. Pure. */
        fun parse(words: String): RestartPolicy? = when {
            words == "no" -> No
            words == "always" -> Always
            words == "unless-stopped" -> UnlessStopped
            words == "on-failure" -> OnFailure()
            words.startsWith("on-failure:") -> words.substringAfter(':').toIntOrNull()?.takeIf { it in 0..1000 }?.let { OnFailure(it) }
            else -> null
        }

        /** What is stored for a container: these words, or the page's old true and false. Pure. */
        fun stored(value: String?): RestartPolicy = when (value) {
            null -> PAGE_DEFAULT
            "true" -> OnFailure()
            "false" -> No
            else -> parse(value) ?: PAGE_DEFAULT
        }
    }
}
