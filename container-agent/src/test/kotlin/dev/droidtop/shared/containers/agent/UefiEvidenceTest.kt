package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.CapabilityEvidence
import dev.droidtop.shared.containers.engine.CapabilityStatus
import dev.droidtop.shared.containers.engine.EvidenceBasis
import dev.droidtop.shared.containers.engine.HostCapability
import dev.droidtop.shared.containers.engine.HostCapabilityReport
import dev.droidtop.shared.containers.engine.LibvirtCapabilityReply
import dev.droidtop.shared.containers.engine.LibvirtConnection
import dev.droidtop.shared.containers.engine.VmAcceleration
import dev.droidtop.shared.containers.engine.VmDisk
import dev.droidtop.shared.containers.engine.VmFirmware
import dev.droidtop.shared.containers.engine.VmSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The refusal found on a live libvirt 12 / QEMU 11 host: UEFI refused while libvirt and the descriptors both had firmware. */
class UefiEvidenceTest {
    private val capabilities = """
        <capabilities>
          <host><cpu><arch>x86_64</arch></cpu></host>
          <guest>
            <os_type>hvm</os_type>
            <arch name='x86_64'>
              <emulator>/usr/bin/qemu-system-x86_64</emulator>
              <machine maxCpus='4096'>pc-q35-11.1</machine>
              <machine canonical='pc-q35-11.1' maxCpus='4096'>q35</machine>
              <domain type='qemu'/>
              <domain type='kvm'/>
            </arch>
          </guest>
        </capabilities>
    """.trimIndent()

    private val realDomcaps: String = javaClass.getResourceAsStream("/libvirt12-domcaps-x86_64-q35-kvm.xml")!!.readBytes().decodeToString()

    private fun report(vararg answers: DomainCapabilitiesInput, failures: List<DomainCapabilitiesFailure> = emptyList()) =
        parseLibvirtCapabilities(LibvirtProbeOutput(12_006_000L, capabilities, answers.toList(), failures), LibvirtConnection.SESSION)

    private val spec = VmSpec(
        name = "win", cpus = 2, memoryMiB = 4096, acceleration = VmAcceleration.KVM, firmware = VmFirmware.UEFI,
        disks = listOf(VmDisk("/v/win.qcow2", createSizeGiB = 40)),
    )

    private fun host(ovmf: CapabilityStatus) = HostCapabilityReport(
        HostCapability.entries.map {
            CapabilityEvidence(it, if (it == HostCapability.OVMF_UEFI) ovmf else CapabilityStatus.AVAILABLE, EvidenceBasis.OBSERVED, "probe says ${it.name}")
        },
    )

    @Test
    fun theRealLibvirt12AnswerFillsEveryDeviceFact() {
        val x86 = report(DomainCapabilitiesInput("x86_64", "q35", "kvm", realDomcaps)).guest("x86_64")!!
        assertTrue(x86.domainCapabilitiesKnown)
        assertNull(x86.domainCapabilitiesProblem)
        assertTrue(x86.firmwareAutoselect)
        assertTrue("/usr/share/edk2/ovmf/OVMF_CODE_4M.qcow2" in x86.firmwareLoaders)
        assertEquals(listOf("sdl", "vnc", "spice", "egl-headless", "dbus"), x86.graphics)
        assertTrue("virtio" in x86.video && "qxl" in x86.video)
        assertEquals(listOf("fdc", "scsi", "virtio", "usb", "sata", "nvme"), x86.diskBuses)
        assertEquals(listOf("usb", "pci", "scsi"), x86.hostdevSubsystems)
        assertEquals(listOf("tpm-tis", "tpm-crb"), x86.tpmModels)
        assertEquals(listOf("path", "virtiofs"), x86.filesystemDrivers)
    }

    @Test
    fun withTheRealAnswerAUefiTpmSpecIsAccepted() {
        val libvirt = report(DomainCapabilitiesInput("x86_64", "q35", "kvm", realDomcaps))
        val windows = spec.copy(tpm = true)
        assertTrue(unmetGuestRequirements(windows, libvirt, host(CapabilityStatus.AVAILABLE)).isEmpty())
        assertTrue(unmetHostRequirements(windows, host(CapabilityStatus.AVAILABLE), libvirt.guest("x86_64")).isEmpty())
    }

