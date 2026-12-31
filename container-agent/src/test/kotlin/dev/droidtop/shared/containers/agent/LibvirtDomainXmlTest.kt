package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.CapabilityEvidence
import dev.droidtop.shared.containers.engine.CapabilityStatus
import dev.droidtop.shared.containers.engine.EvidenceBasis
import dev.droidtop.shared.containers.engine.HostCapability
import dev.droidtop.shared.containers.engine.HostCapabilityReport
import dev.droidtop.shared.containers.engine.VirtiofsShare
import dev.droidtop.shared.containers.engine.VmAcceleration
import dev.droidtop.shared.containers.engine.VmBus
import dev.droidtop.shared.containers.engine.VmDisk
import dev.droidtop.shared.containers.engine.VmDisplay
import dev.droidtop.shared.containers.engine.VmFirmware
import dev.droidtop.shared.containers.engine.VmGuest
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

class LibvirtDomainXmlTest {
    private fun parse(xml: String): Document {
        val factory = DocumentBuilderFactory.newInstance()
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        factory.isNamespaceAware = true
        return factory.newDocumentBuilder().parse(ByteArrayInputStream(xml.toByteArray()))
    }

    private fun Document.count(path: String): Int =
        (XPathFactory.newInstance().newXPath().evaluate(path, this, XPathConstants.NODESET) as NodeList).length

    private fun Document.text(path: String): String = XPathFactory.newInstance().newXPath().evaluate(path, this)

    private val disk = VmDisk("/home/u/vms/a.qcow2", createSizeGiB = 40)
    private fun linux(
        firmware: VmFirmware = VmFirmware.UEFI,
        shares: List<VirtiofsShare> = emptyList(),
        provisioning: VmProvisioning? = null,
        display: VmDisplay = VmDisplay.SPICE,
        video: VmVideo = VmVideo.VIRTIO,
        audio: String? = null,
        acceleration: VmAcceleration = VmAcceleration.KVM,
    ) = VmSpec(
        name = "dev-box", cpus = 4, memoryMiB = 4096, firmware = firmware, disks = listOf(disk), shares = shares,
        provisioning = provisioning, display = display, video = video, pipewireRuntimeDir = audio, acceleration = acceleration,
    )

    private fun windows() = VmSpec(
        name = "win11", guest = VmGuest.WINDOWS_11, cpus = 8, memoryMiB = 16384, firmware = VmFirmware.UEFI_SECURE_BOOT,
        tpm = true, disks = listOf(VmDisk("/v/win.qcow2", createSizeGiB = 128), VmDisk("/v/win11.iso", bus = VmBus.SATA, cdrom = true, bootOrder = 1)),
        video = VmVideo.QXL,
    )

    @Test
    fun linuxGuestIsWellFormedWithVirtioDevices() {
        val doc = parse(renderDomainXml(linux()))
        assertEquals("kvm", doc.text("/domain/@type"))
        assertEquals("dev-box", doc.text("/domain/name"))
        assertEquals("4", doc.text("/domain/vcpu"))
        assertEquals("4096", doc.text("/domain/memory"))
        assertEquals("q35", doc.text("/domain/os/type/@machine"))
        assertEquals("efi", doc.text("/domain/os/@firmware"))
        assertEquals("vda", doc.text("/domain/devices/disk/target/@dev"))
        assertEquals("virtio", doc.text("/domain/devices/disk/target/@bus"))
        assertEquals("virtio", doc.text("/domain/devices/interface/model/@type"))
        assertEquals("host-passthrough", doc.text("/domain/cpu/@mode"))
        assertEquals(1, doc.count("/domain/devices/memballoon[@model='virtio']"))
        assertEquals(1, doc.count("/domain/devices/rng[@model='virtio']"))
    }

    @Test
    fun ephemeralWritesApplyOnlyToWritableGuestDisks() {
        val spec = linux().copy(discardDiskChanges = true, disks = listOf(
            VmDisk("/v/guest.qcow2"), VmDisk("/v/live.iso", bus = VmBus.SATA, cdrom = true, readOnly = true)))
        val xml = parse(renderDomainXml(spec))
        assertEquals(1, xml.count("/domain/devices/disk/transient"))
        assertEquals(0, xml.count("/domain/devices/disk[@device='cdrom']/transient"))
        assertEquals(0, parse(renderDomainXml(spec.copy(discardDiskChanges = false))).count("/domain/devices/disk/transient"))
    }

