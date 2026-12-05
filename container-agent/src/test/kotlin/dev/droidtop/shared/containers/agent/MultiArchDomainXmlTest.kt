package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.GuestArch
import dev.droidtop.shared.containers.engine.GuestArchCapability
import dev.droidtop.shared.containers.engine.LibvirtCapabilityReport
import dev.droidtop.shared.containers.engine.LibvirtConnection
import dev.droidtop.shared.containers.engine.VmAcceleration
import dev.droidtop.shared.containers.engine.VmBus
import dev.droidtop.shared.containers.engine.VmDisk
import dev.droidtop.shared.containers.engine.VmDisplay
import dev.droidtop.shared.containers.engine.VmFirmware
import dev.droidtop.shared.containers.engine.VmProvisioning
import dev.droidtop.shared.containers.engine.VmSpec
import dev.droidtop.shared.containers.engine.VmVideo
import java.io.ByteArrayInputStream
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.xpath.XPathConstants
import javax.xml.xpath.XPathFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Document
import org.w3c.dom.NodeList

class MultiArchDomainXmlTest {
    private fun parse(xml: String): Document {
        val factory = DocumentBuilderFactory.newInstance()
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        return factory.newDocumentBuilder().parse(ByteArrayInputStream(xml.toByteArray()))
    }

    private fun Document.count(path: String) =
        (XPathFactory.newInstance().newXPath().evaluate(path, this, XPathConstants.NODESET) as NodeList).length

    private fun Document.text(path: String): String = XPathFactory.newInstance().newXPath().evaluate(path, this)

    private fun spec(
        arch: GuestArch,
        firmware: VmFirmware = VmFirmware.UEFI,
        display: VmDisplay = VmDisplay.VNC,
        acceleration: VmAcceleration = VmAcceleration.TCG,
        provisioning: VmProvisioning? = null,
        machine: String? = null,
    ) = VmSpec(
        name = "g-${arch.libvirtName}", arch = arch, machine = machine, cpus = 2, memoryMiB = 2048,
        acceleration = acceleration, firmware = firmware, display = display,
        disks = listOf(VmDisk("/v/root.qcow2", createSizeGiB = 10)), provisioning = provisioning,
    )

    @Test
    fun aarch64UsesVirtWithUefiGicAndMaxCpuUnderEmulation() {
        val doc = parse(renderDomainXml(spec(GuestArch.AARCH64)))
        assertEquals("qemu", doc.text("/domain/@type"))
        assertEquals("aarch64", doc.text("/domain/os/type/@arch"))
        assertEquals("virt", doc.text("/domain/os/type/@machine"))
        assertEquals("efi", doc.text("/domain/os/@firmware"))
        assertEquals("3", doc.text("/domain/features/gic/@version"))
        assertEquals("max", doc.text("/domain/cpu/model"))
        assertEquals(1, doc.count("/domain/devices/controller[@type='usb']"))
        assertEquals(1, doc.count("/domain/devices/input[@type='keyboard'][@bus='usb']"))
        // Non-x86 machines get no x86-only firmware features.
        assertEquals(0, doc.count("/domain/os/firmware"))
        assertEquals(0, doc.count("/domain/features/smm"))
    }

    @Test
    fun aarch64UnderKvmPassesTheHostCpuThrough() {
        val doc = parse(renderDomainXml(spec(GuestArch.AARCH64, acceleration = VmAcceleration.KVM)))
        assertEquals("kvm", doc.text("/domain/@type"))
        assertEquals("host-passthrough", doc.text("/domain/cpu/@mode"))
    }

    @Test
    fun riscv64UsesVirtAndKeepsBiosOrUefiChoice() {
        val bios = parse(renderDomainXml(spec(GuestArch.RISCV64, firmware = VmFirmware.BIOS)))
        assertEquals("riscv64", bios.text("/domain/os/type/@arch"))
        assertEquals("virt", bios.text("/domain/os/type/@machine"))
        assertEquals(0, bios.count("/domain/os[@firmware]"))
        assertEquals(0, bios.count("/domain/features"))
        assertEquals(0, bios.count("/domain/cpu"))
        assertEquals("efi", parse(renderDomainXml(spec(GuestArch.RISCV64))).text("/domain/os/@firmware"))
    }

