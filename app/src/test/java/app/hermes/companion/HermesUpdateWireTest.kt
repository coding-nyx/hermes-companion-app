package app.hermes.companion

import app.hermes.companion.data.local.HermesUpdateStore
import app.hermes.companion.data.local.PendingUpdate
import app.hermes.companion.data.local.UpdateCheckRecord
import app.hermes.companion.data.remote.HostClientPool
import app.hermes.companion.model.HermesUpdateUi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verbatim-shaped host answers through the real client and parser into the controller: the wire, end to end.
 * A local MockWebServer plays the host; nothing here reaches a real one. The bodies are the shapes the host really sends,
 * including the ones that fooled the first version (a stale receipt with no id, the dashboard answering "running" after a restart).
 */
class HermesUpdateWireTest {
    private val id = "0a1b2c3d4e5f60718293a4b5c6d7e8f9"
    private val check = """{"install_method":"git","current_version":"0.22.5","behind":3,"update_available":true,"can_apply":true,"update_command":"hermes update","message":"","commits":[{"sha":"a1b2c3d","summary":"Fix cron drift","author":"hermes","at":1795600000}]}"""
    private val started = """{"ok":true,"pid":4242,"name":"hermes-update","action_id":"$id"}"""
    private fun receipt(outcome: String, actionId: String?, post: String? = null, extra: String = "") =
        """{"outcome":"$outcome","started_at":"2026-11-27T10:00:00Z","finished_at":null,"action_id":${actionId?.let { "\"$it\"" }},"pre_sha":"a1b2c3d","post_sha":"d4e5f6a","post_version":${post?.let { "\"$it\"" }},"fleet_states":[],"followups":[],"user_action":null$extra}"""
    private fun status(running: Boolean, exit: Int?, lines: List<String>, receipt: String, actionId: String? = null) =
        """{"name":"hermes-update","running":$running,"exit_code":${exit ?: "null"},"pid":${if (running) 4242 else "null"},"lines":[${lines.joinToString(",") { "\"$it\"" }}]${actionId?.let { ""","action_id":"$it"""" }.orEmpty()},"receipt":$receipt}"""

    private class MemStore : HermesUpdateStore {
        val pend = mutableMapOf<String, PendingUpdate>(); val checks = mutableMapOf<String, UpdateCheckRecord>()
        override fun lastCheck(hostKey: String) = checks[hostKey]
        override fun saveCheck(hostKey: String, record: UpdateCheckRecord) { checks[hostKey] = record }
        override fun clearCheck(hostKey: String) { checks.remove(hostKey) }
        override fun pending(hostKey: String) = pend[hostKey]
        override fun savePending(hostKey: String, pending: PendingUpdate) { pend[hostKey] = pending }
        override fun clearPending(hostKey: String) { pend.remove(hostKey) }
    }

