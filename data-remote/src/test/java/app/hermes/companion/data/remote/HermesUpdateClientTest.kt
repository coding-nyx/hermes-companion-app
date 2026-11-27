package app.hermes.companion.data.remote

import app.hermes.companion.model.HermesUpdateProgressResult
import app.hermes.companion.model.HermesUpdateStart
import app.hermes.companion.model.UpdateReceipt
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/** Local fixtures only: nothing here talks to a real host. */
class HermesUpdateClientTest {
    private fun <T> withHost(vararg responses: MockResponse, block: suspend (DashboardClient, String, MockWebServer) -> T): T = runBlocking {
        MockWebServer().use { server ->
            responses.forEach(server::enqueue)
            val origin = server.url("/").toString().trimEnd('/')
            block(DashboardClient().apply { bindOrigin(origin) }, origin, server)
        }
    }

    private fun ok(body: String) = MockResponse().setBody(body)

    // ---- check ----

    @Test fun aGitHostBehindIsParsedWithItsChanges() = withHost(ok("""
        {"install_method":"git","current_version":"0.22.5","behind":3,"update_available":true,"can_apply":true,
         "update_command":"hermes update","message":null,
         "commits":[{"sha":"abc","summary":"Fix cron drift","author":"Ana","at":"2026-11-26"},{"sha":"def","summary":"Docs"}]}
    """)) { api, origin, server ->
        val s = api.checkHermesUpdate(origin)
        assertEquals("0.22.5", s.currentVersion)
        assertTrue(s.updateAvailable); assertTrue(s.canApply)
        assertEquals(3, s.behind)
        assertEquals("git", s.installMethod)
        assertEquals("Fix cron drift", s.summary)
        assertEquals(listOf("Fix cron drift", "Docs"), s.commits.map { it.summary })
        assertFalse(s.couldNotCheck)
        assertEquals("", s.message)
        assertEquals("/api/hermes/update/check", server.takeRequest(200, TimeUnit.MILLISECONDS)?.path)
    }

    @Test fun forceAsksTheHostToBustItsCache() = withHost(ok("{}")) { api, origin, server ->
        api.checkHermesUpdate(origin, force = true)
        assertEquals("/api/hermes/update/check?force=true", server.takeRequest(200, TimeUnit.MILLISECONDS)?.path)
    }

    @Test fun aHostThatCouldNotRunItsCheckIsNotUpToDate() = withHost(ok("""{"install_method":"git","current_version":"0.22.5","behind":null,"update_available":false,"can_apply":true}""")) { api, origin, _ ->
        val s = api.checkHermesUpdate(origin)
        assertTrue(s.couldNotCheck)
        assertEquals(-1, s.behind)
        assertFalse(s.updateAvailable)
    }

    @Test fun anUnknownCountIsKeptAsMinusOne() = withHost(ok("""{"behind":-1,"update_available":true,"can_apply":true}""")) { api, origin, _ ->
        val s = api.checkHermesUpdate(origin)
        assertEquals(-1, s.behind); assertFalse(s.couldNotCheck)
    }

    @Test fun aContainerHostCarriesItsOwnGuidanceAndCommand() = withHost(ok("""
        {"install_method":"docker","current_version":"0.22.5","behind":null,"update_available":false,"can_apply":false,
         "update_command":"docker compose pull","message":"Hermes runs in Docker; pull the new image."}
    """)) { api, origin, _ ->
        val s = api.checkHermesUpdate(origin)
        assertFalse(s.canApply)
        assertEquals("docker", s.installMethod)
        assertEquals("Hermes runs in Docker; pull the new image.", s.message)
        assertEquals("docker compose pull", s.updateCommand)
    }

    @Test fun anEmptyBodyFallsBackToQuietDefaultsAndNeverThrows() = withHost(ok("{}")) { api, origin, _ ->
        val s = api.checkHermesUpdate(origin)
        assertEquals("", s.currentVersion); assertEquals(0, s.behind); assertEquals("hermes update", s.updateCommand)
        assertFalse(s.couldNotCheck)
    }

    @Test fun anUnreadableBodyIsACouldNotCheckNotACrash() = withHost(ok("<html>proxy error</html>")) { api, origin, _ ->
        assertTrue(api.checkHermesUpdate(origin).couldNotCheck)
    }

    // ---- start ----

    @Test fun aStartedUpdateKeepsItsActionIdAndPid() = withHost(ok("""{"ok":true,"pid":4242,"name":"hermes-update","action_id":"a1b2c3"}""")) { api, origin, server ->
        assertEquals(HermesUpdateStart.Started("a1b2c3", 4242), api.startHermesUpdate(origin))
        val request = server.takeRequest(200, TimeUnit.MILLISECONDS)
        assertEquals("POST", request?.method); assertEquals("/api/hermes/update", request?.path)
        assertEquals("{}", request?.body?.readUtf8())
    }

    @Test fun aHostThatDoesNotSendAnActionIdStillStarts() = withHost(ok("""{"ok":true,"pid":7}""")) { api, origin, _ ->
        assertEquals(HermesUpdateStart.Started("", 7), api.startHermesUpdate(origin))
    }

