package dev.droidtop.shared.containers.engine

/**
 * One `ExposedPorts` key (`8080/tcp`, `53/udp`; no protocol means tcp, as Docker reads it).
 * The backend decides how the port is reached.
 */
data class ExposedPort(val number: Int, val protocol: String = TCP) : Comparable<ExposedPort> {
    /** Where a browser on the device reaches it; only a tcp port is a web address. */
    val url: String? get() = if (protocol == TCP) "http://localhost:$number" else null

    /** Below 1024 a port needs root to listen on, which a proot container does not have. */
    val needsRoot: Boolean get() = number < FIRST_UNPRIVILEGED

    override fun compareTo(other: ExposedPort): Int = compareValuesBy(this, other, { it.number }, { it.protocol })

    override fun toString(): String = "$number/$protocol"

    companion object {
        const val TCP = "tcp"
        private const val FIRST_UNPRIVILEGED = 1024

        fun parse(key: String): ExposedPort? {
            val number = key.substringBefore('/').toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            val protocol = key.substringAfter('/', TCP).lowercase().takeIf { it in setOf(TCP, "udp", "sctp") } ?: return null
            return ExposedPort(number, protocol)
        }

        /**
         * Why [name]'s program must not start while the programs in [running] (container name to its ports) are up:
         * the first port it shares with one of them, as a sentence naming both, or null when none clash. Every
         * program listens on the device's own ports, so two on one port would have the second fail, or worse, the
         * person reach the wrong one.
         */
        fun clash(name: String, ports: List<ExposedPort>, running: Map<String, List<ExposedPort>>): String? {
            for ((other, theirs) in running) {
                if (other == name) continue
                val shared = ports.firstOrNull { it in theirs } ?: continue
                return "$name and $other both use port ${shared.number}; stop $other's program first"
            }
            return null
        }
    }
}
