package app.hermes.companion

import android.app.Application
import app.hermes.companion.data.local.CompanionDatabase
import app.hermes.companion.data.local.OutboxStore
import app.hermes.companion.data.local.TranscriptCache
import app.hermes.companion.data.remote.DashboardClient
import app.hermes.companion.data.remote.HostClientPool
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
 * the list again, and a failed one must never bring back a row the host no longer has.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
class SessionWriteFenceTest {
    private class FakeHost : Dispatcher() {
        /** Sessions the host currently lists. */
        val rows = CopyOnWriteArrayList(listOf("s1", "s2"))
        var revision = 5L
        var conflicts = 0
        var busy = false
        var failNext: Int? = null
        /** The failing write is one that another client wins: the row is gone by the time it is answered. */
        var loseRowOnFailure = false
        val lists = AtomicInteger()
        val deletes = AtomicInteger()
        val patches = AtomicInteger()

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
                """{"session_id":"$id","exists":${id in rows},"runtime_revision":$revision,"runtime_generation":null}""")
            if (method != "DELETE" && method != "PATCH") return MockResponse().setResponseCode(404)
            if (method == "DELETE") deletes.incrementAndGet() else patches.incrementAndGet()
            val fenceSent = if (method == "DELETE") url.queryParameter("request_id") != null && url.queryParameter("expected_revision") != null
            else request.body.clone().readUtf8().let { "request_id" in it && "expected_revision" in it }
            if (!fenceSent) return refuse(409, "client_upgrade_required: this app is out of sync (different versions) with the Hermes backend; update the app to edit sessions")
            if (busy) return refuse(409, "session_busy")
            failNext?.let { failNext = null; if (loseRowOnFailure) rows.remove(id); return refuse(it, "storage_unavailable") }
            if (conflicts > 0) { conflicts--; revision++; return refuse(409, "stale_revision") }
            if (method == "DELETE") rows.remove(id)
            revision++
            return MockResponse().setBody("""{"ok":true}""")
        }

        private fun refuse(code: Int, detail: String) = MockResponse().setResponseCode(code).setBody("""{"detail":"$detail"}""")
    }

    private class Fixture : AutoCloseable {
        val server = MockWebServer()
        val host = FakeHost().also { server.dispatcher = it }
        val origin = server.url("/").toString().trimEnd('/')
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val db = CompanionDatabase.inMemory(RuntimeEnvironment.getApplication())
        val rows = listOf("s1", "s2").map { SessionRef(it, "coder", "Chat $it", 0L) }
        val state = MutableStateFlow(CompanionState(origin = origin, activeProfileId = "coder", sessions = rows))
        val manager = ChatSessionManager(HostClientPool { DashboardClient() }, TranscriptCache(db), OutboxStore(db), state, scope)

        fun delete(id: String) {
            manager.requestDelete(rows.first { it.id == id })
            manager.confirmDelete()
        }

        fun await(what: String, timeoutMs: Long = 8_000, condition: () -> Boolean) {
            val end = System.currentTimeMillis() + timeoutMs
            while (!condition()) {
                if (System.currentTimeMillis() > end) fail("timed out waiting for $what; sessions=${state.value.sessions.map { it.id }} error=${state.value.error}")
                Thread.sleep(20)
            }
        }

        fun ids() = state.value.sessions.map { it.id }

        override fun close() {
            runBlocking { scope.coroutineContext[Job]!!.cancelAndJoin() }
            db.close()
            server.shutdown()
        }
    }

    @Test fun aDeleteTheHostAcceptsRemovesTheRowAndNeverReloadsTheList() = Fixture().use { f ->
        f.delete("s1")
        f.await("the delete to land") { f.host.deletes.get() == 1 && f.state.value.pendingDelete == null }
        f.await("the row to stay gone") { f.ids() == listOf("s2") }
        Thread.sleep(150)
        assertEquals(listOf("s2"), f.ids())
        assertNull(f.state.value.error)
        assertEquals("the list is only reloaded to undo a failed delete", 0, f.host.lists.get())
        assertEquals(listOf("s2"), f.host.rows.toList())
    }

    @Test fun aStaleRevisionIsRetriedInsideTheClientSoTheRowNeverFlashesBack() = Fixture().use { f ->
        f.host.conflicts = 1
        f.delete("s1")
        f.await("both attempts") { f.host.deletes.get() == 2 }
        Thread.sleep(150)
        assertEquals(listOf("s2"), f.ids())
        assertNull(f.state.value.error)
        assertEquals(0, f.host.lists.get())
    }

    @Test fun aBusyChatComesBackWithAPlainMessage() = Fixture().use { f ->
        f.host.busy = true
        f.delete("s1")
        f.await("the failure") { f.state.value.error != null }
        assertEquals("This chat is busy right now. Try again in a moment.", f.state.value.error)
        f.await("the list to be restored from the host") { f.ids().toSet() == setOf("s1", "s2") }
        assertEquals(1, f.host.deletes.get())
        assertFalse("no raw status code or host detail reaches the person", f.state.value.error!!.contains("409") || f.state.value.error!!.contains("session_busy"))
    }

    @Test fun aRowTheHostAlreadyLostIsNotResurrectedByTheRestore() = Fixture().use { f ->
        // Another client deleted s1 while ours was failing: the restore reads the host's list, which no longer has it.
        f.host.failNext = 503
        f.host.loseRowOnFailure = true
        f.delete("s1")
        f.await("the failure") { f.state.value.error != null }
        f.await("the restore") { f.host.lists.get() == 1 }
        Thread.sleep(150)
        assertEquals(listOf("s2"), f.ids())
        assertEquals("The host is busy. Try again in a moment.", f.state.value.error)
    }

    @Test fun aSessionAlreadyGoneOnTheHostCountsAsDeletedWithNoError() = Fixture().use { f ->
        f.host.rows.remove("s1")
        f.delete("s1")
        f.await("the row to go") { f.ids() == listOf("s2") && f.state.value.pendingDelete == null }
        Thread.sleep(150)
        assertEquals(listOf("s2"), f.ids())
        assertNull(f.state.value.error)
        assertEquals("nothing is sent for a session the host no longer has", 0, f.host.deletes.get())
        assertEquals(0, f.host.lists.get())
    }

    @Test fun renamingAChatAgainstAFencedHostWorksAndAStaleFenceIsRetriedOnce() = Fixture().use { f ->
        f.host.conflicts = 1
        val open = f.rows[0]
        f.state.value = f.state.value.copy(openSessionId = open.id, openSessionRef = open)
        f.manager.updateSession(title = "Renamed")
        f.await("the rename") { f.host.patches.get() == 2 && !f.state.value.sessionActionsBusy }
        assertNull(f.state.value.error)
        assertEquals("Renamed", f.state.value.sessions.first { it.id == "s1" }.title)
    }

    @Test fun aRenameThatKeepsConflictingShowsAPlainMessageAndStopsAfterOneRetry() = Fixture().use { f ->
        f.host.conflicts = 5
        val open = f.rows[0]
        f.state.value = f.state.value.copy(openSessionId = open.id, openSessionRef = open)
        f.manager.updateSession(pinned = true)
        f.await("the failure") { f.state.value.error != null && !f.state.value.sessionActionsBusy }
        assertEquals("This chat changed on the host. Pull down to refresh, then try again.", f.state.value.error)
        assertEquals(2, f.host.patches.get())
    }

    @Test fun aServerRefusalIsShownInPlainWordsWithoutItsStatusCode() = Fixture().use { f ->
        f.host.failNext = 503
        val open = f.rows[0]
        f.state.value = f.state.value.copy(openSessionId = open.id, openSessionRef = open)
        f.manager.updateSession(archived = true)
        f.await("the failure") { f.state.value.error != null }
        val message = f.state.value.error!!
        assertTrue(message, message.startsWith("The host is busy"))
        assertFalse(message, Regex("""\b\d{3}\b|http_""").containsMatchIn(message))
    }

    @Test fun anErrorThatIsNotAHostRefusalKeepsItsCodeForSupport() {
        val raw = app.hermes.companion.data.remote.DashboardException("http_500", "boom")
        assertEquals("http_500 · boom", raw.toMonoError())
        val plain = app.hermes.companion.data.remote.DashboardException("http_409", "This chat changed on the host.", rawDetail = "stale_revision")
        assertEquals("This chat changed on the host.", plain.toMonoError())
    }
}
