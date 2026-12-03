package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.ComposeProjectsReply
import dev.droidtop.shared.containers.engine.DockerSocketProvider
import java.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

private class SocketHost(val files: Set<String>, val environment: Map<String, String> = mapOf("XDG_RUNTIME_DIR" to "/run/user/1000")) : HostView {
    override fun exists(path: String) = path in files
    override fun readText(path: String): String? = null
    override fun accessible(path: String, write: Boolean) = path in files
    override fun list(dir: String) = emptyList<String>()
    override fun env(name: String) = environment[name]
}

class DockerComposeTest {
    private fun id(c: Char) = c.toString().repeat(64)

    private fun container(id: String, labels: Map<String, String>) =
        """{"Id":"$id","Labels":{${labels.entries.joinToString(",") { "\"${it.key}\":\"${it.value}\"" }}}}"""

    private fun ps(vararg containers: String) = "[${containers.joinToString(",")}]"

    @Test
    fun aRootlessPodmanSocketIsPreferredAndReportedAsPodman() {
        val host = SocketHost(setOf("/run/user/1000/podman/podman.sock", "/usr/bin/docker"))
        val report = probeDockerCompat(host)
        assertEquals("/run/user/1000/podman/podman.sock", report.preferredSocket)
        assertTrue(report.dockerCliPresent)
        assertFalse(report.composePresent)
        val podman = report.sockets.single { it.provider == DockerSocketProvider.ROOTLESS_PODMAN }
        assertTrue(podman.present && podman.detail.contains("rootless Podman"))
        assertTrue(report.steps.none { it.contains("systemctl") })
    }

    @Test
    fun aRootEquivalentSocketIsNeverPreferredAndIsFlagged() {
        val host = SocketHost(setOf("/var/run/docker.sock", "/run/podman/podman.sock"))
        val report = probeDockerCompat(host)
        assertNull(report.preferredSocket)
        assertTrue(DockerSocketProvider.ROOTFUL_DOCKER.rootEquivalent && DockerSocketProvider.ROOTFUL_PODMAN.rootEquivalent)
        assertFalse(DockerSocketProvider.ROOTLESS_PODMAN.rootEquivalent)
        assertTrue(report.steps.any { it.contains("podman.socket") })
        assertTrue(report.steps.any { it.contains("root-equivalent") })
        assertEquals(2, report.sockets.count { it.present && it.provider.rootEquivalent })
    }

    @Test
    fun aMissingRuntimeDirectoryOffersOnlyRootSocketsAndNoPreference() {
        val report = probeDockerCompat(SocketHost(emptySet(), emptyMap()))
        assertEquals(listOf(DockerSocketProvider.ROOTFUL_PODMAN, DockerSocketProvider.ROOTFUL_DOCKER), report.sockets.map { it.provider })
        assertNull(report.preferredSocket)
    }

    @Test
    fun dockerContextFileNamesTheSocketAndHashesTheName() {
        val (path, content) = dockerContextFile("mytop-podman", rootlessPodmanSocket("/run/user/1000/"))
        // SHA-256 of "mytop-podman".
        assertEquals("${java.security.MessageDigest.getInstance("SHA-256").digest("mytop-podman".toByteArray()).joinToString("") { "%02x".format(it) }}/meta.json", path)
        assertTrue(Regex("[0-9a-f]{64}/meta.json").matches(path))
        val meta = Json.parseToJsonElement(content).jsonObject
        assertEquals("mytop-podman", meta.getValue("Name").jsonPrimitive.content)
        val host = meta.getValue("Endpoints").jsonObject.getValue("docker").jsonObject.getValue("Host").jsonPrimitive.content
        assertEquals("unix:///run/user/1000/podman/podman.sock", host)
        assertTrue(meta.getValue("Metadata").jsonObject.getValue("Description").jsonPrimitive.content.contains("not a Docker daemon"))
        assertThrows(IllegalArgumentException::class.java) { dockerContextFile("Bad Name", "/s") }
        assertThrows(IllegalArgumentException::class.java) { dockerContextFile("ok", "relative.sock") }
    }

