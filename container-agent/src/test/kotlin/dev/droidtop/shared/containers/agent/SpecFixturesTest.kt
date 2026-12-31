package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.GuestArch
import dev.droidtop.shared.containers.engine.HomeSharing
import dev.droidtop.shared.containers.engine.ImagePull
import dev.droidtop.shared.containers.engine.IntegratedGpu
import dev.droidtop.shared.containers.engine.IntegratedNetwork
import dev.droidtop.shared.containers.engine.IntegratedSpec
import dev.droidtop.shared.containers.engine.VmAcceleration
import dev.droidtop.shared.containers.engine.VmBus
import dev.droidtop.shared.containers.engine.VmDisk
import dev.droidtop.shared.containers.engine.VmDiskFormat
import dev.droidtop.shared.containers.engine.VmDisplay
import dev.droidtop.shared.containers.engine.VmFirmware
import dev.droidtop.shared.containers.engine.VmGuest
import dev.droidtop.shared.containers.engine.VmNetwork
import dev.droidtop.shared.containers.engine.VmSpec
import dev.droidtop.shared.containers.engine.VmVideo
import java.io.File
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The Settings forms (lavender-containers) build these exact specs; the Qt test `tst_views` compares what each form sends
 * with this file. Decoding them here with the real classes is what proves the daemon accepts every choice the forms offer:
 * a spelling the daemon does not know (as `x86_64` was for `GuestArch`) fails here, with strict decoding and the classes' own rules.
 *
 * Enum-valued fields the forms send, with the Kotlin enum each is read as:
 *   VM:        guest -> VmGuest, arch -> GuestArch, acceleration -> VmAcceleration, firmware -> VmFirmware, display -> VmDisplay,
 *              network -> VmNetwork, video -> VmVideo, disks[].format -> VmDiskFormat, disks[].bus -> VmBus
 *   Container: pull -> ImagePull, home -> HomeSharing, gpu -> IntegratedGpu, network -> IntegratedNetwork
 */