    @Test
    fun aMissingAnswerIsExplainedNotReadAsNoFirmware() {
        val failed = report(failures = listOf(DomainCapabilitiesFailure("x86_64", "kvm", "unsupported configuration")))
        val x86 = failed.guest("x86_64")!!
        assertFalse(x86.domainCapabilitiesKnown)
        assertEquals("libvirt refused the kvm query: unsupported configuration", x86.domainCapabilitiesProblem)
        // No libvirt answer: the descriptors decide, and libvirt does not veto what it never reported.
        assertTrue(unmetGuestRequirements(spec, failed, host(CapabilityStatus.AVAILABLE)).isEmpty())
        assertTrue(unmetHostRequirements(spec, host(CapabilityStatus.AVAILABLE), x86).isEmpty())
        assertEquals(1, unmetHostRequirements(spec, host(CapabilityStatus.UNAVAILABLE), x86).size)
    }

    @Test
    fun anUnreadableAnswerKeepsTheParserReasonAndFallsBackToTheNextAnswer() {
        val onlyBroken = report(DomainCapabilitiesInput("x86_64", "q35", "kvm", "<not xml")).guest("x86_64")!!
        assertFalse(onlyBroken.domainCapabilitiesKnown)
        assertTrue(onlyBroken.domainCapabilitiesProblem!!.startsWith("libvirt returned domain capabilities that could not be read"))
        val fallback = report(
            DomainCapabilitiesInput("x86_64", "q35", "kvm", "<not xml"),
            DomainCapabilitiesInput("x86_64", "q35", "qemu", realDomcaps),
        ).guest("x86_64")!!
        assertTrue(fallback.domainCapabilitiesKnown)
        assertTrue(fallback.firmwareAutoselect)
    }

    @Test
    fun anAnswerThatIsNotDomainCapabilitiesIsNotTrusted() {
        val wrong = report(DomainCapabilitiesInput("x86_64", "q35", "kvm", "<capabilities/>")).guest("x86_64")!!
        assertFalse(wrong.domainCapabilitiesKnown)
        assertNotNull(wrong.domainCapabilitiesProblem)
    }

    @Test
    fun whenLibvirtAnswersWithNoFirmwareItDecidesAndNamesTheDisagreement() {
        val empty = realDomcaps.replace(Regex("<loader supported='yes'>.*?</loader>", RegexOption.DOT_MATCHES_ALL), "<loader supported='no'/>")
            .replace("<value>efi</value>", "")
        val libvirt = report(DomainCapabilitiesInput("x86_64", "q35", "kvm", empty))
        val x86 = libvirt.guest("x86_64")!!
        assertTrue(x86.domainCapabilitiesKnown && x86.firmwareLoaders.isEmpty() && !x86.firmwareAutoselect)
        val problems = unmetGuestRequirements(spec, libvirt, host(CapabilityStatus.AVAILABLE))
        assertEquals(1, problems.size)
        assertTrue(problems.single().contains("libvirt reports no UEFI firmware"))
        assertTrue(problems.single().contains("descriptors"))
        // The descriptor check steps aside so the refusal is stated once.
        assertTrue(unmetHostRequirements(spec, host(CapabilityStatus.UNAVAILABLE), x86).isEmpty())
    }

    @Test
    fun theFormAndCreateGiveTheSameAnswer() {
        val libvirt = LibvirtCapabilityReply.Report(report(DomainCapabilitiesInput("x86_64", "q35", "kvm", realDomcaps)))
        val json = """{"name":"win","cpus":2,"memoryMiB":4096,"acceleration":"KVM","firmware":"UEFI","tpm":true,"disks":[{"path":"/v/win.qcow2","createSizeGiB":40}]}"""
        val reply = validateSpec("vm", json, libvirt = { libvirt }) { host(CapabilityStatus.AVAILABLE) }
        assertTrue(reply.problems.toString(), reply.ok)
        val none = validateSpec("vm", json, libvirt = { LibvirtCapabilityReply.Unavailable("no session") }) { host(CapabilityStatus.UNAVAILABLE) }
        assertFalse(none.ok)
    }

    @Test
    fun domainCapabilitiesAreAskedOnANormalSessionConnectionBecauseLibvirt12ForbidsReadOnly() {
        val script = LIBVIRT_CAPABILITIES
        assertTrue(script.contains("libvirt.openReadOnly(\"qemu:///session\")"))
        assertTrue(script.contains("libvirt.open(\"qemu:///session\")"))
        assertTrue(script.contains("queries.getDomainCapabilities("))
        assertFalse(script.contains("connection.getDomainCapabilities("))
        // The connection and the script stay on the user's own session, never the system daemon.
        assertFalse(script.contains("qemu:///system"))
        // A failed second connection is reported per architecture instead of hiding the host facts.
        assertTrue(script.contains("queries_error"))
    }
}
