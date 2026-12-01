package dev.droidtop.shared.containers.engine

/**
 * Guest paths for folders already mapped by the host. These operations parse names and
 * guest paths only. The backend decides whether a named folder exists and may be used.
 */
class ManagedMounts(private val guestRoot: String) {
    fun guestPath(name: String): String = "$guestRoot/$name"

    /** Express a structured bind in the same syntax as a CLI volume. */
    fun bindSpec(source: String, target: String, readOnly: Boolean): String {
        val name = source.removePrefix("$guestRoot/")
        return "$name:$target" + if (readOnly) ":ro" else ""
    }

    /** A bare name or a name with its managed guest path and optional access mode. */
    fun folderName(spec: String): String? {
        val parts = spec.split(':')
        val name = parts[0]
        if (!FolderName.matches(name) || name.contains("..")) return null
        return when {
            parts.size == 1 -> name
            parts.size in 2..3 && parts[1] == guestPath(name) &&
                (parts.size == 2 || parts[2] in setOf("ro", "rw")) -> name
            else -> null
        }
    }

    private companion object {
        val FolderName = Regex("[A-Za-z0-9][A-Za-z0-9._ -]{0,63}")
    }
}
