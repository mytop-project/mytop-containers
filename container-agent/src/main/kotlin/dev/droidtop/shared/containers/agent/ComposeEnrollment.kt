package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.Compartment
import dev.droidtop.shared.containers.engine.CompartmentBackend
import dev.droidtop.shared.containers.engine.CompartmentRuntime
import dev.droidtop.shared.containers.engine.ComposeProject
import kotlinx.serialization.Serializable

@Serializable
internal data class ComposeEnrollmentPlan(
    val group: String,
    /** Compartments to enroll, in the order their services should start. */
    val enroll: List<Compartment>,
    /** Containers of the project that are already enrolled, by compartment ID. */
    val alreadyEnrolled: List<String>,
    val problems: List<String>,
)

private fun slug(text: String): String {
    val cleaned = text.lowercase().map { if (it in 'a'..'z' || it in '0'..'9') it else '-' }.joinToString("")
        .replace(Regex("-+"), "-").trim('-')
    return cleaned.ifEmpty { "x" }.let { if (it.first() in 'a'..'z') it else "c-$it" }
}

/**
 * Turns a discovered Compose project into the compartments that enroll its containers as one group. Compose
 * containers are ordinary rootless Podman containers, so they get the ordinary kind: grouping adds a name and
 * an order, never a guarantee. Nothing is changed here.
 */
internal fun composeEnrollmentPlan(project: ComposeProject, existing: List<Compartment>): ComposeEnrollmentPlan {
    val group = slug(project.name).take(64).trimEnd('-')
    val problems = project.problems.toMutableList()
    if (project.startOrder.isEmpty() && project.services.isNotEmpty()) {
        return ComposeEnrollmentPlan(group, emptyList(), emptyList(), problems + "Nothing was planned because no start order exists")
    }
    val takenIds = existing.mapTo(mutableSetOf()) { it.id }
    val podmanIds = existing.filter { it.runtime.backend.isPodmanFamily }.associateBy { it.runtime.instanceId }
    val enroll = mutableListOf<Compartment>()
    val already = mutableListOf<String>()
    val byService = project.services.associateBy { it.service }
    for (serviceName in project.startOrder) {
        val service = byService.getValue(serviceName)
        val many = service.containerIds.size > 1
        service.containerIds.sorted().forEachIndexed { index, containerId ->
            podmanIds[containerId]?.let {
                already += it.id
                return@forEachIndexed
            }
            val base = slug("${project.name}-$serviceName" + if (many) "-${index + 1}" else "")
            var id = base.take(64).trimEnd('-')
            var attempt = 2
            while (id in takenIds) {
                val suffix = "-$attempt"
                id = base.take(64 - suffix.length).trimEnd('-') + suffix
                attempt++
            }
            takenIds += id
            enroll += Compartment(
                id = id,
                name = "${project.name}/$serviceName".filter { !it.isISOControl() }.take(128),
                runtime = CompartmentRuntime(CompartmentBackend.ROOTLESS_PODMAN, containerId),
                group = group,
            )
        }
    }
    return ComposeEnrollmentPlan(group, enroll, already, problems)
}
