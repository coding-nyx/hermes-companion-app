package app.hermes.companion.data.remote

import app.hermes.companion.model.SessionRef
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/** The Hermes host fences session writes; these tests pin down how the app satisfies that contract. */
class SessionFenceTest {
    /** One session write as the host received it. */
    private class Write(val method: String, val sessionId: String, val requestId: String?, val revision: String?,
        val generation: String?, val profile: String?, val body: Map<String, String>)

    /** A fake Hermes host that implements the fence contract (and an older host that predates it). */
    private class FakeHost(var exists: Boolean = true, var revision: Long = 7, var generation: String? = "g1") : Dispatcher() {
        var snapshotRoute = true
        var fenced = true
        var conflicts = 0
        var busy = false
        var failNext: Int? = null
        var dropNextResponse = false
        var numericGeneration = false
        var deleteRaces = false
        val snapshots = CopyOnWriteArrayList<String>()
        val writes = CopyOnWriteArrayList<Write>()
        val committed = mutableSetOf<String>()

        override fun dispatch(request: RecordedRequest): MockResponse {
            val url = request.requestUrl!!
            val method = request.method.orEmpty()
            val parts = url.encodedPath.removePrefix("/api/sessions/").split("/")
            val id = parts.first()
            if (method == "GET" && parts.getOrNull(1) == "mutation-snapshot") {
                snapshots += id
                if (!snapshotRoute) return MockResponse().setResponseCode(404).setBody("""{"detail":"Not Found"}""")
                val generationJson = generation?.let { if (numericGeneration) it else "\"$it\"" } ?: "null"
                return MockResponse().setBody(
                    """{"session_id":"$id","exists":$exists,"runtime_revision":${if (exists) revision else 0},"runtime_generation":$generationJson}""")
            }
            val body: Map<String, String> = if (method == "PATCH") {
                Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject.mapValues { (_, v) -> v.toString() }
            } else emptyMap()
            val requestId = if (method == "DELETE") url.queryParameter("request_id") else body["request_id"]?.trim('"')
            val rev = if (method == "DELETE") url.queryParameter("expected_revision") else body["expected_revision"]
            val gen = if (method == "DELETE") url.queryParameter("expected_generation") else body["expected_generation"]?.trim('"')
            val profile = url.queryParameter("profile")
            writes += Write(method, id, requestId, rev, gen, profile, body)
            if (deleteRaces && method == "DELETE") return MockResponse().setResponseCode(404).setBody("""{"detail":"not_found"}""")
            if (!fenced) return ok(id, method)
            if (requestId == null && rev == null && gen == null) return conflict(
                "client_upgrade_required: this app is out of sync (different versions) with the Hermes backend; update the app to edit sessions")
            if (requestId == null || rev == null) return conflict("mutation_identity_required")
            if (busy) return conflict("session_busy")
            if (requestId in committed) return ok(id, method)
            failNext?.let { failNext = null; return MockResponse().setResponseCode(it).setBody("""{"detail":"storage_unavailable"}""") }
            if (conflicts > 0) { conflicts--; revision++; return conflict("stale_revision") }
            if (rev.toLong() != revision || (generation != null && gen != generation)) return conflict("stale_revision")
            if (!exists) return MockResponse().setResponseCode(404).setBody("""{"detail":"not_found"}""")
            committed += requestId
            if (method == "DELETE") exists = false
            revision++
            if (dropNextResponse) { dropNextResponse = false; return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) }
            return ok(id, method)
        }

