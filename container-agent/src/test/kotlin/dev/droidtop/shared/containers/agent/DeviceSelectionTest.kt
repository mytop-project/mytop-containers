package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.CameraRoute
import dev.droidtop.shared.containers.engine.CapabilityEvidence
import dev.droidtop.shared.containers.engine.CapabilityStatus
import dev.droidtop.shared.containers.engine.EvidenceBasis
import dev.droidtop.shared.containers.engine.GuestArch
import dev.droidtop.shared.containers.engine.GuestArchCapability
import dev.droidtop.shared.containers.engine.HostCapability
import dev.droidtop.shared.containers.engine.HostCapabilityReport
import dev.droidtop.shared.containers.engine.IntegratedGpu
import dev.droidtop.shared.containers.engine.IntegratedSpec
import dev.droidtop.shared.containers.engine.LibvirtCapabilityReport
import dev.droidtop.shared.containers.engine.LibvirtConnection
import dev.droidtop.shared.containers.engine.VmDisk
import dev.droidtop.shared.containers.engine.VmDisplay
import dev.droidtop.shared.containers.engine.VmSpec
import dev.droidtop.shared.containers.engine.VmUsbCamera
import java.io.ByteArrayInputStream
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

/**
 * Explicit selection and validation of camera, USB, graphics and audio devices: what the probe sees, what a container or
 * VM may be created with, and that an unselected, stale or unauthorized device is never attached.
 */
class DeviceSelectionTest {
    private class Host(
        val present: Set<String>,
        val denied: Set<String> = emptySet(),
        val runtime: String? = "/run/user/1000",
        /** Files the fake sysfs can read, by absolute path. */
        val text: Map<String, String> = emptyMap(),
        /** Symlinks the fake host resolves, by absolute path. */
        val links: Map<String, String> = emptyMap(),
    ) : HostView {
        override fun exists(path: String) = path in present || path in text
        override fun readText(path: String): String? = text[path]
        override fun accessible(path: String, write: Boolean) = path in present && path !in denied
        override fun list(dir: String) = (present + text.keys).filter { it.startsWith("$dir/") && '/' !in it.removePrefix("$dir/") }.distinct().sorted()
        override fun env(name: String) = if (name == "XDG_RUNTIME_DIR") runtime else null
        override fun realPath(path: String) = links[path]
    }

    private fun report(
        vararg missing: HostCapability,
        video: List<String> = emptyList(),
        usb: List<String> = emptyList(),
        cameras: List<CameraRoute> = emptyList(),
    ) = HostCapabilityReport(
        HostCapability.entries.map {
            CapabilityEvidence(it, if (it in missing) CapabilityStatus.UNAVAILABLE else CapabilityStatus.AVAILABLE, EvidenceBasis.OBSERVED, "probe says ${it.name}")
        },
        videoNodes = video, usbNodes = usb, cameras = cameras,
    )

    private fun container(devices: List<String> = emptyList(), audio: Boolean = false, gpu: IntegratedGpu = IntegratedGpu.NONE) =
        IntegratedSpec("box", "registry.fedoraproject.org/fedora-toolbox:45", devices = devices, audio = audio, gpu = gpu)

    private val disk = VmDisk("/home/u/vms/a.qcow2", createSizeGiB = 40)
    private fun vm(
        arch: GuestArch = GuestArch.X86_64,
        connection: LibvirtConnection = LibvirtConnection.SESSION,
        pipewire: String? = null,
        spiceAudio: Boolean = false,
        microphone: Boolean = false,
        usb: List<String> = emptyList(),
        display: VmDisplay = VmDisplay.SPICE,
        cameras: List<VmUsbCamera> = emptyList(),
    ) = VmSpec(
        name = "dev-box", arch = arch, connection = connection, cpus = 2, memoryMiB = 2048, disks = listOf(disk), display = display,
        pipewireRuntimeDir = pipewire, spiceAudio = spiceAudio, microphone = microphone, usbDevices = usb, cameras = cameras,
    )

