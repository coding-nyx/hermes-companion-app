package app.hermes.companion

import app.hermes.companion.data.remote.HostClientPool
import app.hermes.companion.model.UpdateProbeItem.Result
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Local fixtures only: nothing here talks to a real host. */
class UpdateProbeTest {
    private val session = ProbeSession("sess 1/x", "ash")

    @Test fun theChecksAreReadOnlyAndNamedInPlainWords() {
        val plan = UpdateProbe.plan(session)
        assertEquals(listOf("Host status", "Editing chats", "Voice settings", "Schedules", "Companion add-on"), plan.map { it.label })
        assertTrue(plan.none { it.label.contains("api", ignoreCase = true) })
        assertEquals("/api/sessions/sess%201%2Fx/mutation-snapshot?profile=ash", plan[1].path)
    }

    @Test fun withNoChatOpenTheChatAndVoiceChecksAreSkippedWithAReason() {
        val plan = UpdateProbe.plan(null)
        assertEquals("No chat is open to try.", plan[1].skipReason)
        assertEquals("No agent is selected to try.", plan[2].skipReason)
        assertEquals(Result.SKIPPED, UpdateProbe.item(plan[1], 0).result)
        assertEquals("No chat is open to try.", UpdateProbe.item(plan[1], 0).detail)
    }

    @Test fun aSuccessfulReadIsOk() {
        UpdateProbe.plan(session).forEach { assertEquals(Result.OK, UpdateProbe.item(it, 200).result) }
    }

    @Test fun aMissingOptionalRouteIsSkippedButAMissingRequiredOneIsFailed() {
        val plan = UpdateProbe.plan(session).associateBy { it.id }
        assertEquals(Result.SKIPPED, UpdateProbe.item(plan.getValue("addon"), 404).result)
        assertEquals(Result.SKIPPED, UpdateProbe.item(plan.getValue("voice"), 405).result)
        val schedules = UpdateProbe.item(plan.getValue("schedules"), 404)
        assertEquals(Result.FAILED, schedules.result)
        assertEquals("This version of Hermes doesn't offer it.", schedules.detail)
        assertEquals(Result.FAILED, UpdateProbe.item(plan.getValue("status"), 404).result)
    }

    @Test fun authAndServerAndNetworkProblemsAreFailedInPlainWords() {
        val status = UpdateProbe.plan(session).first()
        assertEquals("This sign-in isn't allowed to use it.", UpdateProbe.item(status, 403).detail)
        assertEquals("Couldn't reach the host.", UpdateProbe.item(status, -1).detail)
        assertEquals("Hermes answered with an error (500).", UpdateProbe.item(status, 500).detail)
        assertEquals(Result.FAILED, UpdateProbe.item(status, 401).result)
    }

    // ---- the real adapter against a local fake host ----

    private fun withHost(routes: Map<String, Int>, block: suspend (DashboardUpdateRemote, String, List<String>) -> Unit) = runBlocking {
        val seen = mutableListOf<String>()
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    seen += "${request.method} ${request.path}"
                    val key = routes.keys.firstOrNull { request.path.orEmpty().startsWith(it) }
                    return MockResponse().setResponseCode(routes[key] ?: 404).setBody("{}")
                }
            }
            block(DashboardUpdateRemote(HostClientPool()), server.url("/").toString().trimEnd('/'), seen)
        }
    }

    @Test fun aHealthyHostPassesEveryCheckUsingOnlyGets() = withHost(mapOf(
        "/api/status" to 200, "/api/sessions/" to 200, "/api/audio/settings" to 200, "/api/cron/jobs" to 200, "/companion/health" to 200,
    )) { remote, origin, seen ->
        val report = remote.probe(origin, session)
        assertTrue(report.works)
        // The fake host's voice answer is not the real settings shape, which an old host does too: that one is skipped, not failed.
        assertEquals(Result.SKIPPED, report.items.single { it.id == "voice" }.result)
        assertEquals(listOf(Result.OK), report.items.filter { it.id != "voice" }.map { it.result }.distinct())
        assertTrue("only reads were made: $seen", seen.all { it.startsWith("GET ") })
    }

    @Test fun aHostMissingAnOptionalAddOnStillWorksAndSaysItWasSkipped() = withHost(mapOf(
        "/api/status" to 200, "/api/sessions/" to 200, "/api/audio/settings" to 200, "/api/cron/jobs" to 200,
    )) { remote, origin, _ ->
        val report = remote.probe(origin, session)
        assertTrue(report.works)
        assertEquals(Result.SKIPPED, report.items.last().result)
    }

    @Test fun anAnswerThatCannotBeReadIsReportedForThatCheckAloneAndTheRestStillRun() {
        val unreadable = UpdateProbe.item(UpdateProbe.plan(session).first(), UpdateProbe.UNREADABLE)
        assertEquals(Result.FAILED, unreadable.result)
        assertEquals("Hermes sent an answer Companion couldn't read.", unreadable.detail)
    }

    @Test fun aHostThatDroppedARouteIsReportedByName() = withHost(mapOf("/api/status" to 200, "/api/sessions/" to 200, "/api/audio/settings" to 200)) { remote, origin, _ ->
        val report = remote.probe(origin, session)
        assertFalse(report.works)
        assertEquals(listOf("Schedules"), report.failed.map { it.label })
    }

    @Test fun anUnreachableHostFailsEveryRequiredCheckWithoutThrowing() = runBlocking {
        val origin = MockWebServer().use { server -> server.start(); server.url("/").toString().trimEnd('/') }
        val report = DashboardUpdateRemote(HostClientPool()).probe(origin, null)
        assertFalse(report.works)
        assertTrue(report.failed.map { it.label }.containsAll(listOf("Host status", "Schedules")))
        assertEquals("Couldn't reach the host.", report.failed.first().detail)
    }
}
