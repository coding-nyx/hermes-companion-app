package app.hermes.companion

import android.app.Application
import app.hermes.companion.data.local.CompanionDatabase
import app.hermes.companion.data.local.OutboxStore
import app.hermes.companion.data.local.TranscriptCache
import app.hermes.companion.data.remote.DashboardClient
import app.hermes.companion.data.remote.DashboardException
import app.hermes.companion.data.remote.HostClientPool
import app.hermes.companion.model.OutboxItem
import app.hermes.companion.model.SessionRef
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Deleting or renaming a chat against a host that fences session writes. The manager removes the row first and
 * restores the list from the host only when the write fails, so a successful (even retried) delete must not touch
 * the list again, and a failed one must never bring back a row the host no longer has or one whose own delete is
 * still on its way.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
class SessionWriteFenceTest {
    /** A fenced Hermes: integer fence values, the host's real refusal reasons and receipts per request id. */
    private class FakeHost : Dispatcher() {
        val rows = CopyOnWriteArrayList(listOf("s1", "s2"))
        var revision = 5L
        var generation = 3L
        var staleTimes = 0
        var busyTimes = 0
        var busyUntilInterrupted = false
        @Volatile var interrupted = false
        var failIds = emptySet<String>()
        var failCode = 503
        var failDetail = "storage_unavailable"
        var coldRow = false
        var dropAfterCommit = false
        /** OkHttp retries a dropped request on a fresh connection, so the lost reply has to be lost on each attempt. */
        private var dropsLeft = 0
        private var dropId: String? = null
        var patch400: String? = null
        var slowDeleteIds = emptySet<String>()
        val lists = AtomicInteger()
        val deletes = AtomicInteger()
        val patches = AtomicInteger()
        val events = CopyOnWriteArrayList<String>()
        val titles = HashMap<String, String>()
        private val receipts = HashSet<String>()

        override fun dispatch(request: RecordedRequest): MockResponse {
            val url = request.requestUrl!!
            val path = url.encodedPath
            val method = request.method.orEmpty()
            if (method == "GET" && path == "/api/sessions") {
                lists.incrementAndGet()
                return MockResponse().setBody("""{"sessions":[${rows.joinToString(",") { """{"id":"$it","profile":"coder","title":"Chat $it"}""" }}]}""")
            }
            val id = path.removePrefix("/api/sessions/").substringBefore("/")
            if (method == "GET" && path.endsWith("/mutation-snapshot")) return MockResponse().setBody(
                """{"session_id":"$id","exists":${id in rows},"runtime_revision":$revision,"runtime_generation":${if (id in rows) generation.toString() else "null"}}""")
            if (method != "DELETE" && method != "PATCH") return MockResponse().setResponseCode(404).setBody("""{"detail":"Not Found"}""")
            val body = if (method == "PATCH") request.body.clone().readUtf8() else ""
            val requestId = if (method == "DELETE") url.queryParameter("request_id") else Regex(""""request_id":"([^"]+)"""").find(body)?.groupValues?.get(1)
            val fenceSent = if (method == "DELETE") requestId != null && url.queryParameter("expected_revision") != null && url.queryParameter("expected_generation") != null
            else requestId != null && "expected_revision" in body
            if (method == "DELETE") { deletes.incrementAndGet(); events += "delete:$id" } else { patches.incrementAndGet(); events += "patch:$id" }
            if (!fenceSent) return refuse(409, "client_upgrade_required: this app is out of sync (different versions) with the Hermes backend; update the app to edit sessions")
            if (id in slowDeleteIds) Thread.sleep(900)
            if (dropsLeft > 0 && dropId == requestId) { dropsLeft--; return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) }
            if ("$id|$requestId" in receipts) return MockResponse().setBody("""{"ok":true}""")
            if (busyUntilInterrupted && !interrupted) return refuse(409, "session_busy")
            if (busyTimes > 0) { busyTimes--; return refuse(409, "session_busy") }
            if (id in failIds) { failIds = failIds - id; return refuse(failCode, failDetail) }
            if (method == "DELETE" && coldRow) return refuse(404, "not_found")
            if (method == "PATCH") patch400?.let { return refuse(400, it) }
            if (staleTimes > 0) { staleTimes--; revision++; return refuse(409, "revision_conflict") }
            if (method == "DELETE") rows.remove(id)
            if (method == "PATCH") Regex(""""title":"([^"]*)"""").find(body)?.let { titles[id] = it.groupValues[1] }
            revision++
            receipts += "$id|$requestId"
            if (dropAfterCommit) { dropAfterCommit = false; dropId = requestId; dropsLeft = 4; return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) }
            return MockResponse().setBody("""{"ok":true}""")
        }