    private val camera = VmUsbCamera("/dev/video0", "/dev/bus/usb/001/002")
    private val cameraRoute = CameraRoute("/dev/video0", "/dev/bus/usb/001/002", "Desk Cam", listOf("audio, such as a microphone"))

    private fun parse(xml: String): Document =
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(ByteArrayInputStream(xml.toByteArray()))

    private fun Document.count(path: String) = (XPathFactory.newInstance().newXPath().evaluate(path, this, XPathConstants.NODESET) as NodeList).length
    private fun Document.text(path: String) = XPathFactory.newInstance().newXPath().evaluate(path, this)

    // ---- the probe: only nodes the service user can open, in exact forms ----

    @Test
    fun theProbeListsOnlyObservedAccessibleCameraAndUsbNodes() {
        val host = Host(
            present = setOf(
                "/dev/video0", "/dev/video1", "/dev/video2x", "/dev/videoX", "/dev/bus/usb/001", "/dev/bus/usb/001/002", "/dev/bus/usb/001/003",
                "/dev/bus/usb/001/004x", "/dev/bus/usb/001/005", "/run/user/1000/pipewire-0",
            ),
            denied = setOf("/dev/video1", "/dev/bus/usb/001/003"),
        )
        val probed = probeHostCapabilities(host)
        assertEquals(listOf("/dev/video0"), probed.videoNodes)
        assertEquals(listOf("/dev/bus/usb/001/002", "/dev/bus/usb/001/005"), probed.usbNodes)
        assertTrue(probed.usable(HostCapability.VIDEO_DEVICE) && probed.usable(HostCapability.USB_DEVICE) && probed.usable(HostCapability.PIPEWIRE_SOCKET))
    }

    @Test
    fun nothingIsOfferedWhenNoDeviceOrSocketIsAccessible() {
        val probed = probeHostCapabilities(Host(present = setOf("/dev/video0", "/run/user/1000/pipewire-0"), denied = setOf("/dev/video0", "/run/user/1000/pipewire-0")))
        assertTrue(probed.videoNodes.isEmpty() && probed.usbNodes.isEmpty())
        assertFalse(probed.usable(HostCapability.VIDEO_DEVICE) || probed.usable(HostCapability.USB_DEVICE) || probed.usable(HostCapability.PIPEWIRE_SOCKET))
        val noRuntime = probeHostCapabilities(Host(present = setOf("/run/user/1000/pipewire-0"), runtime = null))
        assertFalse(noRuntime.usable(HostCapability.PIPEWIRE_SOCKET))
    }

    // ---- containers ----

    @Test
    fun aContainerWithoutDevicesNeedsNoDeviceEvidence() {
        val bare = report(HostCapability.VIDEO_DEVICE, HostCapability.USB_DEVICE, HostCapability.PIPEWIRE_SOCKET, HostCapability.DRI_RENDER_NODE)
        assertTrue(integratedDeviceProblems(bare, container()).isEmpty())
    }

    @Test
    fun aSelectedCameraAndUsbDeviceAreAcceptedOnlyWhileTheProbeStillSeesThem() {
        val spec = container(devices = listOf("/dev/video0", "/dev/bus/usb/001/002"))
        assertTrue(integratedDeviceProblems(report(video = listOf("/dev/video0"), usb = listOf("/dev/bus/usb/001/002")), spec).isEmpty())
        // Stale: the camera was unplugged and the USB device renumbered after the person chose them.
        val stale = integratedDeviceProblems(report(video = emptyList(), usb = listOf("/dev/bus/usb/001/009")), spec)
        assertEquals(listOf("Video device no longer accessible: /dev/video0", "USB device no longer accessible: /dev/bus/usb/001/002"), stale)
        // Unauthorized: a node that exists but the probe did not list (not openable for the service user) is the same refusal.
        assertEquals(1, integratedDeviceProblems(report(video = listOf("/dev/video0")), spec).size)
    }

