package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.ComposeProject
import dev.droidtop.shared.containers.engine.ComposeProjectsReply
import dev.droidtop.shared.containers.engine.ComposeService
import dev.droidtop.shared.containers.engine.DockerCompatReport
import dev.droidtop.shared.containers.engine.DockerSocketEvidence
import dev.droidtop.shared.containers.engine.DockerSocketProvider
import dev.droidtop.shared.containers.engine.ManagedContainer.Companion.isContainerId
import java.io.IOException
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Where Podman serves its Docker-compatible API for the desktop user. */
internal fun rootlessPodmanSocket(runtimeDir: String): String = "${runtimeDir.trimEnd('/')}/podman/podman.sock"

/**
 * Looks for Docker-compatible sockets and says who serves each. A Podman-backed socket is the cheap way to make Docker
 * tooling work; it is reported as Podman, never as a Docker daemon, and the only socket recommended is a rootless one.
 */
internal fun probeDockerCompat(host: HostView): DockerCompatReport {
    val runtimeDir = host.env("XDG_RUNTIME_DIR")?.takeIf { it.startsWith("/") }?.trimEnd('/')
    val candidates = buildList {
        if (runtimeDir != null) {
            add(Triple("$runtimeDir/podman/podman.sock", DockerSocketProvider.ROOTLESS_PODMAN, "the user's rootless Podman API service"))
            add(Triple("$runtimeDir/docker.sock", DockerSocketProvider.ROOTLESS_DOCKER, "a rootless Docker daemon, a separate engine from Podman"))
        }
        add(Triple("/run/podman/podman.sock", DockerSocketProvider.ROOTFUL_PODMAN, "root's Podman API; the socket is root-equivalent"))
        add(Triple("/var/run/docker.sock", DockerSocketProvider.ROOTFUL_DOCKER, "a root Docker daemon; the socket is root-equivalent"))
    }
    val sockets = candidates.map { (path, provider, what) ->
        val present = host.exists(path)
        DockerSocketEvidence(path, provider, present, if (present) "Found $what" else "No socket; would be $what")
    }
    val preferred = sockets.firstOrNull { it.provider == DockerSocketProvider.ROOTLESS_PODMAN && it.present }?.path
    val cli = listOf("/usr/bin/docker", "/usr/local/bin/docker").any(host::exists)
    val compose = listOf("/usr/bin/docker-compose", "/usr/libexec/docker/cli-plugins/docker-compose", "/usr/bin/podman-compose")
        .any(host::exists)
    val steps = buildList {
        if (preferred == null) {
            add("Enable the user's Podman API socket: systemctl --user enable --now podman.socket")
        }
        if (!cli) add("Install a Docker CLI or compose client; none was found")
        add("Create a Docker context pointing at the rootless Podman socket; never point one at a root-equivalent socket")
        if (sockets.any { it.present && it.provider.rootEquivalent }) {
            add("A root-equivalent socket exists on this host; the daemon does not use it and reports it as a different trust level")
        }
    }
    return DockerCompatReport(sockets, cli, compose, preferred, steps)
}

/**
 * The files `docker context` keeps for a context named [name] that points at [socket]: the metadata file path
 * relative to `~/.docker/contexts/meta` and its content. Pure; nothing is written here.
 */
internal fun dockerContextFile(name: String, socket: String): Pair<String, String> {
    require(Regex("[a-z][a-z0-9_-]{0,63}").matches(name)) { "Use a lowercase context name" }
    require(socket.startsWith("/") && socket.none(Char::isISOControl)) { "Use an absolute socket path" }
    // Docker names the metadata folder by the SHA-256 of the context name.
    val digest = MessageDigest.getInstance("SHA-256").digest(name.toByteArray()).joinToString("") { "%02x".format(it) }
    val meta = buildJsonObject {
        put("Name", name)
        put("Metadata", buildJsonObject { put("Description", "Mytop: rootless Podman (not a Docker daemon)") })
        put(
            "Endpoints",
            buildJsonObject {
                put("docker", buildJsonObject { put("Host", "unix://$socket"); put("SkipTLSVerify", false) })
            },
        )
    }
    return "$digest/meta.json" to Json.encodeToString(JsonObject.serializer(), meta)
}