        private fun ok(id: String, method: String) = MockResponse().setBody(
            if (method == "DELETE") """{"ok":true,"deleted_ids":["$id"]}""" else """{"ok":true}""")
        private fun conflict(detail: String) = MockResponse().setResponseCode(409).setBody("""{"detail":"$detail"}""")
    }

    private fun host(configure: FakeHost.() -> Unit = {}, test: suspend (FakeHost, DashboardClient, String) -> Unit) = runBlocking {
        MockWebServer().use { server ->
            val fake = FakeHost().apply(configure)
            server.dispatcher = fake
            // No transparent retry: the tests decide when a request is repeated.
            val client = DashboardClient(OkHttpClient.Builder().retryOnConnectionFailure(false).build())
            test(fake, client, server.url("/").toString().trimEnd('/'))
        }
    }

    private fun session(id: String = "s1", profile: String = "coder") = SessionRef(id, profile, "Title", 0L)
    private suspend fun failure(block: suspend () -> Unit): DashboardException {
        try { block() } catch (e: DashboardException) { return e }
        fail("expected a DashboardException"); throw AssertionError()
    }

    @Test fun deleteSendsTheFenceItReadFromTheSnapshot() = host { fake, client, origin ->
        client.deleteSession(origin, "s1", "coder")
        assertEquals(listOf("s1"), fake.snapshots.toList())
        val write = fake.writes.single()
        assertEquals("DELETE", write.method)
        assertEquals("coder", write.profile)
        assertEquals("7", write.revision)
        assertEquals("g1", write.generation)
        assertNotNull(UUID.fromString(write.requestId))
        assertFalse(fake.exists)
    }

    @Test fun aNullGenerationIsNotSentButTheRevisionIs() = host({ generation = null }) { fake, client, origin ->
        client.deleteSession(origin, "s1", "coder")
        val write = fake.writes.single()
        assertEquals("7", write.revision)
        assertNull(write.generation)
        assertNotNull(write.requestId)
    }

    @Test fun aSessionTheHostAlreadyLostIsDeletedWithoutAWrite() = host({ exists = false }) { fake, client, origin ->
        client.deleteSession(origin, "s1", "coder")
        assertTrue(fake.writes.isEmpty())
    }

    @Test fun aNotFoundOnTheDeleteItselfCountsAsDeleted() = host({ deleteRaces = true }) { fake, client, origin ->
        // The snapshot said it exists; another client removed it before our write landed.
        client.deleteSession(origin, "s1", "coder")
        assertEquals(1, fake.writes.size)
    }

    @Test fun aStaleRevisionIsReadAgainAndRetriedOnceWithANewRequestId() = host({ conflicts = 1 }) { fake, client, origin ->
        client.deleteSession(origin, "s1", "coder")
        assertEquals(2, fake.snapshots.size)
        assertEquals(2, fake.writes.size)
        val (first, second) = fake.writes.toList()
        assertEquals("7", first.revision)
        assertEquals("8", second.revision)
        assertNotEquals(first.requestId, second.requestId)
        assertFalse(fake.exists)
    }

    @Test fun aSecondStaleRevisionStopsWithAPlainMessage() = host({ conflicts = 2 }) { fake, client, origin ->
        val error = failure { client.deleteSession(origin, "s1", "coder") }
        assertEquals("http_409", error.code)
        assertEquals(SessionWriteErrors.CHANGED, error.message)
        assertEquals("stale_revision", error.rawDetail)
        assertEquals(2, fake.writes.size)
        assertTrue(fake.exists)
    }

    @Test fun aBusySessionIsNeverRetried() = host({ busy = true }) { fake, client, origin ->
        val error = failure { client.deleteSession(origin, "s1", "coder") }
        assertEquals(SessionWriteErrors.BUSY, error.message)
        assertEquals(1, fake.writes.size)
        assertEquals(1, fake.snapshots.size)
    }

    @Test fun anOlderHostWithoutTheSnapshotRouteStillGetsAnUnfencedDelete() = host({ snapshotRoute = false; fenced = false }) { fake, client, origin ->
        client.deleteSession(origin, "s1", "coder")
        val write = fake.writes.single()
        assertNull(write.requestId)
        assertNull(write.revision)
        assertNull(write.generation)
        assertEquals("coder", write.profile)
    }

    @Test fun aFencedHostThatLacksTheSnapshotRouteReportsTheVersionMismatchInPlainWords() =
        host({ snapshotRoute = false }) { fake, client, origin ->
            val error = failure { client.deleteSession(origin, "s1", "coder") }
            assertEquals(SessionWriteErrors.OUT_OF_SYNC, error.message)
            assertTrue(error.rawDetail!!.startsWith("client_upgrade_required"))
            assertEquals(1, fake.writes.size)
        }

    @Test fun renamePinAndArchiveCarryTheFenceAndTheProfileInTheBody() = host { fake, client, origin ->
        val renamed = client.updateSession(origin, session(), title = "New name")
        assertEquals("New name", renamed.title)
        val pinned = client.updateSession(origin, renamed, pinned = true)
        assertTrue(pinned.pinned)
        val archived = client.updateSession(origin, pinned, archived = true)
        assertTrue(archived.archived)
        assertEquals(3, fake.writes.size)
        fake.writes.forEach { write ->
            assertEquals("PATCH", write.method)
            assertNotNull(UUID.fromString(write.requestId))
            assertNotNull(write.revision)
            assertEquals("\"coder\"", write.body["profile"])
            assertEquals("coder", write.profile)
        }
        assertEquals(3, fake.writes.map { it.requestId }.toSet().size)
        assertEquals("\"New name\"", fake.writes[0].body["title"])
        assertEquals("true", fake.writes[1].body["pinned"])
        assertEquals("true", fake.writes[2].body["archived"])
    }

    @Test fun aNumericGenerationReachesThePatchBodyAsANumber() = host({ generation = "3"; numericGeneration = true }) { fake, client, origin ->
        client.updateSession(origin, session(), pinned = true)
        assertEquals("3", fake.writes.single().body["expected_generation"])
    }

    @Test fun renamingASessionTheHostLostSaysSoInPlainWords() = host({ exists = false }) { fake, client, origin ->
        val error = failure { client.updateSession(origin, session(), title = "x") }
        assertEquals("http_404", error.code)
        assertEquals(SessionWriteErrors.GONE, error.message)
        assertTrue(fake.writes.isEmpty())
    }

    @Test fun aStaleRevisionOnRenameRetriesOnceThenSucceeds() = host({ conflicts = 1 }) { fake, client, origin ->
        val updated = client.updateSession(origin, session(), title = "Renamed")
        assertEquals("Renamed", updated.title)
        assertEquals(2, fake.writes.size)
        assertNotEquals(fake.writes[0].requestId, fake.writes[1].requestId)
    }

    @Test fun aLostResponseIsReplayedWithTheSameRequestIdAndFence() = host({ dropNextResponse = true }) { fake, client, origin ->
        val lost = runCatching { client.deleteSession(origin, "s1", "coder") }.exceptionOrNull()
        assertTrue("the dropped response surfaces as an I/O failure", lost is IOException)
        assertFalse("the host did commit it", fake.exists)
        // The retry must not re-read the snapshot or mint a new id: the host's receipt answers it.
        client.deleteSession(origin, "s1", "coder")
        assertEquals(1, fake.snapshots.size)
        val (first, second) = fake.writes.toList()
        assertEquals(first.requestId, second.requestId)
        assertEquals(first.revision, second.revision)
        assertEquals(first.generation, second.generation)
    }

    @Test fun aServerErrorIsReplayedExactlyTooButDifferentOperationsNeverShareAnId() = host({ failNext = 503 }) { fake, client, origin ->
        val first = failure { client.deleteSession(origin, "s1", "coder") }
        assertEquals(SessionWriteErrors.UNAVAILABLE, first.message)
        client.deleteSession(origin, "s1", "coder")
        val ids = fake.writes.map { it.requestId }
        assertEquals(ids[0], ids[1])
        // Other sessions and other operations get their own ids.
        fake.exists = true
        client.deleteSession(origin, "s2", "coder")
        fake.exists = true
        client.updateSession(origin, session("s3"), title = "a")
        client.updateSession(origin, session("s3"), title = "b")
        assertEquals(4, fake.writes.map { it.requestId }.toSet().size)
    }

    @Test fun aCompletedOperationForgetsItsRequestId() = host { fake, client, origin ->
        client.updateSession(origin, session(), pinned = true)
        client.updateSession(origin, session(), pinned = true)
        val ids = fake.writes.map { it.requestId }
        assertEquals(2, ids.toSet().size)
        assertEquals(2, fake.snapshots.size)
    }

    @Test fun anExpiredPendingWriteIsNotReplayed() {
        var clock = 0L
        val pending = PendingWrites(now = { clock }, ttlMs = 1_000, max = 2)
        val fence = SessionFence(1, null)
        pending.remember("a", "id-a", fence)
        clock = 2_000
        assertNull(pending.take("a"))
        pending.remember("a", "id-a", fence)
        pending.remember("b", "id-b", fence)
        pending.remember("c", "id-c", fence)
        assertNull("the oldest entry is dropped past the bound", pending.take("a"))
        assertEquals("id-c", pending.take("c")!!.requestId)
        assertNull("taking removes", pending.take("c"))
    }

    @Test fun theSnapshotIsParsedForEveryShapeTheHostCanSend() {
        val present = FenceRead.parse("""{"exists":true,"runtime_revision":12,"runtime_generation":3}""") as FenceRead.Present
        assertEquals(12L, present.fence.revision)
        assertEquals("3", present.fence.generation!!.content)
        assertTrue(present.fence.bodyFields("rid").contains("\"expected_generation\":3"))
        assertEquals(mapOf("request_id" to "rid", "expected_revision" to "12", "expected_generation" to "3"), present.fence.query("rid"))
        val nullGeneration = FenceRead.parse("""{"exists":true,"runtime_revision":0,"runtime_generation":null}""") as FenceRead.Present
        assertNull(nullGeneration.fence.generation)
        assertTrue(FenceRead.parse("""{"exists":false,"runtime_revision":0,"runtime_generation":null}""") === FenceRead.Absent)
        assertTrue(FenceRead.parse("""{"session_id":"s"}""") === FenceRead.Unsupported)
        assertTrue(FenceRead.parse("not json") === FenceRead.Unsupported)
    }

    @Test fun everyKnownRefusalReadsInPlainWords() {
        fun plain(code: String, detail: String) = SessionWriteErrors.plain(DashboardException(code, detail))
        assertEquals(SessionWriteErrors.OUT_OF_SYNC, plain("http_409", "client_upgrade_required: this app is out of sync (different versions)").message)
        assertEquals(SessionWriteErrors.OUT_OF_SYNC, plain("http_409", "mutation_identity_required").message)
        assertEquals(SessionWriteErrors.BUSY, plain("http_409", "session_busy").message)
        assertEquals(SessionWriteErrors.CHANGED, plain("http_409", "stale_revision").message)
        assertEquals(SessionWriteErrors.FORBIDDEN, plain("http_403", "permission_denied").message)
        assertEquals(SessionWriteErrors.FORBIDDEN, plain("http_403", "profile_mismatch").message)
        assertEquals(SessionWriteErrors.GONE, plain("http_404", "not_found").message)
        assertEquals(SessionWriteErrors.REJECTED, plain("http_400", "invalid_params").message)
        assertEquals(SessionWriteErrors.UNAVAILABLE, plain("http_503", "runtime_draining").message)
        assertEquals(SessionWriteErrors.UNAVAILABLE, plain("http_503", "storage_unavailable").message)
        val untouched = DashboardException("host_dashboard_down", "start hermes dashboard on lab")
        assertTrue(SessionWriteErrors.plain(untouched) === untouched)
        val already = SessionWriteErrors.plain(DashboardException("http_409", "stale_revision"))
        assertTrue("mapping twice changes nothing", SessionWriteErrors.plain(already) === already)
        assertEquals("stale_revision", already.rawDetail)
    }

    @Test fun plainMessagesNeverLeakIdsProfilesAddressesOrCodes() {
        val all = listOf(SessionWriteErrors.OUT_OF_SYNC, SessionWriteErrors.BUSY, SessionWriteErrors.CHANGED,
            SessionWriteErrors.FORBIDDEN, SessionWriteErrors.GONE, SessionWriteErrors.REJECTED, SessionWriteErrors.UNAVAILABLE)
        all.forEach { text ->
            assertFalse(text, Regex("""(?i)https?://|\b4\d\d\b|\b5\d\d\b|http_|[a-z]+_[a-z]+""").containsMatchIn(text))
            assertTrue(text, text.first().isUpperCase() && text.endsWith("."))
        }
    }

    @Test fun theOriginalForbiddenStatusCodeIsKept() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"session_id":"s9","exists":true,"runtime_revision":1,"runtime_generation":null}"""))
            server.enqueue(MockResponse().setResponseCode(403).setBody("""{"detail":"profile_mismatch"}"""))
            val error = failure { DashboardClient(OkHttpClient()).deleteSession(server.url("/").toString().trimEnd('/'), "s9", "coder") }
            // The code stays machine-readable even though the sentence is plain and names nothing.
            assertEquals("http_403", error.code)
            assertEquals(SessionWriteErrors.FORBIDDEN, error.message)
            assertFalse(error.message!!.contains("s9"))
            assertFalse(error.message!!.contains("coder"))
            assertEquals("profile_mismatch", error.rawDetail)
        }
    }
}
