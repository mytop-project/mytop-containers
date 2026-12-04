package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.CapabilityEvidence
import dev.droidtop.shared.containers.engine.CapabilityStatus
import dev.droidtop.shared.containers.engine.EvidenceBasis
import dev.droidtop.shared.containers.engine.HostCapability
import dev.droidtop.shared.containers.engine.HostCapabilityReport
import dev.droidtop.shared.containers.engine.VmAcceleration
import dev.droidtop.shared.containers.engine.VmDisk
import dev.droidtop.shared.containers.engine.VmNetwork
import dev.droidtop.shared.containers.engine.VmSpec
import java.io.ByteArrayInputStream
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.xpath.XPathConstants
import javax.xml.xpath.XPathFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.NodeList

private class ConfHost(val files: Map<String, String>) : HostView {
    override fun exists(path: String) = path in files
    override fun readText(path: String) = files[path]
    override fun accessible(path: String, write: Boolean) = path in files
    override fun list(dir: String) = emptyList<String>()
    override fun env(name: String): String? = null
}

class BridgeNetworkTest {
    private fun spec(network: VmNetwork, bridge: String?) = VmSpec(
        name = "b", cpus = 1, memoryMiB = 512, acceleration = VmAcceleration.KVM, disks = listOf(VmDisk("/v/a.qcow2")),
        network = network, bridge = bridge,
    )

    private fun count(xml: String, path: String): Int {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(ByteArrayInputStream(xml.toByteArray()))
        return (XPathFactory.newInstance().newXPath().evaluate(path, doc, XPathConstants.NODESET) as NodeList).length
    }

    @Test
    fun aBridgedGuestGetsABridgeInterface() {
        val xml = renderDomainXml(spec(VmNetwork.BRIDGE, "virbr0"))
        assertEquals(1, count(xml, "/domain/devices/interface[@type='bridge']/source[@bridge='virbr0']"))
        assertEquals(1, count(xml, "/domain/devices/interface/model[@type='virtio']"))
        assertEquals(0, count(xml, "/domain/devices/interface[@type='user']"))
    }

    @Test
    fun userModeAndNoNetworkAreUnchanged() {
        assertEquals(1, count(renderDomainXml(spec(VmNetwork.USER, null)), "/domain/devices/interface[@type='user']"))
        assertEquals(0, count(renderDomainXml(spec(VmNetwork.NONE, null)), "/domain/devices/interface"))
    }

    @Test
    fun theBridgeNameAndModeMustAgreeAndBeSafe() {
        assertThrows(IllegalArgumentException::class.java) { spec(VmNetwork.BRIDGE, null) }
        assertThrows(IllegalArgumentException::class.java) { spec(VmNetwork.USER, "virbr0") }
        assertThrows(IllegalArgumentException::class.java) { spec(VmNetwork.BRIDGE, "bad name") }
        assertThrows(IllegalArgumentException::class.java) { spec(VmNetwork.BRIDGE, "a".repeat(16)) }
        assertThrows(IllegalArgumentException::class.java) { spec(VmNetwork.BRIDGE, "../x") }
    }

    @Test
    fun theBridgePolicyFileIsParsedWithDenyWinningAndCommentsIgnored() {
        val (allow, deny) = parseBridgePolicy("# note\nallow virbr0\nallow br0 # trailing\ndeny br0\n\nbogus line here\n")
        assertEquals(setOf("virbr0", "br0"), allow)
        assertEquals(setOf("br0"), deny)
    }

    @Test
    fun includesAreFollowedButOnlyAFewLevelsDeep() {
        val files = mapOf("/etc/qemu/more.conf" to "allow br1\ninclude /etc/qemu/loop.conf\n", "/etc/qemu/loop.conf" to "include /etc/qemu/more.conf\n")
        val (allow, _) = parseBridgePolicy("include /etc/qemu/more.conf\n", files::get)
        assertEquals(setOf("br1"), allow)
    }

    @Test
    fun theProbeListsAllowedBridgesAndDescribesTheHelper() {
        val host = ConfHost(mapOf("/usr/libexec/qemu-bridge-helper" to "", "/etc/qemu/bridge.conf" to "allow virbr0\nallow br0\ndeny br0\n"))
        val report = probeHostCapabilities(host)
        assertEquals(listOf("virbr0"), report.bridges)
        assertTrue(report.usable(HostCapability.QEMU_BRIDGE_HELPER))
        assertTrue(report.evidence.single { it.capability == HostCapability.QEMU_BRIDGE_HELPER }.detail.contains("setuid"))
    }

    @Test
    fun theProbeReportsAMissingHelperOrPolicy() {
        assertEquals(CapabilityStatus.UNAVAILABLE, probeHostCapabilities(ConfHost(emptyMap())).status(HostCapability.QEMU_BRIDGE_HELPER))
        val noConf = probeHostCapabilities(ConfHost(mapOf("/usr/libexec/qemu-bridge-helper" to "")))
        assertTrue(noConf.evidence.single { it.capability == HostCapability.QEMU_BRIDGE_HELPER }.detail.contains("no bridge.conf"))
        val denyAll = probeHostCapabilities(ConfHost(mapOf("/usr/libexec/qemu-bridge-helper" to "", "/etc/qemu/bridge.conf" to "allow br0\ndeny all\n")))
        assertTrue(denyAll.bridges.isEmpty())
        assertFalse(denyAll.usable(HostCapability.QEMU_BRIDGE_HELPER))
    }

    @Test
    fun allowAllStillHonoursNamedDenials() {
        val report = probeHostCapabilities(ConfHost(mapOf("/usr/libexec/qemu-bridge-helper" to "", "/etc/qemu/bridge.conf" to "allow all\ndeny br9\n")))
        assertEquals(listOf("all", "!br9"), report.bridges)
        assertTrue(bridgeAllowed("virbr0", report.bridges))
        assertFalse(bridgeAllowed("br9", report.bridges))
    }

    private fun ready(bridges: List<String>) = HostCapabilityReport(
        HostCapability.entries.map { CapabilityEvidence(it, CapabilityStatus.AVAILABLE, EvidenceBasis.OBSERVED, "ok") },
        bridges,
    )

    @Test
    fun aBridgedSpecIsRefusedUnlessThePolicyAllowsThatBridge() {
        val s = spec(VmNetwork.BRIDGE, "br0")
        assertTrue(requiredHostCapabilities(s).contains(HostCapability.QEMU_BRIDGE_HELPER))
        assertTrue(unmetHostRequirements(s, ready(listOf("br0"))).isEmpty())
        val refused = unmetHostRequirements(s, ready(listOf("virbr0")))
        assertEquals(1, refused.size)
        assertTrue(refused.single().contains("br0") && refused.single().contains("virbr0"))
        assertTrue(unmetHostRequirements(s, ready(emptyList())).single().contains("allowed: none"))
        assertFalse(requiredHostCapabilities(spec(VmNetwork.USER, null)).contains(HostCapability.QEMU_BRIDGE_HELPER))
    }
}