    @Test
    fun ppc64leUsesPseriesWithVgaAllowedAndNoUsbBusAssumptionsBroken() {
        val xml = renderDomainXml(spec(GuestArch.PPC64LE, firmware = VmFirmware.BIOS).copy(video = VmVideo.VGA))
        val doc = parse(xml)
        assertEquals("pseries", doc.text("/domain/os/type/@machine"))
        assertEquals("vga", doc.text("/domain/devices/video/model/@type"))
        assertEquals(1, doc.count("/domain/devices/serial[@type='pty']"))
    }

    @Test
    fun s390xHasNoPciDevicesAndUsesTheSclpConsole() {
        val doc = parse(renderDomainXml(spec(GuestArch.S390X, firmware = VmFirmware.BIOS, display = VmDisplay.NONE)))
        assertEquals("s390-ccw-virtio", doc.text("/domain/os/type/@machine"))
        assertEquals(0, doc.count("/domain/devices/controller[@type='usb']"))
        assertEquals(0, doc.count("/domain/devices/input"))
        assertEquals(0, doc.count("/domain/devices/serial"))
        assertEquals(0, doc.count("/domain/devices/video"))
        assertEquals("sclp", doc.text("/domain/devices/console/target/@type"))
        assertEquals("virtio", doc.text("/domain/devices/disk/target/@bus"))
    }

    @Test
    fun machineOverrideReplacesTheDefault() {
        assertEquals("virt-9.0", parse(renderDomainXml(spec(GuestArch.AARCH64, machine = "virt-9.0"))).text("/domain/os/type/@machine"))
        assertEquals("pc", parse(renderDomainXml(spec(GuestArch.X86_64, acceleration = VmAcceleration.KVM, machine = "pc"))).text("/domain/os/type/@machine"))
    }

    @Test
    fun cloudInitSeedIsAReadOnlyVirtioDiskOffX86() {
        val doc = parse(renderDomainXml(spec(GuestArch.AARCH64, provisioning = VmProvisioning.CloudInit("/v/seed.iso"))))
        assertEquals(0, doc.count("/domain/devices/disk[@device='cdrom']"))
        assertEquals("vdb", doc.text("/domain/devices/disk[2]/target/@dev"))
        assertEquals(1, doc.count("/domain/devices/disk[2]/readonly"))
    }

    @Test
    fun usbAndSataDisksNeverShareADeviceName() {
        val s = spec(GuestArch.X86_64, acceleration = VmAcceleration.KVM).copy(
            disks = listOf(
                VmDisk("/v/a.iso", bus = VmBus.SATA, cdrom = true),
                VmDisk("/v/b.iso", bus = VmBus.USB, cdrom = true),
            ),
        )
        val doc = parse(renderDomainXml(s))
        assertEquals("sda", doc.text("/domain/devices/disk[1]/target/@dev"))
        assertEquals("sdb", doc.text("/domain/devices/disk[2]/target/@dev"))
        assertEquals("usb", doc.text("/domain/devices/disk[2]/target/@bus"))
    }

    @Test
    fun soundUsesUsbAudioOffX86() {
        val s = spec(GuestArch.AARCH64).copy(pipewireRuntimeDir = "/run/user/1000")
        assertEquals("usb", parse(renderDomainXml(s)).text("/domain/devices/sound/@model"))
    }