    @Test
    fun lookAlikeNodesAreNeverPassedThroughAsCameraOrUsb() {
        val everything = report(video = listOf("/dev/video0x", "/dev/videofoo"), usb = listOf("/dev/bus/usb/1/2", "/dev/bus/usb"))
        for (path in listOf("/dev/videofoo", "/dev/video0x", "/dev/bus/usb/1/2", "/dev/bus/usb")) {
            val problems = integratedDeviceProblems(everything, container(devices = listOf(path)))
            assertEquals(path, listOf("Device is not an observed camera or USB node: $path"), problems)
        }
    }

    @Test
    fun soundAndGraphicsNeedTheirOwnEvidence() {
        assertEquals(listOf("PIPEWIRE_SOCKET: probe says PIPEWIRE_SOCKET"), integratedDeviceProblems(report(HostCapability.PIPEWIRE_SOCKET), container(audio = true)))
        assertTrue(integratedDeviceProblems(report(), container(audio = true)).isEmpty())
        assertEquals(listOf("DRI_RENDER_NODE: probe says DRI_RENDER_NODE"), integratedDeviceProblems(report(HostCapability.DRI_RENDER_NODE), container(gpu = IntegratedGpu.DRI)))
        assertEquals(2, integratedDeviceProblems(report(HostCapability.NVIDIA_CDI, HostCapability.NVIDIA_DEVICE_NODES), container(gpu = IntegratedGpu.NVIDIA_CDI)).size)
        // Selecting nothing attaches nothing: the create arguments carry no device unless the spec lists one.
        val args = integratedCreateArguments(container(), SessionFacts(1000, "/home/u", "/run/user/1000", "wayland-0")).first
        assertFalse("--device" in args || args.any { it.contains("pipewire") })
    }

    @Test
    fun validationOfAContainerSpecReportsAStaleDeviceWithoutProbingWhenNoneWasAsked() {
        val none = validateSpec("container", """{"name":"dev","image":"fedora:latest"}""") { error("a spec without devices needs no probe") }
        assertTrue(none.ok)
        val stale = validateSpec("container", """{"name":"dev","image":"fedora:latest","devices":["/dev/video0"]}""") { report() }
        assertFalse(stale.ok)
        assertEquals(listOf("Video device no longer accessible: /dev/video0"), stale.problems)
        val fine = validateSpec("container", """{"name":"dev","image":"fedora:latest","devices":["/dev/video0"]}""") { report(video = listOf("/dev/video0")) }
        assertTrue(fine.ok)
    }

    // ---- virtual machines ----

    @Test
    fun playbackAloneUsesAnOutputOnlyCodecAndAMicrophoneIsOptIn() {
        val playback = parse(renderDomainXml(vm(pipewire = "/run/user/1000")))
        assertEquals("output", playback.text("/domain/devices/sound/codec/@type"))
        val recording = parse(renderDomainXml(vm(pipewire = "/run/user/1000", microphone = true)))
        assertEquals("duplex", recording.text("/domain/devices/sound/codec/@type"))
        assertEquals("pipewire", recording.text("/domain/devices/audio/@type"))
        // SPICE sound on the system connection is playback too.
        val spice = parse(renderDomainXml(vm(connection = LibvirtConnection.SYSTEM, spiceAudio = true)))
        assertEquals("output", spice.text("/domain/devices/sound/codec/@type"))
        // A guest with no sound asked for has no sound device and no codec.
        assertEquals(0, parse(renderDomainXml(vm())).count("/domain/devices/sound"))
    }

    @Test
    fun aMicrophoneNeedsSoundAnX86GuestAndItsRoute() {
        // No sound at all, and an architecture without the HDA duplex codec, are refused.
        assertThrows(IllegalArgumentException::class.java) { vm(microphone = true) }
        assertThrows(IllegalArgumentException::class.java) { vm(arch = GuestArch.AARCH64, pipewire = "/run/user/1000", microphone = true) }
        assertThrows(IllegalArgumentException::class.java) { vm(arch = GuestArch.AARCH64, spiceAudio = true, microphone = true) }
        val spec = vm(pipewire = "/run/user/1000", microphone = true)
        assertTrue(HostCapability.PIPEWIRE_SOCKET in requiredHostCapabilities(spec))
        assertFalse(HostCapability.PIPEWIRE_SOCKET in requiredHostCapabilities(vm(pipewire = "/run/user/1000")))
    }

