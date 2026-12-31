package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.GuestArchCapability
import dev.droidtop.shared.containers.engine.LibvirtCapabilityReply
import dev.droidtop.shared.containers.engine.LibvirtCapabilityReport
import dev.droidtop.shared.containers.engine.LibvirtConnection
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.xpath.XPathConstants
import javax.xml.xpath.XPathFactory
import kotlin.concurrent.thread
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.NodeList

private const val MAX_LIBVIRT_REPLY_BYTES = 4 * 1024 * 1024
private const val LIBVIRT_QUERY_SECONDS = 20L

/** One `getDomainCapabilities` answer the script collected. */
@Serializable
internal data class DomainCapabilitiesInput(val arch: String, val machine: String, val virttype: String, val xml: String)

/** A `getDomainCapabilities` call that failed, kept so a missing answer is explained rather than silent. */
@Serializable
internal data class DomainCapabilitiesFailure(val arch: String, val virttype: String, val error: String)

/** What the libvirt script prints: the host capabilities XML and domain capabilities per arch and accelerator. */
@Serializable
internal data class LibvirtProbeOutput(
    val libvirtVersion: Long? = null,
    val capabilities: String,
    val domainCapabilities: List<DomainCapabilitiesInput> = emptyList(),
    val domainFailures: List<DomainCapabilitiesFailure> = emptyList(),
)

private val probeJson = Json { ignoreUnknownKeys = true }

internal fun parseXml(text: String): Document {
    val factory = DocumentBuilderFactory.newInstance()
    // The XML comes from a local provider, but never resolve entities or load a DTD from it.
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
    factory.isXIncludeAware = false
    factory.isExpandEntityReferences = false
    return factory.newDocumentBuilder().parse(ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)))
}

private fun Any.strings(path: String): List<String> {
    val nodes = XPathFactory.newInstance().newXPath().evaluate(path, this, XPathConstants.NODESET) as NodeList
    return (0 until nodes.length).map { nodes.item(it).textContent.trim() }.filter { it.isNotEmpty() }
}

/** Turns the script output into evidence. Pure, so tests feed it sample libvirt XML. */
internal fun parseLibvirtCapabilities(output: LibvirtProbeOutput, connection: LibvirtConnection): LibvirtCapabilityReport {
    val caps = parseXml(output.capabilities)
    val hostArch = caps.strings("/capabilities/host/cpu/arch").firstOrNull() ?: "unknown"
    val guests = mutableMapOf<String, GuestArchCapability>()
    val guestNodes = XPathFactory.newInstance().newXPath().evaluate("/capabilities/guest[os_type='hvm']/arch", caps, XPathConstants.NODESET) as NodeList
    for (i in 0 until guestNodes.length) {
        val arch = guestNodes.item(i) as Element
        val name = arch.getAttribute("name").takeIf { it.isNotBlank() } ?: continue
        val emulator = arch.strings("emulator").firstOrNull() ?: continue
        val machines = (arch.strings("machine") + arch.strings("domain/machine")).distinct()
        val types = arch.strings("domain/@type")
        val kvm = "kvm" in types
        val tcg = "qemu" in types
        val defaultMachine = machines.firstOrNull { it == "q35" } ?: machines.firstOrNull()
        // Prefer the KVM answer for device facts: it is what a native guest would get. An answer that cannot be
        // read falls through to the next one, and the reason is kept if none can.
        val candidates = output.domainCapabilities.filter { it.arch == name }.sortedBy { if (it.virttype == "kvm") 0 else 1 }
        var readProblem: String? = null
        val dom = candidates.firstNotNullOfOrNull { candidate ->
            try {
                parseXml(candidate.xml).takeIf { it.documentElement?.tagName == "domainCapabilities" }
                    ?: run { readProblem = "libvirt returned something other than domain capabilities"; null }
            } catch (error: Exception) {
                readProblem = "libvirt returned domain capabilities that could not be read: ${error.message?.lineSequence()?.firstOrNull().orEmpty()}"
                null
            }
        }
        val problem = if (dom != null) null else readProblem
            ?: output.domainFailures.firstOrNull { it.arch == name }?.let { "libvirt refused the ${it.virttype} query: ${it.error}" }
            ?: "libvirt returned no domain capabilities for $name"
        val devices = "/domainCapabilities/devices"
        guests[name] = GuestArchCapability(
            arch = name,
            emulator = emulator,
            machines = machines,
            defaultMachine = defaultMachine,
            kvm = kvm,
            tcg = tcg,
            firmwareLoaders = dom?.strings("/domainCapabilities/os/loader[@supported='yes']/value").orEmpty(),
            firmwareAutoselect = dom?.strings("/domainCapabilities/os[@supported='yes']/enum[@name='firmware']/value")?.contains("efi") == true,
            graphics = dom?.strings("$devices/graphics[@supported='yes']/enum[@name='type']/value").orEmpty(),
            video = dom?.strings("$devices/video[@supported='yes']/enum[@name='modelType']/value").orEmpty(),
            diskBuses = dom?.strings("$devices/disk[@supported='yes']/enum[@name='bus']/value").orEmpty(),
            hostdevSubsystems = dom?.strings("$devices/hostdev[@supported='yes']/enum[@name='subsysType']/value").orEmpty(),
            tpmModels = dom?.strings("$devices/tpm[@supported='yes']/enum[@name='model']/value").orEmpty(),
            filesystemDrivers = dom?.strings("$devices/filesystem[@supported='yes']/enum[@name='driverType']/value").orEmpty(),
            domainCapabilitiesKnown = dom != null,
            domainCapabilitiesProblem = problem,
        )
    }
    return LibvirtCapabilityReport(connection, hostArch, output.libvirtVersion, guests.values.sortedBy { it.arch })
}