private const val PROJECT = "com.docker.compose.project"
private const val PODMAN_PROJECT = "io.podman.compose.project"
private const val SERVICE = "com.docker.compose.service"
private const val DEPENDS_ON = "com.docker.compose.depends_on"
private val NAME_PATTERN = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}")

/** Parses `docker compose` and `podman-compose` container labels from `podman ps --format json` into projects. */
internal fun parseComposeProjects(psJson: String): List<ComposeProject> {
    val containers = Json.parseToJsonElement(psJson) as? JsonArray ?: throw IllegalArgumentException("Expected a JSON array")
    class Seen(val containerId: String, val project: String, val service: String, val dependsOn: List<String>)
    val seen = containers.mapNotNull { element ->
        val obj = element as? JsonObject ?: return@mapNotNull null
        val id = (obj["Id"] as? JsonPrimitive)?.content ?: return@mapNotNull null
        val labels = obj["Labels"] as? JsonObject ?: return@mapNotNull null
        val label = { key: String -> (labels[key] as? JsonPrimitive)?.takeIf { it.isString }?.content }
        val project = label(PROJECT) ?: label(PODMAN_PROJECT) ?: return@mapNotNull null
        val service = label(SERVICE) ?: return@mapNotNull null
        // Labels are the container's own claim; names that could confuse a UI or an ID are not accepted.
        if (!isContainerId(id) || !NAME_PATTERN.matches(project) || !NAME_PATTERN.matches(service)) return@mapNotNull null
        // "db:service_started:true,cache:service_healthy:false" lists the services this one waits for.
        val deps = label(DEPENDS_ON)?.split(',')?.map { it.substringBefore(':').trim() }?.filter { it.isNotEmpty() }.orEmpty()
        Seen(id, project, service, deps)
    }
    return seen.groupBy { it.project }.toSortedMap().map { (project, members) ->
        val byService = members.groupBy { it.service }.toSortedMap()
        val services = byService.map { (service, instances) ->
            ComposeService(service, instances.map { it.containerId }.sorted(), instances.flatMap { it.dependsOn }.distinct().sorted())
        }
        val problems = mutableListOf<String>()
        val known = services.map { it.service }.toSet()
        services.forEach { s ->
            s.dependsOn.filter { it !in known }.forEach { problems += "${s.service} depends on ${it}, which has no container in this project" }
        }
        val order = startOrder(services.associate { it.service to it.dependsOn.filter { d -> d in known } })
        if (order == null) problems += "The service dependencies form a loop, so no start order exists"
        ComposeProject(project, services, order.orEmpty(), problems)
    }
}

/** Dependencies first, ties by name; null when they loop. */
internal fun startOrder(dependencies: Map<String, List<String>>): List<String>? {
    val remaining = dependencies.mapValues { it.value.toMutableSet() }.toSortedMap()
    val order = mutableListOf<String>()
    while (remaining.isNotEmpty()) {
        // Copy the key out first: removing a tree-map entry can rewrite the entry object it came from.
        val name = remaining.entries.firstOrNull { it.value.isEmpty() }?.key ?: return null
        order += name
        remaining.remove(name)
        remaining.values.forEach { it.remove(name) }
    }
    return order
}

/**
 * Lists Compose projects through the user's own Podman. The agent reads labels; it does not run Compose and
 * does not start anything.
 */
internal fun discoverComposeProjects(
    run: (List<String>) -> ProviderOutput = { runProvider(it, null, 15, 2 * 1024 * 1024, listOf("CONTAINER_HOST", "CONTAINER_CONNECTION")) },
): ComposeProjectsReply = try {
    val output = run(listOf("/usr/bin/podman", "--remote=false", "container", "ps", "--all", "--no-trunc", "--format", "json"))
    if (output.exitCode != 0) {
        ComposeProjectsReply.Unavailable("Podman could not list containers. Check that it is installed and the user session works.")
    } else {
        ComposeProjectsReply.Projects(parseComposeProjects(output.stdout))
    }
} catch (error: IOException) {
    ComposeProjectsReply.Unavailable(error.message ?: "Could not run Podman")
} catch (_: RuntimeException) {
    ComposeProjectsReply.Unavailable("Podman returned a container list that could not be read")
}