    @Test
    fun aSpiceMicrophoneIsADuplexCodecOnSpiceAudioForSessionAndSystemVms() {
        for (connection in LibvirtConnection.entries) {
            val spec = vm(connection = connection, spiceAudio = true, microphone = true)
            val doc = parse(renderDomainXml(spec))
            assertEquals(connection.name, "spice", doc.text("/domain/devices/audio/@type"))
            assertEquals(connection.name, "duplex", doc.text("/domain/devices/sound/codec/@type"))
            // The same audio id ties the sound device to the SPICE audio backend the record channel rides on.
            assertEquals(doc.text("/domain/devices/audio/@id"), doc.text("/domain/devices/sound/audio/@id"))
            // It needs the SPICE display, not the PipeWire socket.
            val needs = requiredHostCapabilities(spec)
            assertTrue(HostCapability.SPICE in needs)
            assertFalse(HostCapability.PIPEWIRE_SOCKET in needs)
        }
        // Without the selection, SPICE sound stays playback only.
        assertEquals("output", parse(renderDomainXml(vm(connection = LibvirtConnection.SYSTEM, spiceAudio = true))).text("/domain/devices/sound/codec/@type"))
        // SPICE sound needs a SPICE display, so a microphone over it does too.
        assertThrows(IllegalArgumentException::class.java) { vm(spiceAudio = true, microphone = true, display = VmDisplay.VNC) }
        assertThrows(IllegalArgumentException::class.java) { vm(spiceAudio = true, microphone = true, display = VmDisplay.NONE) }
    }

    // ---- cameras in a VM: the observed video node, mapped to its USB device ----

    private val sys = "/sys/devices/pci0000:00/0000:00:14.0/usb1/1-2"
    private val usbCameraHost = Host(
        present = setOf(
            "/dev/video0", "/dev/video1", "/dev/video2", "/dev/bus/usb/001", "/dev/bus/usb/001/002", "/dev/bus/usb/001/003",
            "$sys/1-2:1.0", "$sys/1-2:1.1", "$sys/1-2:1.2", "$sys/1-2:1.3",
        ),
        denied = setOf("/dev/bus/usb/001/003"),
        links = mapOf(
            "/sys/class/video4linux/video0/device" to "$sys/1-2:1.0",
            // video1 is a platform camera with no USB ancestor; video2 sits on a USB device the service may not open.
            "/sys/class/video4linux/video1/device" to "/sys/devices/platform/ipu6/video",
            "/sys/class/video4linux/video2/device" to "/sys/devices/pci0000:00/0000:00:14.0/usb1/1-3/1-3:1.0",
        ),
        text = mapOf(
            "$sys/busnum" to "1\n", "$sys/devnum" to "2\n", "$sys/product" to "Desk Cam\n",
            "$sys/1-2:1.0/bInterfaceClass" to "0e\n", "$sys/1-2:1.1/bInterfaceClass" to "0e\n",
            "$sys/1-2:1.2/bInterfaceClass" to "01\n", "$sys/1-2:1.3/bInterfaceClass" to "01\n",
            "/sys/devices/pci0000:00/0000:00:14.0/usb1/1-3/busnum" to "1\n", "/sys/devices/pci0000:00/0000:00:14.0/usb1/1-3/devnum" to "3\n",
        ),
    )

    @Test
    fun theProbeMapsEachVideoNodeToItsUsbDeviceOrSaysWhyNot() {
        val probed = probeHostCapabilities(usbCameraHost)
        // video2 is listed as a node only if the service can open it; the fake host lists all three as present.
        val byNode = probed.cameras.associateBy { it.videoNode }
        val usb = byNode.getValue("/dev/video0")
        assertEquals("/dev/bus/usb/001/002", usb.usbNode)
        assertEquals("Desk Cam", usb.product)
        // The audio function of the same device is disclosed once, and the video interfaces are not called "other".
        assertEquals(listOf("audio, such as a microphone"), usb.alsoCarries)
        val builtIn = byNode.getValue("/dev/video1")
        assertEquals(null, builtIn.usbNode)
        assertTrue(builtIn.reason!!.contains("not a USB camera"))
        val denied = byNode.getValue("/dev/video2")
        assertEquals(null, denied.usbNode)
        assertTrue(denied.reason!!.contains("/dev/bus/usb/001/003"))
        // A host that cannot resolve sysfs links gives no route; it never guesses one.
        val blind = probeHostCapabilities(Host(present = usbCameraHost.present, denied = usbCameraHost.denied))
        assertTrue(blind.cameras.all { it.usbNode == null && it.reason != null })
    }