    @Test
    fun serialConsoleIsAlwaysPresentForThePreviewPath() {
        val doc = parse(renderDomainXml(linux(display = VmDisplay.NONE)))
        assertEquals(1, doc.count("/domain/devices/serial[@type='pty']"))
        assertEquals(1, doc.count("/domain/devices/console[@type='pty']/target[@type='serial']"))
        assertEquals(0, doc.count("/domain/devices/graphics"))
    }

    @Test
    fun biosGuestHasNoFirmwareAttribute() {
        val doc = parse(renderDomainXml(linux(firmware = VmFirmware.BIOS)))
        assertEquals(0, doc.count("/domain/os[@firmware]"))
        assertEquals(0, doc.count("/domain/os/firmware"))
        assertEquals(0, doc.count("/domain/features/smm"))
    }

    @Test
    fun secureBootEnablesKeysSmmAndSecureLoader() {
        val doc = parse(renderDomainXml(linux(firmware = VmFirmware.UEFI_SECURE_BOOT)))
        assertEquals(1, doc.count("/domain/os/firmware/feature[@name='secure-boot' and @enabled='yes']"))
        assertEquals(1, doc.count("/domain/os/firmware/feature[@name='enrolled-keys' and @enabled='yes']"))
        assertEquals("yes", doc.text("/domain/os/loader/@secure"))
        assertEquals("on", doc.text("/domain/features/smm/@state"))
    }

    @Test
    fun plainUefiDisablesSecureBoot() {
        val doc = parse(renderDomainXml(linux()))
        assertEquals(1, doc.count("/domain/os/firmware/feature[@name='secure-boot' and @enabled='no']"))
    }

    @Test
    fun windows11GetsTpmHypervAndLocalClock() {
        val doc = parse(renderDomainXml(windows()))
        assertEquals("2.0", doc.text("/domain/devices/tpm/backend/@version"))
        assertEquals("emulator", doc.text("/domain/devices/tpm/backend/@type"))
        assertEquals("tpm-crb", doc.text("/domain/devices/tpm/@model"))
        assertEquals("localtime", doc.text("/domain/clock/@offset"))
        assertEquals(1, doc.count("/domain/features/hyperv"))
        assertEquals("qxl", doc.text("/domain/devices/video/model/@type"))
        // The installer ISO is a read-only SATA CD-ROM that boots first.
        assertEquals(1, doc.count("/domain/devices/disk[@device='cdrom']/readonly"))
        assertEquals("1", doc.text("/domain/devices/disk[@device='cdrom']/boot/@order"))
        assertEquals("sda", doc.text("/domain/devices/disk[@device='cdrom']/target/@dev"))
        assertEquals("raw", doc.text("/domain/devices/disk[@device='cdrom']/driver/@type"))
    }

    @Test
    fun windows11SpecValidationRejectsWhatItCannotBoot() {
        val base = windows()
        assertThrows(IllegalArgumentException::class.java) { base.copy(tpm = false) }
        assertThrows(IllegalArgumentException::class.java) { base.copy(firmware = VmFirmware.BIOS) }
        assertThrows(IllegalArgumentException::class.java) { base.copy(acceleration = VmAcceleration.TCG) }
        assertThrows(IllegalArgumentException::class.java) { base.copy(video = VmVideo.VIRTIO) }
    }

    @Test
    fun spiceSoundUsesTheDisplayConnectionWithoutTheDesktopPipewireSocket() {
        val spec = linux().copy(connection = dev.droidtop.shared.containers.engine.LibvirtConnection.SYSTEM, spiceAudio = true)
        val doc = parse(renderDomainXml(spec))
        assertEquals(1, doc.count("/domain/devices/audio[@type='spice']"))
        assertEquals(1, doc.count("/domain/devices/sound/audio[@id='1']"))
        assertEquals(0, doc.count("/domain/devices/audio[@type='pipewire']"))
        assertThrows(IllegalArgumentException::class.java) { spec.copy(display = VmDisplay.NONE) }
        assertThrows(IllegalArgumentException::class.java) { spec.copy(pipewireRuntimeDir = "/run/user/1000") }
    }