    @Test fun anUpdateAlreadyRunningIsAttachedNotRestarted() = withHost(ok("""{"ok":true,"pid":9,"name":"hermes-update","already_running":true,"action_id":"zz9"}""")) { api, origin, _ ->
        assertEquals(HermesUpdateStart.AlreadyRunning("zz9"), api.startHermesUpdate(origin))
    }

    @Test fun anAlreadyRunningUpdateWithoutAnIdIsStillRecognised() = withHost(ok("""{"ok":true,"already_running":true}""")) { api, origin, _ ->
        assertEquals(HermesUpdateStart.AlreadyRunning(null), api.startHermesUpdate(origin))
    }

    @Test fun everyRefusalArrivesAsHttp200AndIsReturnedWithTheHostsOwnWords() {
        val cases = mapOf(
            "commit-build" to ("This is a commit build; update it by reinstalling." to ""),
            "dashboard_update_managed_externally" to ("Updates are managed by the outer launcher." to ""),
            "update_not_in_place" to ("Hermes is managed by Termux APT; run `pkg upgrade hermes-agent`." to "pkg upgrade hermes-agent"),
        )
        cases.forEach { (code, pair) ->
            val (message, command) = pair
            withHost(ok("""{"ok":false,"pid":null,"name":"hermes-update","error":"$code","message":"$message","update_command":"$command"}""")) { api, origin, _ ->
                val result = api.startHermesUpdate(origin)
                assertEquals("refusal for $code", HermesUpdateStart.Refused(code, message, command), result)
            }
        }
    }

    @Test fun aRefusalWithNoWordsStillSaysItWasRefused() = withHost(ok("""{"ok":false}""")) { api, origin, _ ->
        assertEquals(HermesUpdateStart.Refused("refused", "", ""), api.startHermesUpdate(origin))
    }

    @Test fun anUnreadableStartAnswerIsAFailureNotAStartedUpdate() = withHost(ok("not json")) { api, origin, _ ->
        val result = api.startHermesUpdate(origin) as HermesUpdateStart.Failed
        assertEquals("bad_response", result.code)
    }

    @Test fun serverAndAuthFailuresOnStartAreFailedWithTheirStatus() {
        withHost(MockResponse().setResponseCode(500).setBody("""{"error":"Failed to start update"}""")) { api, origin, _ ->
            val r = api.startHermesUpdate(origin) as HermesUpdateStart.Failed
            assertEquals("http_500", r.code); assertEquals("Failed to start update", r.message)
        }
        withHost(MockResponse().setResponseCode(401).setBody("""{"detail":"unauthorized"}""")) { api, origin, _ ->
            assertEquals("http_401", (api.startHermesUpdate(origin) as HermesUpdateStart.Failed).code)
        }
        withHost(MockResponse().setResponseCode(403).setBody("""{"detail":"admin required"}""")) { api, origin, _ ->
            val r = api.startHermesUpdate(origin) as HermesUpdateStart.Failed
            assertEquals("http_403", r.code); assertEquals("admin required", r.message)
        }
    }

    @Test fun aDeadNetworkOnStartIsFailedNotAnException() = runBlocking {
        val origin = MockWebServer().use { server -> server.start(); server.url("/").toString().trimEnd('/') }
        val result = DashboardClient().apply { bindOrigin(origin) }.startHermesUpdate(origin)
        assertEquals("network", (result as HermesUpdateStart.Failed).code)
    }

    // ---- progress ----

    @Test fun aRunningUpdateReturnsItsLogTail() = withHost(ok("""{"name":"hermes-update","running":true,"lines":["Fetching…","  ","Resolving 12 packages"]}""")) { api, origin, server ->
        val p = (api.hermesUpdateProgress(origin, 50) as HermesUpdateProgressResult.Progress).progress
        assertEquals(true, p.running)
        assertEquals(listOf("Fetching…", "Resolving 12 packages"), p.log)
        assertNull(p.receipt); assertFalse(p.completed)
        assertEquals("/api/actions/hermes-update/status?lines=50", server.takeRequest(200, TimeUnit.MILLISECONDS)?.path)
    }

    @Test fun theLogTailMayBeOneTextBlock() = withHost(ok("""{"running":false,"tail":"one\n\ntwo\n"}""")) { api, origin, _ ->
        assertEquals(listOf("one", "two"), (api.hermesUpdateProgress(origin) as HermesUpdateProgressResult.Progress).progress.log)
    }

    @Test fun theHostsCompletionMarkerIsRecognisedWithItsActionId() = withHost(ok("""{"running":false,"lines":["done","=== hermes-update completed 0a1b2c ==="]}""")) { api, origin, _ ->
        val p = (api.hermesUpdateProgress(origin) as HermesUpdateProgressResult.Progress).progress
        assertTrue(p.completed); assertEquals("0a1b2c", p.actionId)
    }