    /** Plays one update against [statusBodies] (the last repeats) and returns every state the host went through. */
    private fun run(statusBodies: List<String>, until: (HermesUpdateUi) -> Boolean): Pair<List<HermesUpdateUi>, MemStore> = runBlocking {
        var polls = 0
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    return when {
                        path.startsWith("/api/hermes/update/check") -> MockResponse().setBody(check)
                        path == "/api/hermes/update" && request.method == "POST" -> MockResponse().setBody(started)
                        path.startsWith("/api/actions/hermes-update/status") -> MockResponse().setBody(statusBodies[minOf(polls++, statusBodies.size - 1)])
                        else -> MockResponse().setBody("{}")
                    }
                }
            }
            val origin = server.url("/").toString().trimEnd('/')
            val store = MemStore()
            var mono = 0L
            val scope = CoroutineScope(Dispatchers.Default + Job())
            val controller = HermesUpdateController(DashboardUpdateRemote(HostClientPool()), store, scope, pause = { mono += it }, monotonic = { mono })
            val key = controller.key(origin)
            val seen = mutableListOf<HermesUpdateUi>()
            val collector = scope.launch { controller.hosts.collect { map -> map[key]?.let { if (seen.lastOrNull() != it) seen += it } } }
            controller.check(origin)
            withTimeout(10_000) { controller.hosts.first { it[key] is HermesUpdateUi.Available } }
            controller.startUpdate(origin)
            withTimeout(20_000) { controller.hosts.first { it[key]?.let(until) == true } }
            collector.cancel(); scope.coroutineContext[Job]?.cancel()
            seen.toList() to store
        }
    }

    @Test fun aRealSuccessReceiptWithOurIdEndsUpdatedAfterEveryStaleAndRestartAnswer() {
        val stale = receipt("success", null, "0.21.0")           // the latest receipt of another run, no id
        val (seen, store) = run(listOf(
            status(true, null, listOf("Fetching changes"), stale),
            status(true, null, listOf("Installing 12 packages"), stale),
            status(false, null, emptyList(), receipt("running", null)),                                    // the dashboard restarted: registries lost
            status(false, 0, listOf("Update complete", "=== hermes-update completed $id ==="), receipt("success", id, "0.23.0"), actionId = id),
        )) { it is HermesUpdateUi.Updated && !it.probing }
        val done = seen.last() as HermesUpdateUi.Updated
        assertEquals("0.23.0", done.version)
        assertTrue("never updated before the real receipt", seen.filterIsInstance<HermesUpdateUi.Updated>().all { it.version == "0.23.0" })
        assertTrue(seen.none { it is HermesUpdateUi.Failed })
        assertTrue(store.pend.isEmpty())
    }

    @Test fun aStaleRefusedReceiptWithNoIdNeverShowsAFailureAndTheRealFailureDoes() {
        val stale = receipt("refused", null)
        val (seen, _) = run(listOf(
            status(true, null, listOf("Fetching changes"), stale),
            status(false, null, listOf("Merge conflict in cron/jobs.py", "=== hermes-update completed $id ==="),
                receipt("failed", id, extra = "").replace(""""followups":[]""", """"followups":[{"step":"git","reason":"Merge conflict in cron/jobs.py"}]"""), actionId = id),
        )) { it is HermesUpdateUi.Failed }
        assertEquals(1, seen.filterIsInstance<HermesUpdateUi.Failed>().size)
        assertEquals("Merge conflict in cron/jobs.py", (seen.last() as HermesUpdateUi.Failed).reason)
        assertTrue(seen.none { it is HermesUpdateUi.Updated })
    }

    @Test fun anOutcomeThatStaysRunningIsNeverUpdatedOrFailedAndEndsUnconfirmed() {
        val (seen, store) = run(listOf(status(false, null, emptyList(), receipt("running", null)))) { it is HermesUpdateUi.Unconfirmed }
        assertTrue(seen.none { it is HermesUpdateUi.Updated || it is HermesUpdateUi.Failed })
        assertEquals("the pending update is kept so the next connect looks again", 1, store.pend.size)
    }

    @Test fun aPartialReceiptWithAnExitCodeOfOneIsUpdatedWithTheHostsStashCommands() {
        val stash = "stashed 2 local modification(s) and did NOT restore them. Stash ref stash@{0} (3f9c2a1b7d8e4f5a6b7c8d9e0f1a2b3c4d5e6f70). Review with: git stash show --stat 3f9c2a1b7d8e4f5a6b7c8d9e0f1a2b3c4d5e6f70 Re-apply with: git stash show -p 3f9c2a1b7d8e4f5a6b7c8d9e0f1a2b3c4d5e6f70 | git apply --3way"
        val partial = receipt("partial", id, "0.23.0").replace(""""followups":[]""", """"followups":[{"step":"None","reason":"Restart the gateway to finish."}]""")
            .replace(""""user_action":null""", """"user_action":{"step":"local_changes","reason":"$stash"}""")
        val (seen, _) = run(listOf(status(false, 1, listOf("=== hermes-update completed $id ==="), partial, actionId = id))) { it is HermesUpdateUi.Updated && !it.probing }
        assertTrue(seen.none { it is HermesUpdateUi.Failed })
        val done = seen.last() as HermesUpdateUi.Updated
        assertEquals("Restart the gateway to finish.", done.followUps.first().text)
        assertEquals(listOf("Review with", "Re-apply with"), done.followUps.last().commands.map { it.label })
        assertEquals("git stash show -p 3f9c2a1b7d8e4f5a6b7c8d9e0f1a2b3c4d5e6f70 | git apply --3way", done.followUps.last().commands.last().command)
    }

    @Test fun aRunThatStoppedWithANonZeroExitAndNoReceiptOfOursEndsUnconfirmedAfterThreePolls() {
        val (seen, store) = run(listOf(status(false, 2, listOf("preflight refused"), receipt("refused", "ffffffffffffffffffffffffffffffff")))) { it is HermesUpdateUi.Unconfirmed }
        assertTrue((seen.last() as HermesUpdateUi.Unconfirmed).stopped)
        assertTrue(seen.none { it is HermesUpdateUi.Updated || it is HermesUpdateUi.Failed })
        assertEquals(1, store.pend.size)
    }
}