    @Test
    fun virtiofsSharesNeedSharedMemoryAndAreReportedAsHostPassthrough() {
        val doc = parse(renderDomainXml(linux(shares = listOf(VirtiofsShare("/home/u/src", "src"), VirtiofsShare("/home/u/ro", "ro", readOnly = true)))))
        assertEquals("memfd", doc.text("/domain/memoryBacking/source/@type"))
        assertEquals("shared", doc.text("/domain/memoryBacking/access/@mode"))
        assertEquals(2, doc.count("/domain/devices/filesystem[@type='mount']/driver[@type='virtiofs']"))
        // The shipped lifecycle evidence reads source/@dir as HOST_FILESYSTEM_PASSTHROUGH.
        assertEquals("/home/u/src", doc.text("/domain/devices/filesystem[1]/source/@dir"))
        assertEquals(1, doc.count("/domain/devices/filesystem[target/@dir='ro']/readonly"))
        assertEquals(0, parse(renderDomainXml(linux())).count("/domain/memoryBacking"))
    }

    @Test
    fun cloudInitSeedIsAReadOnlyCdrom() {
        val doc = parse(renderDomainXml(linux(provisioning = VmProvisioning.CloudInit("/v/seed.iso"))))
        assertEquals(2, doc.count("/domain/devices/disk"))
        assertEquals("/v/seed.iso", doc.text("/domain/devices/disk[@device='cdrom']/source/@file"))
        assertEquals(1, doc.count("/domain/devices/disk[@device='cdrom']/readonly"))
    }

    @Test
    fun ignitionUsesFwCfgThroughTheQemuNamespace() {
        val xml = renderDomainXml(linux(provisioning = VmProvisioning.Ignition("/v/config.ign")))
        assertTrue(xml.contains("xmlns:qemu=\"http://libvirt.org/schemas/domain/qemu/1.0\""))
        val doc = parse(xml)
        assertEquals("-fw_cfg", doc.text("/domain/*[local-name()='commandline']/*[local-name()='arg'][1]/@value"))
        assertEquals("name=opt/com.coreos/config,file=/v/config.ign", doc.text("/domain/*[local-name()='commandline']/*[local-name()='arg'][2]/@value"))
        assertFalse(renderDomainXml(linux()).contains("xmlns:qemu"))
    }

    @Test
    fun ignitionPathCannotInjectQemuOptions() {
        assertThrows(IllegalArgumentException::class.java) { VmProvisioning.Ignition("/v/a,file=/etc/shadow") }
    }

    @Test
    fun audioUsesPipewireAndIsAbsentByDefault() {
        val doc = parse(renderDomainXml(linux(audio = "/run/user/1000")))
        assertEquals("pipewire", doc.text("/domain/devices/audio/@type"))
        assertEquals("/run/user/1000", doc.text("/domain/devices/audio/@runtimeDir"))
        assertEquals("1", doc.text("/domain/devices/sound/audio/@id"))
        val silent = parse(renderDomainXml(linux()))
        assertEquals(0, silent.count("/domain/devices/audio"))
        assertEquals(0, silent.count("/domain/devices/sound"))
    }

    @Test
    fun spiceAddsAgentChannelAndVncDoesNot() {
        val spice = parse(renderDomainXml(linux()))
        assertEquals(1, spice.count("/domain/devices/graphics[@type='spice']"))
        assertEquals(1, spice.count("/domain/devices/channel[@type='spicevmc']"))
        val vnc = parse(renderDomainXml(linux(display = VmDisplay.VNC)))
        assertEquals(1, vnc.count("/domain/devices/graphics[@type='vnc']"))
        assertEquals(0, vnc.count("/domain/devices/channel[@type='spicevmc']"))
    }

    @Test
    fun virgl3dNeedsSpiceAndTurnsOnGlAndAcceleration() {
        val doc = parse(renderDomainXml(linux(video = VmVideo.VIRTIO_3D)))
        assertEquals("yes", doc.text("/domain/devices/graphics/gl/@enable"))
        assertEquals("yes", doc.text("/domain/devices/video/model/acceleration/@accel3d"))
        assertThrows(IllegalArgumentException::class.java) { linux(video = VmVideo.VIRTIO_3D, display = VmDisplay.VNC) }
    }

    @Test
    fun softwareEmulationUsesQemuTypeAndGenericCpu() {
        val doc = parse(renderDomainXml(linux(acceleration = VmAcceleration.TCG)))
        assertEquals("qemu", doc.text("/domain/@type"))
        assertEquals("qemu64", doc.text("/domain/cpu/model"))
    }