    @Test
    fun aChosenCameraBecomesExactlyItsUsbHostdevAndIsDisclosed() {
        val spec = vm(cameras = listOf(camera))
        val doc = parse(renderDomainXml(spec))
        assertEquals(1, doc.count("/domain/devices/hostdev[@mode='subsystem'][@type='usb']"))
        assertEquals("1", doc.text("/domain/devices/hostdev/source/address/@bus"))
        assertEquals("2", doc.text("/domain/devices/hostdev/source/address/@device"))
        assertTrue(requiredHostCapabilities(spec).containsAll(listOf(HostCapability.USB_DEVICE, HostCapability.VIDEO_DEVICE)))
        val notes = deviceNotes(spec, report(video = listOf("/dev/video0"), usb = listOf("/dev/bus/usb/001/002"), cameras = listOf(cameraRoute))).single()
        assertTrue(notes, notes.contains("whole USB device /dev/bus/usb/001/002") && notes.contains("audio, such as a microphone") && notes.contains("Desk Cam"))
        // Nothing chosen, nothing attached.
        assertEquals(0, parse(renderDomainXml(vm())).count("/domain/devices/hostdev"))
        // One device is never attached twice, and a camera counts against the USB limit.
        assertThrows(IllegalArgumentException::class.java) { vm(cameras = listOf(camera), usb = listOf(camera.usbNode)) }
        assertThrows(IllegalArgumentException::class.java) { VmUsbCamera("/dev/videoX", "/dev/bus/usb/001/002") }
        assertThrows(IllegalArgumentException::class.java) { vm(arch = GuestArch.S390X, display = VmDisplay.NONE, cameras = listOf(camera)) }
    }

    @Test
    fun aCameraIsRevalidatedAgainstAFreshProbe() {
        val spec = vm(cameras = listOf(camera))
        val usb = listOf("/dev/bus/usb/001/002")
        assertTrue(unmetHostRequirements(spec, report(video = listOf("/dev/video0"), usb = usb, cameras = listOf(cameraRoute))).isEmpty())
        // Unplugged, or the node vanished.
        assertTrue(unmetHostRequirements(spec, report(usb = usb)).single().startsWith("Camera is no longer accessible"))
        // Replugged on another bus position: the node now maps to a different device, so it is refused, not re-pointed.
        val moved = cameraRoute.copy(usbNode = "/dev/bus/usb/001/007")
        val changed = unmetHostRequirements(spec, report(video = listOf("/dev/video0"), usb = usb + "/dev/bus/usb/001/007", cameras = listOf(moved))).single()
        assertTrue(changed, changed.contains("/dev/bus/usb/001/007") && changed.contains("choose it again"))
        // Not USB any more (or never): no route, and the probe's reason is the answer.
        val builtIn = CameraRoute("/dev/video0", reason = "/dev/video0 is not a USB camera (built-in, PCI or virtual), and a virtual machine can be given a USB device only.")
        assertTrue(unmetHostRequirements(spec, report(video = listOf("/dev/video0"), usb = usb, cameras = listOf(builtIn))).single().contains("not a USB camera"))
        // The USB device left the openable list.
        assertTrue(unmetHostRequirements(spec, report(video = listOf("/dev/video0"), usb = emptyList(), cameras = listOf(cameraRoute))).any { it.contains("lets the service use") })
        // No camera selected asks for no camera evidence.
        assertTrue(unmetHostRequirements(vm(), report(HostCapability.VIDEO_DEVICE)).isEmpty())
    }