    @Test
    fun composeContainersGroupByProjectAndServiceWithDependencyOrder() {
        val labels = { project: String, service: String, deps: String? ->
            buildMap {
                put("com.docker.compose.project", project)
                put("com.docker.compose.service", service)
                if (deps != null) put("com.docker.compose.depends_on", deps)
            }
        }
        val projects = parseComposeProjects(
            ps(
                container(id('a'), labels("shop", "web", "api:service_started:true,db:service_healthy:true")),
                container(id('b'), labels("shop", "api", "db:service_healthy:true")),
                container(id('c'), labels("shop", "db", null)),
                container(id('d'), labels("shop", "db", null)),
                container(id('e'), mapOf("io.podman.compose.project" to "blog", "com.docker.compose.service" to "app")),
                container(id('f'), mapOf("unrelated" to "x")),
            ),
        )
        assertEquals(listOf("blog", "shop"), projects.map { it.name })
        val shop = projects.single { it.name == "shop" }
        assertEquals("services=${shop.services} problems=${shop.problems}", listOf("db", "api", "web"), shop.startOrder)
        assertEquals(listOf(id('c'), id('d')), shop.services.single { it.service == "db" }.containerIds)
        assertEquals(listOf("api", "db"), shop.services.single { it.service == "web" }.dependsOn)
        assertTrue(shop.problems.isEmpty())
        assertEquals(listOf("app"), projects.single { it.name == "blog" }.startOrder)
    }

    @Test
    fun loopsAndUnknownDependenciesAreReportedNotGuessed() {
        val cyc = parseComposeProjects(
            ps(
                container(id('a'), mapOf("com.docker.compose.project" to "p", "com.docker.compose.service" to "x", "com.docker.compose.depends_on" to "y:service_started:true")),
                container(id('b'), mapOf("com.docker.compose.project" to "p", "com.docker.compose.service" to "y", "com.docker.compose.depends_on" to "x:service_started:true")),
            ),
        ).single()
        assertTrue(cyc.startOrder.isEmpty())
        assertTrue(cyc.problems.single().contains("loop"))
        val missing = parseComposeProjects(
            ps(container(id('a'), mapOf("com.docker.compose.project" to "p", "com.docker.compose.service" to "x", "com.docker.compose.depends_on" to "ghost:service_started:true"))),
        ).single()
        assertTrue(missing.problems.single().contains("ghost"))
        assertEquals(listOf("x"), missing.startOrder)
    }

    @Test
    fun labelsThatAreNotSafeNamesOrIdsAreIgnored() {
        val result = parseComposeProjects(
            ps(
                container(id('a'), mapOf("com.docker.compose.project" to "bad name", "com.docker.compose.service" to "x")),
                container("short", mapOf("com.docker.compose.project" to "p", "com.docker.compose.service" to "x")),
                container(id('b'), mapOf("com.docker.compose.project" to "p", "com.docker.compose.service" to "../x")),
            ),
        )
        assertTrue(result.isEmpty())
        assertThrows(IllegalArgumentException::class.java) { parseComposeProjects("{}") }
    }

    @Test
    fun discoveryReportsProviderProblems() {
        val ok = discoverComposeProjects { ProviderOutput(0, ps()) }
        assertEquals(ComposeProjectsReply.Projects(emptyList()), ok)
        assertTrue(discoverComposeProjects { ProviderOutput(125, "") } is ComposeProjectsReply.Unavailable)
        assertTrue(discoverComposeProjects { throw IOException("Could not launch /usr/bin/podman") } is ComposeProjectsReply.Unavailable)
        assertTrue(discoverComposeProjects { ProviderOutput(0, "not json") } is ComposeProjectsReply.Unavailable)
        val seen = mutableListOf<List<String>>()
        discoverComposeProjects { seen += it; ProviderOutput(0, ps()) }
        assertEquals("--remote=false", seen.single()[1])
    }
}