    @Test
    fun valuesAreEscapedSoTheyCannotBreakOutOfTheDocument() {
        val spec = linux().copy(disks = listOf(VmDisk("/v/a\"><evil/>&b.qcow2")))
        val doc = parse(renderDomainXml(spec))
        assertEquals(0, doc.count("//evil"))
        assertEquals("/v/a\"><evil/>&b.qcow2", doc.text("/domain/devices/disk/source/@file"))
    }

    @Test
    fun specValidationRejectsBadInput() {
        assertThrows(IllegalArgumentException::class.java) { linux().copy(name = "bad name") }
        assertThrows(IllegalArgumentException::class.java) { linux().copy(cpus = 0) }
        assertThrows(IllegalArgumentException::class.java) { linux().copy(memoryMiB = 64) }
        assertThrows(IllegalArgumentException::class.java) { linux().copy(disks = emptyList()) }
        assertThrows(IllegalArgumentException::class.java) { VmDisk("relative.qcow2") }
        assertThrows(IllegalArgumentException::class.java) { VmDisk("/v/../etc/x") }
        assertThrows(IllegalArgumentException::class.java) { VmDisk("/v/a.iso", cdrom = true) }
        assertThrows(IllegalArgumentException::class.java) { VirtiofsShare("/h", "bad tag") }
        assertThrows(IllegalArgumentException::class.java) { linux().copy(disks = listOf(disk, disk)) }
    }

    @Test
    fun diskCreationOnlyForNewImages() {
        val spec = linux().copy(disks = listOf(disk, VmDisk("/v/existing.qcow2")))
        assertEquals(
            listOf(listOf("/usr/bin/qemu-img", "create", "-f", "qcow2", "--", "/home/u/vms/a.qcow2", "40G")),
            diskCreationCommands(spec),
        )
    }

    private fun report(vararg available: HostCapability) = HostCapabilityReport(
        HostCapability.entries.map {
            CapabilityEvidence(
                it, if (it in available) CapabilityStatus.AVAILABLE else CapabilityStatus.UNAVAILABLE,
                EvidenceBasis.OBSERVED, "detail for $it",
            )
        },
    )

    @Test
    fun hostRequirementsFollowTheSpec() {
        assertEquals(
            setOf(HostCapability.QEMU_SYSTEM, HostCapability.LIBVIRT_SESSION, HostCapability.KVM_DEVICE, HostCapability.OVMF_UEFI, HostCapability.SPICE),
            requiredHostCapabilities(linux()),
        )
        val win = requiredHostCapabilities(windows())
        assertTrue(HostCapability.SWTPM in win && HostCapability.OVMF_SECURE_BOOT in win)
        assertFalse(HostCapability.KVM_DEVICE in requiredHostCapabilities(linux(acceleration = VmAcceleration.TCG)))
        assertTrue(HostCapability.VIRTIOFS in requiredHostCapabilities(linux(shares = listOf(VirtiofsShare("/h", "t")))))
    }

    @Test
    fun unmetRequirementsExplainEachMissingFacility() {
        val all = report(*requiredHostCapabilities(windows()).toTypedArray())
        assertTrue(unmetHostRequirements(windows(), all).isEmpty())
        val noTpm = report(*(requiredHostCapabilities(windows()) - HostCapability.SWTPM).toTypedArray())
        val unmet = unmetHostRequirements(windows(), noTpm)
        assertEquals(1, unmet.size)
        assertTrue(unmet.single().startsWith("SWTPM: detail for SWTPM"))
    }

    @Test
    fun anUnconfirmedLibvirtSessionSocketDoesNotBlockCreation() {
        val unknown = HostCapabilityReport(
            requiredHostCapabilities(linux()).map {
                CapabilityEvidence(
                    it, if (it == HostCapability.LIBVIRT_SESSION) CapabilityStatus.UNKNOWN else CapabilityStatus.AVAILABLE,
                    EvidenceBasis.OBSERVED, "x",
                )
            },
        )
        assertTrue(unmetHostRequirements(linux(), unknown).isEmpty())
        assertEquals(listOf("QEMU_SYSTEM: not probed"), unmetHostRequirements(linux(), HostCapabilityReport(unknown.evidence.filter { it.capability != HostCapability.QEMU_SYSTEM })))
    }
}
