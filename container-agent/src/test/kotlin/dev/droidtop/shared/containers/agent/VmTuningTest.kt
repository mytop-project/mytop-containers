package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.VirtiofsShare
import dev.droidtop.shared.containers.engine.VmAcceleration
import dev.droidtop.shared.containers.engine.VmBus
import dev.droidtop.shared.containers.engine.VmDisk
import dev.droidtop.shared.containers.engine.VmSpec
import java.io.ByteArrayInputStream
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.xpath.XPathConstants
import javax.xml.xpath.XPathFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.w3c.dom.Document
import org.w3c.dom.NodeList

class VmTuningTest {
    private fun parse(xml: String): Document {
        val factory = DocumentBuilderFactory.newInstance()
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        return factory.newDocumentBuilder().parse(ByteArrayInputStream(xml.toByteArray()))
    }

    private fun Document.count(path: String) =
        (XPathFactory.newInstance().newXPath().evaluate(path, this, XPathConstants.NODESET) as NodeList).length

    private fun Document.text(path: String): String = XPathFactory.newInstance().newXPath().evaluate(path, this)

    private fun spec(
        cpus: Int = 4,
        pin: List<Int> = emptyList(),
        emulator: List<Int> = emptyList(),
        hugepages: Boolean = false,
        iothreads: Boolean = false,
        shares: List<VirtiofsShare> = emptyList(),
    ) = VmSpec(
        name = "tuned", cpus = cpus, memoryMiB = 4096, acceleration = VmAcceleration.KVM,
        disks = listOf(VmDisk("/v/a.qcow2"), VmDisk("/v/b.iso", bus = VmBus.SATA, cdrom = true)),
        cpuPinning = pin, emulatorCpus = emulator, hugepages = hugepages, iothreads = iothreads, shares = shares,
    )

    @Test
    fun anUntunedGuestHasNoPinningHugepagesOrIoThreads() {
        val doc = parse(renderDomainXml(spec()))
        assertEquals(0, doc.count("/domain/cputune"))
        assertEquals(0, doc.count("/domain/memoryBacking"))
        assertEquals(0, doc.count("/domain/iothreads"))
        assertEquals(0, doc.count("//driver[@iothread]"))
    }

    @Test
    fun eachVirtualCpuIsPinnedToItsHostCpu() {
        val doc = parse(renderDomainXml(spec(pin = listOf(2, 3, 4, 5), emulator = listOf(0, 1))))
        assertEquals(4, doc.count("/domain/cputune/vcpupin"))
        assertEquals("3", doc.text("/domain/cputune/vcpupin[@vcpu='1']/@cpuset"))
        assertEquals("5", doc.text("/domain/cputune/vcpupin[@vcpu='3']/@cpuset"))
        assertEquals("0,1", doc.text("/domain/cputune/emulatorpin/@cpuset"))
    }

    @Test
    fun emulatorPinningAloneIsAllowed() {
        val doc = parse(renderDomainXml(spec(emulator = listOf(0))))
        assertEquals(0, doc.count("/domain/cputune/vcpupin"))
        assertEquals("0", doc.text("/domain/cputune/emulatorpin/@cpuset"))
    }

    @Test
    fun pinningMustCoverEveryVcpuWithDistinctValidHostCpus() {
        assertThrows(IllegalArgumentException::class.java) { spec(pin = listOf(0, 1)) }
        assertThrows(IllegalArgumentException::class.java) { spec(cpus = 2, pin = listOf(1, 1)) }
        assertThrows(IllegalArgumentException::class.java) { spec(cpus = 1, pin = listOf(-1)) }
        assertThrows(IllegalArgumentException::class.java) { spec(cpus = 1, pin = listOf(5000)) }
        assertThrows(IllegalArgumentException::class.java) { spec(emulator = listOf(1, 1)) }
    }

    @Test
    fun hugepagesAndSharedMemoryShareOneBackingElement() {
        val huge = parse(renderDomainXml(spec(hugepages = true)))
        assertEquals(1, huge.count("/domain/memoryBacking/hugepages"))
        assertEquals(0, huge.count("/domain/memoryBacking/access"))
        val both = parse(renderDomainXml(spec(hugepages = true, shares = listOf(VirtiofsShare("/h", "t")))))
        assertEquals(1, both.count("/domain/memoryBacking"))
        assertEquals(1, both.count("/domain/memoryBacking/hugepages"))
        assertEquals("shared", both.text("/domain/memoryBacking/access/@mode"))
    }

    @Test
    fun ioThreadsApplyToVirtioDisksOnly() {
        val doc = parse(renderDomainXml(spec(iothreads = true)))
        assertEquals("1", doc.text("/domain/iothreads"))
        assertEquals(1, doc.count("//disk[target/@bus='virtio']/driver[@iothread='1']"))
        assertEquals(0, doc.count("//disk[target/@bus='sata']/driver[@iothread]"))
    }
}