internal fun decodeLibvirtProbeOutput(text: String): LibvirtProbeOutput =
    probeJson.decodeFromString(LibvirtProbeOutput.serializer(), text)

/**
 * Asks the user's `qemu:///session` for its capabilities. Host capabilities come over a read-only connection; libvirt
 * only answers domain capabilities on a normal connection to the same user session. It opens and changes no domain.
 */
internal fun probeLibvirtSession(run: (ProcessBuilder) -> String = ::runBoundedProvider): LibvirtCapabilityReply =
    probeLibvirt(LibvirtConnection.SESSION, run)

/**
 * The same query against `qemu:///system`. It is a real libvirt open as the desktop user, so the answer is libvirt's own
 * authorization: a reachable socket the user may not open (polkit or group) is reported as unavailable with libvirt's
 * reason, never as support. No sudo, no helper, and no domain is opened or changed.
 */
internal fun probeLibvirtSystem(run: (ProcessBuilder) -> String = ::runBoundedProvider): LibvirtCapabilityReply =
    probeLibvirt(LibvirtConnection.SYSTEM, run)

internal fun probeLibvirt(connection: LibvirtConnection, run: (ProcessBuilder) -> String = ::runBoundedProvider): LibvirtCapabilityReply = try {
    val text = run(ProcessBuilder("/usr/bin/python3", "-I", "-c", libvirtScript(LIBVIRT_CAPABILITIES, connection)))
    LibvirtCapabilityReply.Report(parseLibvirtCapabilities(decodeLibvirtProbeOutput(text), connection))
} catch (error: IOException) {
    LibvirtCapabilityReply.Unavailable(
        (error.message ?: "The libvirt query failed") + if (connection == LibvirtConnection.SYSTEM) " " + libvirtConnectionHint(connection) else "",
    )
} catch (_: org.xml.sax.SAXException) {
    LibvirtCapabilityReply.Unavailable("libvirt returned capabilities that could not be read")
} catch (_: RuntimeException) {
    // Malformed JSON or XML from the provider is reported, never trusted.
    LibvirtCapabilityReply.Unavailable("libvirt returned capabilities that could not be read")
}

