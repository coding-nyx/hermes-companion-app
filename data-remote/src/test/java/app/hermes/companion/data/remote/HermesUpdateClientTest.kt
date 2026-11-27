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
         "commits":[{"sha":"abc1234","summary":"Fix cron drift","author":"Ana","at":1795600000},{"sha":"def5678","summary":"Docs"}]}
    """)) { api, origin, server ->
        val s = api.checkHermesUpdate(origin)
        assertEquals("0.22.5", s.currentVersion)
        assertTrue(s.updateAvailable); assertTrue(s.canApply)
        assertEquals(3, s.behind)
        assertEquals("git", s.installMethod)
        assertEquals("Fix cron drift", s.summary)
        assertEquals(listOf("Fix cron drift", "Docs"), s.commits.map { it.summary })
        assertEquals(listOf(1795600000L, 0L), s.commits.map { it.atSec }) // epoch seconds; a missing one is 0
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

    @Test fun everyInstallThatCannotUpdateInPlaceIsBehindNullWithTheHostsOwnWords() {
        val cases = listOf(
            Triple("docker", "Hermes runs in Docker; pull the new image.", "docker compose pull"),
            Triple("apt", "Hermes is managed by APT.", "sudo apt update && sudo apt install --only-upgrade hermes-agent"),
            Triple("commit-build", "This is a commit build; reinstall to update it.", ""),
            Triple("managed-runtime", "Updates are managed by the runtime.", ""),
            Triple("desktop-app", "Updates come from the desktop app.", "Manage updates from within the desktop app"),
        )
        cases.forEach { (method, message, command) ->
            withHost(ok("""{"install_method":"$method","current_version":"0.22.5","behind":null,"update_available":false,"can_apply":false,"update_command":"$command","message":"$message","commits":[]}""")) { api, origin, _ ->
                val s = api.checkHermesUpdate(origin)
                assertEquals(method, method, s.installMethod)
                assertTrue(method, s.couldNotCheck); assertFalse(method, s.canApply)
                assertEquals(message, s.message)
                assertEquals("the command is verbatim, blank stays blank: $method", command, s.updateCommand)
            }
        }
    }

    @Test fun aRollbackAndAHeldUpdateAreCarried() = withHost(ok("""{"install_method":"git","current_version":"0.23.1","behind":-1,"update_available":true,"can_apply":true,"update_command":"hermes update","rollback_to":"0.22.9","held":true,"message":"This release was pulled.","channel":"stable","branch":"main","source_version":"0.22.9","commits":[]}""")) { api, origin, _ ->
        val s = api.checkHermesUpdate(origin)
        assertEquals("0.22.9", s.rollbackTo); assertTrue(s.held); assertEquals("This release was pulled.", s.message)
        assertEquals(-1, s.behind); assertFalse(s.couldNotCheck)
    }

    @Test fun aNormalUpdateHasNoRollbackAndIsNotHeld() = withHost(ok("""{"behind":2,"update_available":true,"can_apply":true,"held":false,"rollback_to":null}""")) { api, origin, _ ->
        val s = api.checkHermesUpdate(origin)
        assertEquals("", s.rollbackTo); assertFalse(s.held)
    }

    @Test fun anEmptyBodyFallsBackToQuietDefaultsAndNeverThrows() = withHost(ok("{}")) { api, origin, _ ->
        val s = api.checkHermesUpdate(origin)
        assertEquals("", s.currentVersion); assertEquals(0, s.behind); assertEquals("", s.updateCommand)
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
            "docker_update_unsupported" to ("Hermes runs in Docker; pull the new image." to "docker compose pull"),
            "apt_update_required" to ("Hermes is managed by APT." to "sudo apt install --only-upgrade hermes-agent"),
            "nix_update_unsupported" to ("Hermes is managed by Nix." to "nix profile upgrade hermes-agent"),
            "update_not_in_place" to ("Hermes is managed by Termux APT; run pkg upgrade." to "pkg upgrade hermes-agent"),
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

    private fun progress(body: String) = withHost(ok(body)) { api, origin, _ -> (api.hermesUpdateProgress(origin) as HermesUpdateProgressResult.Progress).progress }

    @Test fun aRunningUpdateReturnsItsLogTail() = withHost(ok("""{"name":"hermes-update","running":true,"exit_code":null,"pid":4242,"lines":["Fetching…","  ","Resolving 12 packages"]}""")) { api, origin, server ->
        val p = (api.hermesUpdateProgress(origin, 50) as HermesUpdateProgressResult.Progress).progress
        assertEquals(true, p.running); assertNull(p.exitCode)
        assertEquals(listOf("Fetching…", "Resolving 12 packages"), p.log)
        assertNull(p.receipt); assertTrue(p.markerIds.isEmpty()); assertNull(p.actionId)
        assertEquals("/api/actions/hermes-update/status?lines=50", server.takeRequest(200, TimeUnit.MILLISECONDS)?.path)
    }

    @Test fun theLogTailMayBeOneTextBlock() {
        assertEquals(listOf("one", "two"), progress("""{"running":false,"tail":"one\n\ntwo\n"}""").log)
    }

    @Test fun everyCompletionMarkerIsReturnedWithItsIdAndIsNotAVerdict() {
        val a = "a".repeat(32); val b = "b".repeat(32)
        val p = progress("""{"running":false,"exit_code":null,"lines":["=== hermes-update completed $a ===","done","=== hermes-update completed $b ==="],"action_id":"$b"}""")
        assertEquals(listOf(a, b), p.markerIds); assertEquals(b, p.actionId)
        assertNull(p.receipt) // a marker is printed for failures too, so it carries no outcome
    }

    @Test fun theStatusActionIdIsOnlyWhatTheHostSaysAndAMarkerDoesNotInventOne() {
        assertNull(progress("""{"running":false,"lines":["=== hermes-update completed ${"c".repeat(32)} ==="]}""").actionId)
    }

    @Test fun aRealReceiptIsReadWithItsPostVersionAndNoMessageField() {
        val p = progress("""{"name":"hermes-update","running":false,"exit_code":0,"pid":4242,"lines":["ok"],"action_id":"act1",
          "receipt":{"outcome":"success","started_at":"2026-11-27T10:00:00Z","finished_at":"2026-11-27T10:02:00Z","action_id":"act1",
                     "pre_sha":"a1b2c3d","post_sha":"d4e5f6a","post_version":"0.23.0","fleet_states":[{"profile":"ash","state":"ok"}],"followups":[],"user_action":null}}""")
        val r = p.receipt!!
        assertEquals(UpdateReceipt.Outcome.SUCCESS, r.outcome)
        assertEquals("0.23.0", r.postVersion); assertEquals("act1", r.actionId)
        assertTrue(r.followUps.isEmpty()); assertNull(r.userAction)
        assertEquals(0, p.exitCode)
    }

    @Test fun everyOutcomeWordIsMappedAndAnythingElseIsUnknown() {
        mapOf("running" to UpdateReceipt.Outcome.RUNNING, "success" to UpdateReceipt.Outcome.SUCCESS, "partial" to UpdateReceipt.Outcome.PARTIAL,
            "failed" to UpdateReceipt.Outcome.FAILED, "refused" to UpdateReceipt.Outcome.REFUSED, "interrupted" to UpdateReceipt.Outcome.INTERRUPTED,
            "succeeded" to UpdateReceipt.Outcome.UNKNOWN, "ok" to UpdateReceipt.Outcome.UNKNOWN, "" to UpdateReceipt.Outcome.UNKNOWN)
            .forEach { (word, expected) ->
                assertEquals(word, expected, progress("""{"running":false,"receipt":{"outcome":"$word","action_id":"x"}}""").receipt?.outcome)
            }
    }

    @Test fun aReceiptWithNoOutcomeIsUnknownNeverGuessedAsSuccess() {
        assertEquals(UpdateReceipt.Outcome.UNKNOWN, progress("""{"running":false,"receipt":{"action_id":"u1","phase":"verify"}}""").receipt?.outcome)
    }

    private val stashNotice = "stashed 2 local modification(s) and did NOT restore them. Stash ref stash@{0} (3f9c2a1b7d8e4f5a6b7c8d9e0f1a2b3c4d5e6f70). Review with: git stash show --stat 3f9c2a1b7d8e4f5a6b7c8d9e0f1a2b3c4d5e6f70 Re-apply with: git stash show -p 3f9c2a1b7d8e4f5a6b7c8d9e0f1a2b3c4d5e6f70 | git apply --3way"

    @Test fun aPartialReceiptCarriesItsFollowUpsAndTheHostsOneUserActionObject() {
        val p = progress("""{"running":false,"exit_code":1,"receipt":{"outcome":"partial","action_id":"p1","post_version":"0.23.0",
            "followups":[{"step":"restart-gateway","reason":"Restart the gateway to finish."},{"step":"None","reason":"Plugins were not re-enabled."},{"step":"plugins","reason":""},{}],
            "user_action":{"step":"local_changes","reason":"$stashNotice"}}}""")
        val r = p.receipt!!
        assertEquals(1, p.exitCode) // a partial run exits with 1, like the CLI
        assertEquals(UpdateReceipt.Outcome.PARTIAL, r.outcome)
        assertEquals(listOf("restart-gateway" to "Restart the gateway to finish.", "None" to "Plugins were not re-enabled.", "plugins" to ""), r.followUps.map { it.step to it.reason })
        assertEquals(stashNotice, r.userAction?.text); assertEquals("local_changes", r.userAction?.step)
        assertTrue("about 295 characters, under the host's 500 cap", r.userAction!!.text.length in 250..500)
    }

    @Test fun aUserActionIsNullWhenThereIsNothingToDoAndBlankWhenItHasNoReasonWeKnow() {
        assertNull(progress("""{"receipt":{"outcome":"success","action_id":"s1","user_action":null,"followups":[]}}""").receipt?.userAction)
        assertNull(progress("""{"receipt":{"outcome":"success","action_id":"s1","user_action":{}}}""").receipt?.userAction)
        // Nothing is joined together from other values: the screen says generically that one more step is needed.
        val odd = progress("""{"receipt":{"outcome":"partial","action_id":"p1","user_action":{"kind":"manual","note":"Reinstall the add-on."}}}""").receipt!!.userAction!!
        assertEquals("", odd.text)
    }

    @Test fun onlyReasonThenMessageOrTextAreReadAsTheUserActionsWords() {
        fun text(body: String) = progress("""{"receipt":{"outcome":"partial","action_id":"p1","user_action":$body}}""").receipt!!.userAction!!.text
        assertEquals("From reason.", text("""{"step":"local_changes","reason":"From reason.","message":"From message."}"""))
        assertEquals("From message.", text("""{"step":"x","message":"From message.","text":"From text."}"""))
        assertEquals("From text.", text("""{"step":"x","text":"From text."}"""))
        // These used to be read and no longer are: the real host sends reason, so anything else is not trusted as wording.
        listOf("instruction", "instructions", "description", "detail", "summary").forEach {
            assertEquals(it, "", text("""{"step":"local_changes","$it":"Some words."}"""))
        }
        assertEquals("a step name is a label, not wording", "", text("""{"step":"local_changes"}"""))
    }

    @Test fun aReceiptOfAnotherRunOrWithNoIdIsReturnedAsIsForTheCallerToJudge() {
        // The host falls back to the latest receipt of ANY run; the parser must not hide or relabel it.
        assertNull(progress("""{"running":true,"receipt":{"outcome":"success","action_id":null,"post_version":"0.22.0"}}""").receipt?.actionId)
        assertEquals("someone-else", progress("""{"running":true,"receipt":{"outcome":"failed","action_id":"someone-else"}}""").receipt?.actionId)
    }

    @Test fun theDashboardRestartAnswerIsRunningFalseNoExitCodeAndARunningReceipt() {
        val p = progress("""{"name":"hermes-update","running":false,"exit_code":null,"pid":null,"lines":[],"receipt":{"outcome":"running","action_id":null}}""")
        assertEquals(false, p.running); assertNull(p.exitCode); assertEquals(UpdateReceipt.Outcome.RUNNING, p.receipt?.outcome)
    }

    @Test fun aHostThatDoesNotSayWhetherItIsRunningLeavesItUnknown() {
        assertNull(progress("""{"lines":["x"]}""").running)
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
        ok("""{"running":false,"exit_code":0,"lines":["=== hermes-update completed ab12 ==="],"action_id":"ab12","receipt":{"action_id":"ab12","outcome":"success","post_version":"0.23.0"}}"""),
    ) { api, origin, _ ->
        // Hermes restarts itself mid-update, so the first read dies with the connection…
        val dropped = api.hermesUpdateProgress(origin)
        assertTrue("expected a Failed read, got $dropped", dropped is HermesUpdateProgressResult.Failed)
        assertEquals("network", (dropped as HermesUpdateProgressResult.Failed).code)
        // …and the durable receipt is still there once it is back.
        val after = (api.hermesUpdateProgress(origin) as HermesUpdateProgressResult.Progress).progress
        assertEquals(listOf("ab12"), after.markerIds)
        assertEquals(UpdateReceipt.Outcome.SUCCESS, after.receipt?.outcome)
        assertEquals("0.23.0", after.receipt?.postVersion)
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