        private fun refuse(code: Int, detail: String) = MockResponse().setResponseCode(code).setBody("""{"detail":"$detail"}""")
    }

    private class Fixture(open: Boolean = false, streaming: Boolean = false) : AutoCloseable {
        val server = MockWebServer()
        val host = FakeHost().also { server.dispatcher = it }
        val origin = server.url("/").toString().trimEnd('/')
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val db = CompanionDatabase.inMemory(RuntimeEnvironment.getApplication())
        val cache = TranscriptCache(db)
        val outbox = OutboxStore(db)
        val rows = listOf("s1", "s2").map { SessionRef(it, "coder", "Chat $it", 0L) }
        val state = MutableStateFlow(CompanionState(origin = origin, activeProfileId = "coder", sessions = rows,
            openSessionId = if (open) "s1" else null, openSessionRef = if (open) rows[0] else null, streaming = streaming))
        val interrupts = AtomicInteger()
        val deletedHook = CopyOnWriteArrayList<String>()
        val manager = ChatSessionManager(HostClientPool { DashboardClient() },
            cache, outbox, state, scope, interruptHost = { _, _, _ -> interrupts.incrementAndGet(); host.events += "interrupt"; host.interrupted = true })
            .also { m -> m.onSessionDeleted = { _, _, id -> deletedHook += id } }

        init {
            runBlocking {
                cache.replaceSessions(origin, "coder", rows)
                outbox.enqueue(OutboxItem("u-1", origin, "coder", "s1", "queued for s1", 1L))
            }
        }

        fun delete(id: String) {
            manager.requestDelete(rows.first { it.id == id })
            manager.confirmDelete()
        }

        fun await(what: String, timeoutMs: Long = 10_000, condition: () -> Boolean) {
            val end = System.currentTimeMillis() + timeoutMs
            while (!condition()) {
                if (System.currentTimeMillis() > end) fail("timed out waiting for $what; sessions=${state.value.sessions.map { it.id }} error=${state.value.error} events=${host.events}")
                Thread.sleep(20)
            }
        }

        fun ids() = state.value.sessions.map { it.id }
        fun cachedIds() = runBlocking { cache.sessions(origin, "coder").map { it.id } }
        fun queued() = runBlocking { outbox.pending(origin, "coder").map { it.sessionId } }

        override fun close() {
            runBlocking { scope.coroutineContext[Job]!!.cancelAndJoin() }
            db.close()
            server.shutdown()
        }
    }

    @Test fun aDeleteTheHostAcceptsRemovesTheRowAndNeverReloadsTheList() = Fixture().use { f ->
        f.delete("s1")
        f.await("the delete to land") { f.host.deletes.get() == 1 && f.deletedHook.isNotEmpty() }
        Thread.sleep(150)
        assertEquals(listOf("s2"), f.ids())
        assertNull(f.state.value.error)
        assertEquals("the list is only reloaded to undo a failed delete", 0, f.host.lists.get())
        assertEquals(listOf("s2"), f.host.rows.toList())
        assertEquals("the delete cleaned up the outbox", emptyList<String>(), f.queued())
    }

    @Test fun aSecondTapOnDeleteDoesNotSendASecondDelete() = Fixture().use { f ->
        f.manager.requestDelete(f.rows[0])
        f.manager.confirmDelete()
        f.manager.confirmDelete()
        assertNull("the pending delete is claimed synchronously", f.state.value.pendingDelete)
        f.await("the delete to land") { f.host.deletes.get() >= 1 && f.deletedHook.isNotEmpty() }
        Thread.sleep(200)
        assertEquals(1, f.host.deletes.get())
    }