    @Test
    fun aSelectedUsbDeviceBecomesOneHostdevAddressedByBusAndDevice() {
        val doc = parse(renderDomainXml(vm(usb = listOf("/dev/bus/usb/001/012", "/dev/bus/usb/003/004"))))
        assertEquals(2, doc.count("/domain/devices/hostdev[@mode='subsystem'][@type='usb']"))
        assertEquals("1", doc.text("/domain/devices/hostdev[1]/source/address/@bus"))
        assertEquals("12", doc.text("/domain/devices/hostdev[1]/source/address/@device"))
        assertEquals("3", doc.text("/domain/devices/hostdev[2]/source/address/@bus"))
        assertEquals(0, parse(renderDomainXml(vm())).count("/domain/devices/hostdev"))
    }

    @Test
    fun usbSelectionIsValidatedAsExactDistinctNodes() {
        for (bad in listOf("/dev/bus/usb/1/2", "/dev/bus/usb/001/002/003", "/dev/sda", "/dev/bus/usb/001/00a", "usb")) {
            assertThrows(bad, IllegalArgumentException::class.java) { vm(usb = listOf(bad)) }
        }
        assertThrows(IllegalArgumentException::class.java) { vm(usb = listOf("/dev/bus/usb/001/002", "/dev/bus/usb/001/002")) }
        assertThrows(IllegalArgumentException::class.java) { vm(usb = (1..9).map { "/dev/bus/usb/001/00$it" }) }
        // An IBM Z guest has no USB bus; with graphics off, the USB device is the only thing wrong.
        assertThrows(IllegalArgumentException::class.java) { vm(arch = GuestArch.S390X, display = VmDisplay.NONE, usb = listOf("/dev/bus/usb/001/002")) }
        assertEquals(0, parse(renderDomainXml(vm(arch = GuestArch.S390X, display = VmDisplay.NONE))).count("/domain/devices/hostdev"))
    }

    @Test
    fun aStaleOrUnauthorizedUsbNodeIsRefusedAgainstAFreshProbe() {
        val spec = vm(usb = listOf("/dev/bus/usb/001/002"))
        assertTrue(HostCapability.USB_DEVICE in requiredHostCapabilities(spec))
        assertTrue(unmetHostRequirements(spec, report(usb = listOf("/dev/bus/usb/001/002"))).isEmpty())
        val stale = unmetHostRequirements(spec, report(usb = listOf("/dev/bus/usb/001/003")))
        assertEquals(1, stale.size)
        assertTrue(stale.single().contains("/dev/bus/usb/001/002"))
        val none = unmetHostRequirements(spec, report(HostCapability.USB_DEVICE))
        assertTrue(none.any { it.startsWith("USB_DEVICE:") })
        // No USB selected means no USB evidence is asked for.
        assertTrue(unmetHostRequirements(vm(), report(HostCapability.USB_DEVICE)).isEmpty())
    }

    @Test
    fun libvirtMustOfferUsbHostDevicesWhenItAnswered() {
        fun guest(subsystems: List<String>, known: Boolean) = GuestArchCapability(
            arch = "x86_64", emulator = "/usr/bin/qemu-system-x86_64", machines = listOf("q35"), defaultMachine = "q35", kvm = true, tcg = true,
            firmwareAutoselect = true, hostdevSubsystems = subsystems, domainCapabilitiesKnown = known,
        )
        fun answer(g: GuestArchCapability) = LibvirtCapabilityReport(LibvirtConnection.SESSION, "x86_64", 12_000_000L, listOf(g))
        val spec = vm(usb = listOf("/dev/bus/usb/001/002"))
        assertTrue(unmetGuestRequirements(spec, answer(guest(listOf("usb", "pci"), true))).isEmpty())
        assertTrue(unmetGuestRequirements(spec, answer(guest(listOf("pci"), true))).single().contains("USB host devices"))
        // An unanswered domain-capabilities query says nothing, so it neither blocks nor claims support.
        assertTrue(unmetGuestRequirements(spec, answer(guest(emptyList(), false))).isEmpty())
        assertTrue(unmetGuestRequirements(vm(), answer(guest(listOf("pci"), true))).isEmpty())
    }
}
