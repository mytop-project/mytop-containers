package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.ResourceBackgroundPolicy
import dev.droidtop.shared.containers.engine.ResourcePolicyError
import dev.droidtop.shared.containers.engine.ResourcePolicyMode
import dev.droidtop.shared.containers.engine.ResourcePolicyReason
import dev.droidtop.shared.containers.engine.ResourcePolicyReply
import dev.droidtop.shared.containers.engine.ResourcePolicyScenario
import dev.droidtop.shared.containers.engine.ResourcePressure
import dev.droidtop.shared.containers.engine.ResourceRecommendation
import dev.droidtop.shared.containers.engine.ResourceVisibility
import dev.droidtop.shared.containers.engine.ResourceWorkloadKind
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ResourcePolicyTest {
    private val background = ResourcePolicyScenario(
        ResourceWorkloadKind.CONTAINER,
        ResourceVisibility.HIDDEN,
        ResourceBackgroundPolicy.MANAGED,
        ResourcePressure.CRITICAL,
        ResourcePressure.CRITICAL,
    )

    @Test fun cpuAndMemoryPressureRemainSeparate() {
        assertEquals(
            listOf(ResourceRecommendation.LOWER_RELATIVE_CPU_WEIGHT),
            previewResourcePolicy(background.copy(memoryPressure = ResourcePressure.NORMAL)).recommendations,
        )
        assertEquals(
            listOf(ResourceRecommendation.REQUEST_COOPERATIVE_MEMORY_TRIM),
            previewResourcePolicy(background.copy(cpuPressure = ResourcePressure.NORMAL)).recommendations,
        )
        assertEquals(2, previewResourcePolicy(background).recommendations.size)
    }

    @Test fun unknownPressureIsNotNormalOrCritical() {
        val reply = previewResourcePolicy(background.copy(cpuPressure = ResourcePressure.UNKNOWN, memoryPressure = ResourcePressure.NORMAL))
        assertTrue(reply.recommendations.isEmpty())
        assertEquals(ResourcePolicyReason.PRESSURE_UNKNOWN, reply.reason)
        assertEquals(
            listOf(ResourceRecommendation.REQUEST_COOPERATIVE_MEMORY_TRIM),
            previewResourcePolicy(background.copy(cpuPressure = ResourcePressure.UNKNOWN)).recommendations,
        )
    }

    @Test fun systemServicesNeedSeparateAuthorityEvenWhenManagedAndHidden() {
        val reply = previewResourcePolicy(background.copy(kind = ResourceWorkloadKind.SYSTEM_SERVICE))
        assertTrue(reply.recommendations.isEmpty())
        assertEquals(ResourcePolicyReason.SEPARATE_SERVICE_AUTHORITY_REQUIRED, reply.reason)
    }

    @Test fun allScenarioCombinationsStayAdvisoryAndOnlyRecommendForOptedInHiddenNonServices() {
        for (kind in ResourceWorkloadKind.entries) {
            for (visibility in ResourceVisibility.entries) {
                for (policy in ResourceBackgroundPolicy.entries) {
                    for (cpu in ResourcePressure.entries) {
                        for (memory in ResourcePressure.entries) {
                            val input = ResourcePolicyScenario(kind, visibility, policy, cpu, memory)
                            val reply = previewResourcePolicy(input)
                            assertEquals(input, reply.scenario)
                            assertEquals(ResourcePolicyMode.PREVIEW_ONLY, reply.mode)
                            val eligible = kind != ResourceWorkloadKind.SYSTEM_SERVICE &&
                                visibility == ResourceVisibility.HIDDEN && policy == ResourceBackgroundPolicy.MANAGED
                            if (!eligible) {
                                assertTrue(input.toString(), reply.recommendations.isEmpty())
                            } else {
                                assertEquals(
                                    cpu in listOf(ResourcePressure.ELEVATED, ResourcePressure.CRITICAL),
                                    ResourceRecommendation.LOWER_RELATIVE_CPU_WEIGHT in reply.recommendations,
                                )
                                assertEquals(
                                    memory in listOf(ResourcePressure.ELEVATED, ResourcePressure.CRITICAL),
                                    ResourceRecommendation.REQUEST_COOPERATIVE_MEMORY_TRIM in reply.recommendations,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    @Test fun malformedCommandsCannotSmuggleAnExecutionIdentityOrOtherOperation() {
        val invalid = listOf(
            "resource-policy-preview",
            "resource-policy-preview CONTAINER HIDDEN MANAGED CRITICAL NORMAL /sys/fs/cgroup",
            "resource-policy-preview CONTAINER HIDDEN MANAGED CRITICAL NORMAL;stop",
            "resource-policy-preview SYSTEM_SERVICE HIDDEN MANAGED CRITICAL -1",
            "resource-policy-preview CONTAINER HIDDEN MANAGED CRITICAL normal",
            "resource-policy-preview CONTAINER  HIDDEN MANAGED CRITICAL NORMAL",
            "resource-policy-preview CONTAINER HIDDEN MANAGED CRITICAL NORMAL\nstop",
        )
        for (command in invalid) {
            assertNull(command, parseResourcePolicyScenario(command))
            assertEquals(ResourcePolicyReply.Invalid(ResourcePolicyError.INVALID_SCENARIO), resourcePolicyCommand(command))
        }
    }

    @Test fun replyUsesSeparateVersionCompatibleShapeAndRoundTrips() {
        val command = "resource-policy-preview CONTAINER HIDDEN MANAGED CRITICAL CRITICAL"
        assertEquals(background, parseResourcePolicyScenario(command))
        val expected = previewResourcePolicy(background)
        val wire = Json { encodeDefaults = true }
        val body = wire.encodeToString(ResourcePolicyReply.serializer(), resourcePolicyCommand(command))
        assertTrue(body.contains("\"type\":\"preview\""))
        assertTrue(body.contains("\"mode\":\"PREVIEW_ONLY\""))
        assertEquals(expected, wire.decodeFromString(ResourcePolicyReply.serializer(), body))
    }
}