    @Test fun aStaleRevisionIsRetriedInsideTheClientSoTheRowNeverFlashesBack() = Fixture().use { f ->
        f.host.staleTimes = 1
        f.delete("s1")
        f.await("both attempts") { f.host.deletes.get() == 2 && f.deletedHook.isNotEmpty() }
        Thread.sleep(150)
        assertEquals(listOf("s2"), f.ids())
        assertNull(f.state.value.error)
        assertEquals(0, f.host.lists.get())
    }

    @Test fun aChatThatStaysBusyComesBackWithAPlainMessageAfterOneShortRetry() = Fixture().use { f ->
        f.host.busyTimes = 10
        f.delete("s1")
        f.await("the failure") { f.state.value.error != null }
        assertEquals("This chat is busy right now. Try again in a moment.", f.state.value.error)
        f.await("the list to be restored from the host") { f.ids().toSet() == setOf("s1", "s2") }
        assertEquals("one delete and one retry", 2, f.host.deletes.get())
        assertFalse(f.state.value.error!!.contains("409") || f.state.value.error!!.contains("session_busy"))
        assertEquals("the row, its cache and its queued messages all stay", listOf("s1"), f.queued())
        assertTrue("s1" in f.cachedIds())
    }

    @Test fun deletingTheOpenChatWhileItStreamsInterruptsTheHostFirstAndRetriesBusyOnce() = Fixture(open = true, streaming = true).use { f ->
        f.host.busyUntilInterrupted = true
        f.host.busyTimes = 1
        f.delete("s1")
        f.await("the delete to land") { f.deletedHook.isNotEmpty() }
        assertEquals(1, f.interrupts.get())
        assertEquals("the host is told to stop before any delete goes out", "interrupt", f.host.events.first())
        assertEquals(2, f.host.deletes.get())
        assertNull(f.state.value.error)
        assertFalse(f.state.value.streaming)
        assertNull(f.state.value.openSessionId)
        assertEquals(listOf("s2"), f.ids())
    }

    @Test fun deletingAChatThatIsNotStreamingNeverSendsAnInterrupt() = Fixture(open = true, streaming = false).use { f ->
        f.delete("s1")
        f.await("the delete") { f.deletedHook.isNotEmpty() }
        assertEquals(0, f.interrupts.get())
    }

    @Test fun aColdRowTheHostCannotRestoreStaysAndKeepsItsCacheAndQueuedMessages() = Fixture().use { f ->
        f.host.coldRow = true
        f.delete("s1")
        f.await("the failure") { f.state.value.error != null }
        assertEquals("The host couldn't change this chat. Pull down to refresh, then try again.", f.state.value.error)
        f.await("the restored list") { f.ids().toSet() == setOf("s1", "s2") }
        assertTrue("s1" in f.cachedIds())
        assertEquals(listOf("s1"), f.queued())
        assertTrue("the delete hook only fires for a real delete", f.deletedHook.isEmpty())
    }

    @Test fun aRowTheHostAlreadyLostIsNotResurrectedAndIsCleanedUp() = Fixture().use { f ->
        // Another client deleted s1 while ours was failing: the restore reads the host's list, which no longer has it.
        f.host.failIds = setOf("s1")
        f.host.rows.remove("s1")
        f.delete("s1")
        f.await("the cleanup") { f.deletedHook.isNotEmpty() }
        Thread.sleep(150)
        assertEquals(listOf("s2"), f.ids())
        assertNull("nothing is left to report", f.state.value.error)
        assertEquals(emptyList<String>(), f.queued())
        assertFalse("s1" in f.cachedIds())
    }

    @Test fun aCommittedDeleteWhoseReplyWasLostFinishesLikeASuccess() = Fixture().use { f ->
        f.host.dropAfterCommit = true
        f.delete("s1")
        f.await("the cleanup") { f.deletedHook.isNotEmpty() }
        Thread.sleep(150)
        assertEquals(listOf("s1"), f.deletedHook.toList())
        assertEquals(listOf("s2"), f.ids())
        assertNull(f.state.value.error)
        assertEquals(emptyList<String>(), f.queued())
        assertFalse("s1" in f.cachedIds())
        assertEquals("the list was read once to find out", 1, f.host.lists.get())
    }

