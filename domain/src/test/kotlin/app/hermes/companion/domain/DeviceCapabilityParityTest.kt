package app.hermes.companion.domain

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Keeps the phone-control capability list from drifting between Hands' tool catalog, the host plugin's allowlist
 * and Companion's lane list ([DeviceLanePolicy.CAPABILITIES], the single list Companion registers with the host).
 *
 * Drift here is silent in production: a missing entry just means the agent never sees that tool.
 */
class DeviceCapabilityParityTest {
    private val root: File = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
        .first { File(it, "hands-mcp/tool_catalog.json").isFile }

    private val action = Regex("\"(device\\.[a-z0-9_.]+)\"")

    private fun catalogActions(): Set<String> {
        // Each tool has `"action": "device.x"`; excluded host tools carry none.
        val text = File(root, "hands-mcp/tool_catalog.json").readText()
        return Regex("\"action\"\\s*:\\s*\"(device\\.[a-z0-9_.]+)\"").findAll(text).map { it.groupValues[1] }.toSet()
    }

    private fun pluginAllowlist(): Set<String> {
        val text = File(root, "hermes-plugin/broker.py").readText()
        val start = text.indexOf("ALLOWLIST = frozenset(")
        val end = text.indexOf("\n    }\n)", start)
        assertTrue("could not find ALLOWLIST in broker.py", start >= 0 && end > start)
        return action.findAll(text.substring(start, end)).map { it.groupValues[1] }.toSet()
    }

    @Test fun `lane list has no duplicates`() {
        val dupes = DeviceLanePolicy.CAPABILITIES.groupBy { it }.filterValues { it.size > 1 }.keys
        assertTrue("duplicate capabilities: $dupes", dupes.isEmpty())
    }

    @Test fun `every Hands catalog action reaches the host through the lane`() {
        val missing = catalogActions() - DeviceLanePolicy.CAPABILITIES.toSet() - CATALOG_NOT_ON_LANE
        assertTrue("catalog actions missing from DeviceLanePolicy.CAPABILITIES: ${missing.sorted()}", missing.isEmpty())
    }

    @Test fun `every host plugin allowlisted action is registered by Companion`() {
        val missing = pluginAllowlist() - DeviceLanePolicy.CAPABILITIES.toSet()
        assertTrue("plugin ALLOWLIST actions Companion never registers: ${missing.sorted()}", missing.isEmpty())
    }

    @Test fun `Companion registers nothing Hands does not offer`() {
        val unknown = DeviceLanePolicy.CAPABILITIES.toSet() - catalogActions() - COMPANION_ONLY
        assertTrue("lane actions not in the Hands catalog: ${unknown.sorted()}", unknown.isEmpty())
    }

    @Test fun `documented exceptions stay real`() {
        // An exception that no longer applies should be deleted, not left to hide a future gap.
        assertTrue(CATALOG_NOT_ON_LANE.all { it in catalogActions() })
        assertTrue(CATALOG_NOT_ON_LANE.none { it in DeviceLanePolicy.CAPABILITIES })
        assertTrue(COMPANION_ONLY.all { it in DeviceLanePolicy.CAPABILITIES })
        assertTrue(COMPANION_ONLY.none { it in catalogActions() })
    }

    @Test fun `filterCapabilities keeps only registered actions`() {
        assertEquals(listOf("device.audio.route"), DeviceLanePolicy.filterCapabilities(listOf("device.audio.route", "device.root")))
    }

    private companion object {
        /** In the Hands catalog, but the host plugin does not allow them: Companion drives these over the Hands link itself. */
        val CATALOG_NOT_ON_LANE = setOf("device.notifications.ack", "device.notifications.clear", "device.notifications.list")

        /** Registered by Companion, answered without a Hands catalog tool of their own. */
        val COMPANION_ONLY = setOf("device.noop", "device.arm.renew", "device.notifications")
    }
}