class SpecFixturesTest {
    private val strict = Json
    private val root: JsonObject by lazy {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null && !File(dir, "lavender-containers/tests/spec-fixtures.json").isFile) dir = dir.parentFile
        checkNotNull(dir) { "lavender-containers/tests/spec-fixtures.json was not found above ${System.getProperty("user.dir")}" }
        strict.parseToJsonElement(File(dir, "lavender-containers/tests/spec-fixtures.json").readText()).jsonObject
    }
    private val vmSpecs: Map<String, VmSpec> by lazy {
        root.getValue("vm").jsonObject.mapValues { (name, element) ->
            try {
                strict.decodeFromString(VmSpec.serializer(), element.toString())
            } catch (error: Exception) {
                throw AssertionError("VM fixture $name is not a spec the daemon accepts: ${error.message}", error)
            }
        }
    }
    private val containerSpecs: Map<String, IntegratedSpec> by lazy {
        root.getValue("container").jsonObject.mapValues { (name, element) ->
            try {
                strict.decodeFromString(IntegratedSpec.serializer(), element.toString())
            } catch (error: Exception) {
                throw AssertionError("Container fixture $name is not a spec the daemon accepts: ${error.message}", error)
            }
        }
    }

    @Test
    fun everyVmSpecTheFormBuildsIsDecodedByTheRealVmSpec() {
        assertTrue(vmSpecs.size >= 14)
        vmSpecs.values.forEach { assertTrue(it.name.isNotEmpty()) }
    }

    @Test
    fun everyContainerSpecTheFormBuildsIsDecodedByTheRealIntegratedSpec() {
        assertTrue(containerSpecs.size >= 4)
    }

    @Test
    fun theFormsOfferEveryValueOfTheEnumsTheyDrive() {
        val vms = vmSpecs.values
        assertEquals(GuestArch.entries.toSet(), vms.map { it.arch }.toSet())
        assertEquals(VmGuest.entries.toSet(), vms.map { it.guest }.toSet())
        assertEquals(VmAcceleration.entries.toSet(), vms.map { it.acceleration }.toSet())
        assertEquals(VmFirmware.entries.toSet(), vms.map { it.firmware }.toSet())
        assertEquals(VmDisplay.entries.toSet(), vms.map { it.display }.toSet())
        assertEquals(VmNetwork.entries.toSet(), vms.map { it.network }.toSet())
        // The planner's VMs: whole-home access, which the manual form does not offer, decoded by the real VmSpec too.
        val planned = root.getValue("vmPlan").jsonObject.mapValues { (_, element) -> strict.decodeFromString(VmSpec.serializer(), element.toString()) }
        assertEquals(
            setOf(dev.droidtop.shared.containers.engine.VmHomeAccess.READ_ONLY, dev.droidtop.shared.containers.engine.VmHomeAccess.READ_WRITE),
            planned.values.map { it.home }.toSet(),
        )
        assertTrue(planned.values.none { it.shares.isNotEmpty() })
        assertEquals(setOf(VmVideo.VIRTIO, VmVideo.QXL), vms.map { it.video }.toSet())
        val disks: List<VmDisk> = vms.flatMap { it.disks }
        assertEquals(setOf(VmBus.VIRTIO, VmBus.SATA, VmBus.USB), disks.map { it.bus }.toSet())
        assertEquals(setOf(VmDiskFormat.QCOW2), disks.map { it.format }.toSet())
        val containers = containerSpecs.values
        assertEquals(ImagePull.entries.toSet(), containers.map { it.pull }.toSet())
        assertEquals(HomeSharing.entries.toSet(), containers.map { it.home }.toSet())
        assertEquals(IntegratedGpu.entries.toSet(), containers.map { it.gpu }.toSet())
        assertEquals(IntegratedNetwork.entries.toSet(), containers.map { it.network }.toSet())
    }

    @Test
    fun theDeviceSpecsThePlannerBuildsAreDecodedByTheRealClasses() {
        val planned = root.getValue("vmPlan").jsonObject.mapValues { (_, element) -> strict.decodeFromString(VmSpec.serializer(), element.toString()) }
        val recording = planned.getValue("linux-home-read-only-microphone-usb")
        assertTrue(recording.microphone && recording.pipewireRuntimeDir != null)
        assertEquals(listOf("/dev/bus/usb/001/002"), recording.usbDevices)
        // The system connection's microphone is SPICE sound with the duplex codec, and a camera is its mapped USB device.
        val system = planned.getValue("linux-system-spice-microphone")
        assertTrue(system.microphone && system.spiceAudio && system.pipewireRuntimeDir == null)
        assertEquals(dev.droidtop.shared.containers.engine.LibvirtConnection.SYSTEM, system.connection)
        assertEquals(
            listOf(dev.droidtop.shared.containers.engine.VmUsbCamera("/dev/video0", "/dev/bus/usb/001/005")),
            planned.getValue("linux-usb-camera").cameras,
        )
        assertEquals(VmVideo.VIRTIO_3D, planned.getValue("linux-home-read-only-gpu").video)
        val container = root.getValue("containerPlan").jsonObject.getValue("camera-usb-microphone-gpu")
        val spec = strict.decodeFromString(IntegratedSpec.serializer(), container.toString())
        assertEquals(listOf("/dev/video0", "/dev/bus/usb/001/002"), spec.devices)
        assertTrue(spec.audio)
        assertEquals(IntegratedGpu.DRI, spec.gpu)
    }

    @Test
    fun theLibvirtSpellingOfAnArchitectureIsNotAnEnumNameAndIsRefused() {
        // The regression this file exists for: the form once sent libvirt's name for the architecture.
        val base = root.getValue("vm").jsonObject.getValue("linux-x86_64-kvm-uefi-spice-user").jsonObject
        for (arch in GuestArch.entries) {
            assertEquals(arch.name, arch.name.uppercase())
            val wrong = base.toString().replace("\"arch\":\"X86_64\"", "\"arch\":\"${arch.libvirtName}\"")
            try {
                strict.decodeFromString(VmSpec.serializer(), wrong)
                fail("${arch.libvirtName} must not decode as a GuestArch name")
            } catch (_: SerializationException) {
                // Expected: GuestArch does not contain an element with that name.
            }
        }
    }

    @Test
    fun everyFieldTheFormsSendIsKnownToTheClassesStrictDecodingRejectsExtras() {
        val base = root.getValue("vm").jsonObject.getValue("linux-x86_64-kvm-uefi-spice-user").jsonObject
        val extra = base.toString().replaceFirst("{", "{\"colour\":\"lavender\",")
        try {
            strict.decodeFromString(VmSpec.serializer(), extra)
            fail("an unknown field must be refused")
        } catch (_: SerializationException) {
        }
        assertTrue(base.getValue("arch").jsonPrimitive.content == "X86_64")
    }
}
