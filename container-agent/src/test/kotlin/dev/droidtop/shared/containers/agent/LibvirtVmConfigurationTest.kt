package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.Compartment
import dev.droidtop.shared.containers.engine.CompartmentBackend
import dev.droidtop.shared.containers.engine.CompartmentRuntime
import dev.droidtop.shared.containers.engine.CompartmentVmConfigurationReply
import java.io.IOException
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class LibvirtVmConfigurationTest {
    private val uuid = "12345678-abcd-1234-abcd-1234567890ab"
    private val compartment = Compartment("test-vm", "Test VM", CompartmentRuntime(CompartmentBackend.LIBVIRT_QEMU_SESSION, uuid))
    private fun xml(contents: String, identity: String = uuid) =
        "<domain type='kvm'><uuid>$identity</uuid>$contents</domain>"

    @Test fun summaryIsConfiguredAndNeverExportsPathsCredentialsOrAddresses() {
        val report = parseVmConfiguration(xml("""
            <vcpu current="2">4</vcpu>
            <memory unit="GiB">2</memory><currentMemory unit="MiB">1024</currentMemory>
            <devices>
              <disk type="file" device="disk"><driver type="qcow2"/><source file="/private/user/disk.qcow2"/><target dev="vda" bus="virtio"/></disk>
              <disk device="cdrom"><source file="/private/install.iso"/><target dev="sda" bus="sata"/><readonly/></disk>
              <interface type="network"><mac address="12:34:56:78:9a:bc"/><source network="private-network"/><model type="virtio"/></interface>
              <graphics passwd="secret-value"/>
            </devices>
        """.trimIndent()), compartment.id, uuid)!!
        assertEquals(2, report.vcpus)
        assertEquals(4, report.maxVcpus)
        assertEquals(1073741824L, report.memoryBytes)
        assertEquals(2147483648L, report.maxMemoryBytes)
        assertEquals("vda", report.disks!![0].target)
        assertEquals("qcow2", report.disks!![0].format)
        assertFalse(report.disks!![0].readOnly)
        assertTrue(report.disks!![1].readOnly)
        assertEquals("network", report.interfaces!!.single().type)
        assertEquals("virtio", report.interfaces!!.single().model)
        val encoded = Json.encodeToString(CompartmentVmConfigurationReply.serializer(), report)
        for (secret in listOf("/private/", "secret-value", "12:34:", "private-network")) assertFalse(encoded.contains(secret))
    }

    @Test fun defaultsAndAbsentFieldsHaveDistinctSemantics() {
        val report = parseVmConfiguration(xml("<vcpu>3</vcpu><memory>1024</memory><devices/>"), compartment.id, uuid)!!
        assertEquals(3, report.vcpus)
        assertEquals(1048576L, report.memoryBytes)
        assertTrue(report.disks!!.isEmpty())
        assertTrue(report.interfaces!!.isEmpty())
        val unknown = parseVmConfiguration(xml("<vcpu current='bad'>2</vcpu><memory unit='GB'>2</memory><currentMemory unit='oops'>1</currentMemory>"), compartment.id, uuid)!!
        assertNull(unknown.vcpus)
        assertNull(unknown.memoryBytes)
        assertEquals(2000000000L, unknown.maxMemoryBytes)
        assertNull(unknown.disks)
        assertNull(unknown.interfaces)
    }

    @Test fun malformedOrWrongUuidNeverProducesReport() {
        assertNull(parseVmConfiguration(xml("<devices/>", "wrong"), compartment.id, uuid))
        assertNull(parseVmConfiguration("<not-domain/>", compartment.id, uuid))
        assertNull(parseVmConfiguration("<!DOCTYPE domain [<!ENTITY x SYSTEM 'file:///etc/passwd'>]>" + xml("&x;"), compartment.id, uuid))
        val overflow = parseVmConfiguration(xml("<memory unit='GiB'>9223372036854775807</memory>"), compartment.id, uuid)!!
        assertNull(overflow.memoryBytes)
    }

    @Test fun providerUsesExactUuidReadOnlyPersistentXmlAndChecksEnrollmentBeforeAfter() {
        var calls = 0
        var enrolled = true
        fun read() = readVmConfiguration(compartment, uuid, { enrolled }) { command ->
            calls++
            assertEquals(uuid, command.last())
            assertTrue(command[3].contains("openReadOnly"))
            assertTrue(command[3].contains("VIR_DOMAIN_XML_INACTIVE"))
            assertTrue(command[3].contains("isPersistent"))
            ProviderOutput(0, xml("<vcpu>3</vcpu>"))
        }
        assertTrue(read() is CompartmentVmConfigurationReply.Report)
        enrolled = false
        assertTrue(read() is CompartmentVmConfigurationReply.Unavailable)
        assertEquals(1, calls)
        enrolled = true
        assertTrue(readVmConfiguration(compartment, uuid, { enrolled }) {
            enrolled = false; ProviderOutput(0, xml("<vcpu>3</vcpu>"))
        } is CompartmentVmConfigurationReply.Unavailable)
    }

    @Test fun failedProviderAndWrongIdentityAreUnavailable() {
        assertTrue(readVmConfiguration(compartment, uuid, { true }) { ProviderOutput(2, "private-path") } is CompartmentVmConfigurationReply.Unavailable)
        assertTrue(readVmConfiguration(compartment, uuid, { true }) { throw IOException("private-path") } is CompartmentVmConfigurationReply.Unavailable)
        assertTrue(readVmConfiguration(compartment, "wrong", { true }) { error("must not run") } is CompartmentVmConfigurationReply.Unavailable)
        assertTrue(readVmConfiguration(compartment, uuid, { true }) { ProviderOutput(0, xml("", "wrong")) } is CompartmentVmConfigurationReply.Unavailable)
    }
}