    @Test fun aSuccessReceiptIsReadWhicheverWordTheHostUses() {
        listOf("""{"outcome":"succeeded","version":"0.23.0"}""", """{"status":"ok","to_version":"0.23.0"}""", """{"ok":true,"new_version":"0.23.0"}""", """{"result":"Completed","version":"0.23.0"}""")
            .forEach { receipt ->
                withHost(ok("""{"running":false,"update_receipt":$receipt}""")) { api, origin, _ ->
                    val r = (api.hermesUpdateProgress(origin) as HermesUpdateProgressResult.Progress).progress.receipt
                    assertEquals(receipt, UpdateReceipt.Outcome.SUCCEEDED, r?.outcome)
                    assertEquals("0.23.0", r?.version)
                }
            }
    }

    @Test fun aFailureReceiptKeepsItsReason() = withHost(ok("""{"running":false,"receipt":{"action_id":"f1","outcome":"failed","message":"Merge conflict in cron/jobs.py"}}""")) { api, origin, _ ->
        val r = (api.hermesUpdateProgress(origin) as HermesUpdateProgressResult.Progress).progress.receipt!!
        assertEquals(UpdateReceipt.Outcome.FAILED, r.outcome)
        assertEquals("Merge conflict in cron/jobs.py", r.message); assertEquals("f1", r.actionId)
    }

    @Test fun aReceiptWithNoVerdictIsUnknownNeverGuessedAsSuccess() = withHost(ok("""{"running":false,"update_receipt":{"action_id":"u1","phase":"verify"}}""")) { api, origin, _ ->
        assertEquals(UpdateReceipt.Outcome.UNKNOWN, (api.hermesUpdateProgress(origin) as HermesUpdateProgressResult.Progress).progress.receipt?.outcome)
    }

    @Test fun aHostThatDoesNotSayWhetherItIsRunningLeavesItUnknown() = withHost(ok("""{"lines":["x"]}""")) { api, origin, _ ->
        assertNull((api.hermesUpdateProgress(origin) as HermesUpdateProgressResult.Progress).progress.running)
    }

    @Test fun anOlderHostWithNoStatusRouteIsUnsupportedNotAFailure() {
        withHost(MockResponse().setResponseCode(404).setBody("""{"detail":"Not Found"}""")) { api, origin, _ -> assertEquals(HermesUpdateProgressResult.Unsupported, api.hermesUpdateProgress(origin)) }
        withHost(MockResponse().setResponseCode(405)) { api, origin, _ -> assertEquals(HermesUpdateProgressResult.Unsupported, api.hermesUpdateProgress(origin)) }
    }

    @Test fun serverAndAuthErrorsOnProgressAreFailed() {
        withHost(MockResponse().setResponseCode(503)) { api, origin, _ -> assertEquals("http_503", (api.hermesUpdateProgress(origin) as HermesUpdateProgressResult.Failed).code) }
        withHost(MockResponse().setResponseCode(401)) { api, origin, _ -> assertEquals("http_401", (api.hermesUpdateProgress(origin) as HermesUpdateProgressResult.Failed).code) }
    }

    @Test fun anUnreadableProgressBodyIsFailedBadResponse() = withHost(ok("<html>")) { api, origin, _ ->
        assertEquals("bad_response", (api.hermesUpdateProgress(origin) as HermesUpdateProgressResult.Failed).code)
    }

    @Test fun aConnectionDroppedMidUpdateIsFailedAndTheReceiptIsReadAfterReconnect() = withHost(
        MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START),
        ok("""{"running":false,"lines":["=== hermes-update completed ab12 ==="],"update_receipt":{"action_id":"ab12","outcome":"succeeded","version":"0.23.0"}}"""),
    ) { api, origin, _ ->
        // Hermes restarts itself mid-update, so the first read dies with the connection…
        val dropped = api.hermesUpdateProgress(origin)
        assertTrue("expected a Failed read, got $dropped", dropped is HermesUpdateProgressResult.Failed)
        assertEquals("network", (dropped as HermesUpdateProgressResult.Failed).code)
        // …and the durable receipt is still there once it is back.
        val after = (api.hermesUpdateProgress(origin) as HermesUpdateProgressResult.Progress).progress
        assertTrue(after.completed)
        assertEquals(UpdateReceipt.Outcome.SUCCEEDED, after.receipt?.outcome)
        assertEquals("0.23.0", after.receipt?.version)
        assertNotNull(after.actionId)
    }

    // ---- compatibility reads ----

    @Test fun probeReadReturnsTheStatusAndNeverThrows() {
        withHost(ok("{}")) { api, origin, server ->
            assertEquals(200, api.probeRead(origin, "/api/status"))
            assertEquals("GET", server.takeRequest(200, TimeUnit.MILLISECONDS)?.method)
        }
        withHost(MockResponse().setResponseCode(404)) { api, origin, _ -> assertEquals(404, api.probeRead(origin, "/companion/health")) }
        withHost(MockResponse().setResponseCode(500)) { api, origin, _ -> assertEquals(500, api.probeRead(origin, "/api/cron/jobs")) }
        runBlocking {
            val origin = MockWebServer().use { server -> server.start(); server.url("/").toString().trimEnd('/') }
            assertEquals(-1, DashboardClient().apply { bindOrigin(origin) }.probeRead(origin, "/api/status"))
        }
    }
}
