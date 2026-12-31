package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.Compartment
import dev.droidtop.shared.containers.engine.CompartmentBackend
import dev.droidtop.shared.containers.engine.CompartmentVmConfigurationReply
import dev.droidtop.shared.containers.engine.VmDiskSummary
import dev.droidtop.shared.containers.engine.VmInterfaceSummary
import org.w3c.dom.Element
import java.io.IOException

private fun Element.elements(name: String): List<Element> = (0 until childNodes.length)
    .mapNotNull { childNodes.item(it) as? Element }.filter { it.tagName == name }
private fun Element.child(name: String): Element? = elements(name).singleOrNull()
private fun Element.token(attribute: String): String? = getAttribute(attribute).takeIf { Regex("[A-Za-z0-9_.-]{1,64}").matches(it) }
private fun String.positiveInt(): Int? = toIntOrNull()?.takeIf { it > 0 }

private fun Element.memoryBytes(): Long? {
    val amount = textContent.trim().toLongOrNull()?.takeIf { it > 0 } ?: return null
    val factor = when (getAttribute("unit")) {
        "b", "bytes", "byte" -> 1L
        "", "k", "KiB" -> 1024L
        "KB" -> 1000L
        "m", "MiB" -> 1024L * 1024
        "MB" -> 1000L * 1000
        "g", "GiB" -> 1024L * 1024 * 1024
        "GB" -> 1000L * 1000 * 1000
        "t", "TiB" -> 1024L * 1024 * 1024 * 1024
        "TB" -> 1000L * 1000 * 1000 * 1000
        else -> return null
    }
    return try { Math.multiplyExact(amount, factor) } catch (_: ArithmeticException) { null }
}

internal fun parseVmConfiguration(xml: String, compartmentId: String, uuid: String): CompartmentVmConfigurationReply.Report? {
    val root = try { parseXml(xml).documentElement } catch (_: Exception) { return null }
    if (root.tagName != "domain" || root.child("uuid")?.textContent?.trim() != uuid) return null
    val cpu = root.child("vcpu")
    val maxVcpus = cpu?.textContent?.trim()?.positiveInt()
    // Libvirt defaults the current configured count to the maximum when the attribute is absent.
    val vcpus = if (cpu?.hasAttribute("current") == true) {
        cpu.getAttribute("current").positiveInt()?.takeIf { maxVcpus != null && it <= maxVcpus }
    } else maxVcpus
    val maximumMemory = root.child("memory")?.memoryBytes()
    // currentMemory defaults to memory, but an explicit malformed value is not that default.
    val currentMemory = root.child("currentMemory")
    val memory = if (currentMemory != null) currentMemory.memoryBytes()?.takeIf { maximumMemory == null || it <= maximumMemory } else maximumMemory
    val devices = root.child("devices")
    val disks = devices?.elements("disk")?.map {
        VmDiskSummary(it.child("target")?.token("dev"), it.token("device"), it.child("target")?.token("bus"),
            it.child("driver")?.token("type"), it.elements("readonly").isNotEmpty())
    }
    val interfaces = devices?.elements("interface")?.map {
        VmInterfaceSummary(it.token("type"), it.child("model")?.token("type"))
    }
    return CompartmentVmConfigurationReply.Report(compartmentId, uuid, vcpus, maxVcpus, memory, maximumMemory, disks, interfaces)
}

internal fun readVmConfiguration(
    compartment: Compartment,
    expectedUuid: String,
    stillEnrolled: () -> Boolean,
    run: (List<String>) -> ProviderOutput = { runProvider(it, seconds = 10, maxBytes = 256 * 1024) },
): CompartmentVmConfigurationReply {
    fun unavailable(reason: String) = CompartmentVmConfigurationReply.Unavailable(reason)
    val connection = compartment.runtime.backend.libvirtConnection
    if (connection == null || expectedUuid != compartment.runtime.instanceId || !stillEnrolled()) {
        return unavailable("The selected VM no longer matches the enrolled runtime. Refresh the compartment list.")
    }
    val output = try {
        run(listOf("/usr/bin/python3", "-I", "-c", libvirtScript(READ_VM_CONFIGURATION, connection), expectedUuid))
    } catch (_: IOException) { return unavailable("Libvirt could not read the VM definition.") }
    if (output.exitCode != 0) return unavailable("Libvirt could not read a persistent VM definition.")
    val report = parseVmConfiguration(output.stdout, compartment.id, expectedUuid)
        ?: return unavailable("Libvirt did not confirm the selected VM definition.")
    if (!stillEnrolled()) return unavailable("The VM enrollment changed. Refresh the compartment list.")
    return report
}

private val READ_VM_CONFIGURATION = """
    import sys
    import libvirt
    uuid = sys.argv[1]
    connection = libvirt.openReadOnly("qemu:///session")
    try:
        if connection.getType() != "QEMU" or connection.getURI() != "qemu:///session":
            raise RuntimeError("Unexpected session")
        domain = connection.lookupByUUIDString(uuid)
        if domain.UUIDString() != uuid or not domain.isPersistent():
            raise RuntimeError("No persistent definition for selected UUID")
        # No secure flag; configuration, not the potentially different running XML.
        print(domain.XMLDesc(libvirt.VIR_DOMAIN_XML_INACTIVE))
    finally:
        connection.close()
""".trimIndent()
