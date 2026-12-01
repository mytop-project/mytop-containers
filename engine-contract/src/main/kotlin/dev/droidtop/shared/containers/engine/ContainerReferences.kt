package dev.droidtop.shared.containers.engine

object ContainerReferences {
    /** Resolve by name, then exact ID, then a unique prefix of at least three characters. */
    fun <T> find(
        containers: List<T>,
        reference: String,
        nameOf: (T) -> String,
        idOf: (T) -> String,
        engineIdOf: (T) -> String,
    ): T? {
        val name = reference.removePrefix("/")
        containers.firstOrNull { nameOf(it) == name }?.let { return it }
        containers.firstOrNull { idOf(it) == reference || engineIdOf(it) == reference }?.let { return it }
        if (reference.length < 3) return null
        return containers.filter { idOf(it).startsWith(reference) || engineIdOf(it).startsWith(reference) }.singleOrNull()
    }
}