    @Test
    fun specRejectsWhatAnArchitectureCannotCarry() {
        assertThrows(IllegalArgumentException::class.java) { spec(GuestArch.AARCH64, firmware = VmFirmware.BIOS) }
        assertThrows(IllegalArgumentException::class.java) { spec(GuestArch.AARCH64, firmware = VmFirmware.UEFI_SECURE_BOOT) }
        assertThrows(IllegalArgumentException::class.java) { spec(GuestArch.S390X, firmware = VmFirmware.BIOS) }
        assertThrows(IllegalArgumentException::class.java) { spec(GuestArch.AARCH64).copy(tpm = true) }
        assertThrows(IllegalArgumentException::class.java) { spec(GuestArch.AARCH64).copy(video = VmVideo.QXL) }
        assertThrows(IllegalArgumentException::class.java) { spec(GuestArch.RISCV64).copy(video = VmVideo.VGA) }
        assertThrows(IllegalArgumentException::class.java) {
            spec(GuestArch.RISCV64).copy(disks = listOf(VmDisk("/v/x.iso", bus = VmBus.SATA, cdrom = true)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            spec(GuestArch.S390X, firmware = VmFirmware.BIOS, display = VmDisplay.NONE).copy(
                disks = listOf(VmDisk("/v/x.iso", bus = VmBus.USB, cdrom = true)),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            spec(GuestArch.PPC64LE, firmware = VmFirmware.BIOS, provisioning = VmProvisioning.Ignition("/v/c.ign"))
        }
        assertThrows(IllegalArgumentException::class.java) { spec(GuestArch.AARCH64).copy(guest = dev.droidtop.shared.containers.engine.VmGuest.WINDOWS_11) }
        assertThrows(IllegalArgumentException::class.java) { spec(GuestArch.X86_64, machine = "Bad Machine") }
    }

    @Test
    fun customToolchainNamesTheEmulatorAndImageTool() {
        val chain = CustomQemuToolchain(mapOf(GuestArch.AARCH64 to "/opt/qemu/bin/qemu-system-aarch64"), "/opt/qemu/bin/qemu-img")
        val s = spec(GuestArch.AARCH64)
        assertEquals("/opt/qemu/bin/qemu-system-aarch64", parse(renderDomainXml(s, chain)).text("/domain/devices/emulator"))
        assertEquals(0, parse(renderDomainXml(s)).count("/domain/devices/emulator"))
        assertEquals("/opt/qemu/bin/qemu-img", diskCreationCommands(s, chain).single().first())
        assertEquals("/usr/bin/qemu-img", diskCreationCommands(s).single().first())
        assertThrows(IllegalArgumentException::class.java) { CustomQemuToolchain(emptyMap(), "qemu-img") }
    }

    private fun report(arch: String, kvm: Boolean, tcg: Boolean, machines: List<String> = listOf("virt"), loaders: List<String> = listOf("/f/AAVMF.fd")) =
        LibvirtCapabilityReport(
            LibvirtConnection.SESSION, "x86_64", null,
            listOf(GuestArchCapability(arch, "/usr/bin/qemu-system-$arch", machines, machines.firstOrNull(), kvm, tcg, firmwareLoaders = loaders, domainCapabilitiesKnown = true)),
        )

    @Test
    fun guestRequirementsDistinguishNativeFromEmulated() {
        val kvmSpec = spec(GuestArch.AARCH64, acceleration = VmAcceleration.KVM)
        val emulated = report("aarch64", kvm = false, tcg = true)
        val kvmProblems = unmetGuestRequirements(kvmSpec, emulated)
        assertEquals(1, kvmProblems.size)
        assertTrue(kvmProblems.single().contains("ask for TCG"))
        assertTrue(unmetGuestRequirements(spec(GuestArch.AARCH64), emulated).isEmpty())
        assertFalse(unmetGuestRequirements(spec(GuestArch.AARCH64), report("aarch64", kvm = false, tcg = false)).isEmpty())
    }

    @Test
    fun guestRequirementsRefuseMissingArchMachineAndFirmware() {
        assertTrue(unmetGuestRequirements(spec(GuestArch.RISCV64), report("aarch64", false, true)).single().contains("no emulator"))
        assertTrue(unmetGuestRequirements(spec(GuestArch.AARCH64, machine = "nope"), report("aarch64", false, true)).single().contains("machine 'nope'"))
        assertTrue(unmetGuestRequirements(spec(GuestArch.AARCH64), report("aarch64", false, true, loaders = emptyList())).single().contains("UEFI"))
    }
}