    @Test fun aFailedDeleteDoesNotResurrectAnotherRowWhoseDeleteIsStillInFlight() = Fixture().use { f ->
        f.host.failIds = setOf("s1")
        f.host.slowDeleteIds = setOf("s2")
        f.delete("s2")
        f.delete("s1")
        f.await("s1's failure") { f.state.value.error != null && f.host.lists.get() >= 1 }
        // s2's delete is still waiting on the host, so the restored list must not bring it back.
        assertTrue("s2 must stay hidden while its delete is on its way: ${f.ids()}", "s2" !in f.ids())
        assertTrue("s1 is restored", "s1" in f.ids())
        f.await("s2's delete to finish") { f.deletedHook.contains("s2") }
        assertEquals(listOf("s1"), f.ids())
        assertEquals(listOf("s1"), f.host.rows.toList())
    }

    @Test fun renamingAChatAgainstAFencedHostWorksAndAStaleFenceIsRetriedOnce() = Fixture().use { f ->
        f.host.staleTimes = 1
        val open = f.rows[0]
        f.state.value = f.state.value.copy(openSessionId = open.id, openSessionRef = open)
        f.manager.updateSession(title = "Renamed")
        f.await("the rename") { f.host.patches.get() == 2 && !f.state.value.sessionActionsBusy }
        assertNull(f.state.value.error)
        assertEquals("Renamed", f.state.value.sessions.first { it.id == "s1" }.title)
    }

    @Test fun aRenameThatKeepsConflictingShowsAPlainMessageAndStopsAfterOneRetry() = Fixture().use { f ->
        f.host.staleTimes = 5
        val open = f.rows[0]
        f.state.value = f.state.value.copy(openSessionId = open.id, openSessionRef = open)
        f.manager.updateSession(pinned = true)
        f.await("the failure") { f.state.value.error != null && !f.state.value.sessionActionsBusy }
        assertEquals("This chat changed on the host. Pull down to refresh, then try again.", f.state.value.error)
        assertEquals(2, f.host.patches.get())
    }

    @Test fun aTitleTheHostRefusesShowsTheHostsOwnRule() = Fixture().use { f ->
        f.host.patch400 = "Title too long (80 chars, max 64)"
        val open = f.rows[0]
        f.state.value = f.state.value.copy(openSessionId = open.id, openSessionRef = open)
        f.manager.updateSession(title = "x".repeat(80))
        f.await("the failure") { f.state.value.error != null }
        assertEquals("Title too long (80 chars, max 64)", f.state.value.error)
    }

    @Test fun aServerRefusalIsShownInPlainWordsWithoutItsStatusCode() = Fixture().use { f ->
        f.host.failIds = setOf("s1")
        val open = f.rows[0]
        f.state.value = f.state.value.copy(openSessionId = open.id, openSessionRef = open)
        f.manager.updateSession(archived = true)
        f.await("the failure") { f.state.value.error != null }
        val message = f.state.value.error!!
        assertTrue(message, message.startsWith("The host is busy"))
        assertFalse(message, Regex("""\b\d{3}\b|http_""").containsMatchIn(message))
    }

    @Test fun errorTextNeverShowsAQueryStringOrTheStatusCodeOfAnAlreadyPlainMessage() {
        val raw = DashboardException("http_500", "boom")
        assertEquals("http_500 · boom", raw.toMonoError())
        val plain = DashboardException("http_409", "This chat changed on the host.", rawDetail = "revision_conflict")
        assertEquals("This chat changed on the host.", plain.toMonoError())
        val leaky = DashboardException("http_422", "http 422 · /api/sessions/s1?profile=coder&request_id=abc&expected_revision=7")
        val shown = leaky.toMonoError()
        assertFalse(shown, shown.contains("request_id") || shown.contains("expected_revision") || shown.contains("?"))
        assertEquals("a sentence that merely ends in a question mark is left alone", "http_400 · Is that right?", DashboardException("http_400", "Is that right?").toMonoError())
    }
}