/** Runs a short-lived provider, bounding both its time and its output. */
internal fun runBoundedProvider(command: ProcessBuilder): String {
    val process = try {
        command.redirectError(ProcessBuilder.Redirect.DISCARD).start()
    } catch (error: IOException) {
        throw IOException("Could not launch the libvirt provider", error)
    }
    var bytes = ByteArray(0)
    try {
        process.outputStream.close()
        val reader = thread(name = "libvirt-capabilities-output", isDaemon = true) {
            bytes = try {
                process.inputStream.use { it.readNBytes(MAX_LIBVIRT_REPLY_BYTES + 1) }
            } catch (_: IOException) {
                ByteArray(0)
            }
            if (bytes.size > MAX_LIBVIRT_REPLY_BYTES) process.destroyForcibly()
        }
        if (!process.waitFor(LIBVIRT_QUERY_SECONDS, TimeUnit.SECONDS)) throw IOException("The libvirt capability query timed out")
        reader.join(2_000)
        if (bytes.size > MAX_LIBVIRT_REPLY_BYTES) throw IOException("The libvirt capability reply was too large")
        if (process.exitValue() != 0) {
            throw IOException("libvirt could not report capabilities. Check python3-libvirt and the user session daemon.")
        }
        return bytes.decodeToString(throwOnInvalidSequence = true)
    } finally {
        if (process.isAlive) process.destroyForcibly()
    }
}

private const val MAX_DOMAIN_QUERIES = 32

internal val LIBVIRT_CAPABILITIES = """
    import json
    import sys
    import xml.etree.ElementTree as xml
    import libvirt

    sys.stdout.reconfigure(encoding="utf-8")
    connection = libvirt.openReadOnly("qemu:///session")
    # libvirt 12 refuses getDomainCapabilities on a read-only connection. The same user session needs a normal
    # connection for that one query; nothing else uses it and no domain is opened or changed.
    queries = None
    queries_error = None
    try:
        queries = libvirt.open("qemu:///session")
        if queries.getType() != "QEMU" or queries.getURI() != "qemu:///session":
            raise RuntimeError("The local libvirt QEMU session is unavailable")
    except (libvirt.libvirtError, RuntimeError) as error:
        queries_error = str(error)
    try:
        if connection.getType() != "QEMU" or connection.getURI() != "qemu:///session":
            raise RuntimeError("The local libvirt QEMU session is unavailable")
        capabilities = connection.getCapabilities()
        root = xml.fromstring(capabilities)
        answers = []
        failures = []
        for guest in root.findall("guest"):
            if guest.findtext("os_type") != "hvm":
                continue
            arch = guest.find("arch")
            if arch is None:
                continue
            name = arch.get("name")
            emulator = arch.findtext("emulator")
            machines = [m.text for m in arch.findall("machine") if m.text]
            if not machines:
                machines = [m.text for m in arch.findall("domain/machine") if m.text]
            if not name or not emulator or not machines:
                continue
            machine = "q35" if "q35" in machines else machines[0]
            for domain in arch.findall("domain"):
                virttype = domain.get("type")
                if len(answers) >= $MAX_DOMAIN_QUERIES or virttype not in ("kvm", "qemu"):
                    continue
                result = None
                last = queries_error
                # The alias (q35) is tried first, then libvirt's own default machine for the architecture.
                for candidate in (machine, None) if queries is not None else ():
                    try:
                        result = queries.getDomainCapabilities(emulator, name, candidate, virttype, 0)
                        break
                    except libvirt.libvirtError as error:
                        last = str(error)
                if result is not None:
                    answers.append({"arch": name, "machine": machine, "virttype": virttype, "xml": result})
                else:
                    # One unsupported machine must not hide the other architectures, but it must be explained.
                    failures.append({"arch": name, "virttype": virttype, "error": (last or "unknown error")[:300]})
        print(json.dumps({
            "libvirtVersion": connection.getLibVersion(),
            "capabilities": capabilities,
            "domainCapabilities": answers,
            "domainFailures": failures,
        }))
    finally:
        if queries is not None:
            queries.close()
        connection.close()
""".trimIndent()
