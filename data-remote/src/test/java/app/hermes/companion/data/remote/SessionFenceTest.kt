package app.hermes.companion.data.remote

import app.hermes.companion.model.SessionRef
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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

/**
 * Hermes fences session writes. The fake host below mirrors the real one closely enough that a client which gets
 * the contract wrong fails here: integer-only fence values, a receipt per (session, request id) holding a digest
 * of {operation, payload, expected_revision, expected_generation}, and the host's real refusal reasons.
 */
class SessionFenceTest {
    /** One session write as the host received it. */
    private class Write(val method: String, val sessionId: String, val requestId: String?, val revision: String?,
        val generation: String?, val profile: String?, val body: Map<String, String>, val rawUrl: String)

    private class Receipt(val digest: String, val response: String)

    private class StrictHost : Dispatcher() {
        // Session state
        var exists = true
        var revision = 7L
        var generation: Long? = 3L
        var title = "A"
        var pinned = false
        // Host behaviour
        var fenced = true
        var snapshotRoute = true
        var snapshotHtml404 = false
        var snapshotBadBody = false
        var unknownProfile = false
        var coldRow = false
        var vanishOnWrite = false
        var busy = false
        var executionDetail: String? = null
        var staleRevisionTimes = 0
        var staleGenerationTimes = 0
        var failNext: Pair<Int, String>? = null
        var dropBeforeCommit = false
        var dropAfterCommit = false
        var patch404 = false
        var patch400: String? = null
        var rawErrorBody: String? = null
        val snapshots = CopyOnWriteArrayList<String>()
        val writes = CopyOnWriteArrayList<Write>()
        private val receipts = HashMap<String, Receipt>()

        override fun dispatch(request: RecordedRequest): MockResponse {
            val url = request.requestUrl!!
            val method = request.method.orEmpty()
            val parts = url.encodedPath.removePrefix("/api/sessions/").split("/")
            val id = parts.first()
            if (method == "GET" && parts.getOrNull(1) == "mutation-snapshot") return snapshot(id)
            val body: Map<String, String> = if (method == "PATCH") {
                Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject.mapValues { (_, v) -> v.toString() }
            } else emptyMap()
            val requestId = (if (method == "DELETE") url.queryParameter("request_id") else body["request_id"]?.trim('"'))
            val rev = if (method == "DELETE") url.queryParameter("expected_revision") else body["expected_revision"]
            val gen = if (method == "DELETE") url.queryParameter("expected_generation") else body["expected_generation"]
            writes += Write(method, id, requestId, rev, gen, url.queryParameter("profile"), body, request.requestUrl.toString())
            rawErrorBody?.let { return MockResponse().setResponseCode(422).setBody(it) }
            if (unknownProfile) return refuse(404, "unknown_profile")
            if (!fenced) return unfenced(method)
            if (requestId == null && rev == null && gen == null) return refuse(409,
                "client_upgrade_required: this app is out of sync (different versions) with the Hermes backend; update the app to edit sessions")
            if (requestId == null || rev == null) return refuse(409, "mutation_identity_required")
            // Fence values are integers on the host; a quoted number is refused outright.
            if (method == "PATCH") listOf("expected_revision", "expected_generation").forEach { key ->
                if (body[key]?.startsWith("\"") == true) return refuse(400, "invalid_params")
            }
            if (method == "DELETE" && gen == null) return refuse(400, "invalid_params")
            val payload = body.filterKeys { it !in setOf("request_id", "expected_revision", "expected_generation", "profile") }
                .toSortedMap().toString()
            val digest = listOf(if (method == "DELETE") "delete" else "sidebar", payload, rev, gen.orEmpty()).joinToString("|")
            receipts["$id|$requestId"]?.let { return if (it.digest == digest) MockResponse().setBody(it.response) else refuse(409, "admission_conflict") }
            if (busy) return refuse(409, "session_busy")
            executionDetail?.let { return refuse(409, it) }
            failNext?.let { failNext = null; return refuse(it.first, it.second) }
            if (method == "DELETE" && coldRow) return refuse(404, "not_found")
            if (method == "PATCH" && patch404) return refuse(404, "not_found")
            if (method == "PATCH") patch400?.let { return refuse(400, it) }
            if (vanishOnWrite) { exists = false; return refuse(404, "not_found") }
            if (!exists) return if (method == "DELETE") MockResponse().setBody("""{"ok":true,"already_absent":true}""") else refuse(404, "not_found")
            if (staleRevisionTimes > 0) { staleRevisionTimes--; revision++; return refuse(409, "revision_conflict") }
            if (staleGenerationTimes > 0) { staleGenerationTimes--; generation = (generation ?: 0) + 1; return refuse(409, "stale_generation") }
            if (rev.toLong() != revision) return refuse(409, "revision_conflict")
            if (gen != null && gen.toLong() != generation) return refuse(409, "stale_generation")
            if (dropBeforeCommit) { dropBeforeCommit = false; return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) }
            val response = if (method == "DELETE") """{"ok":true,"deleted_ids":["$id"]}""" else """{"ok":true}"""
            if (method == "DELETE") exists = false else {
                body["title"]?.let { title = Json.parseToJsonElement(it).jsonPrimitive.content }
                body["pinned"]?.let { pinned = it.toBoolean() }
            }
            revision++
            receipts["$id|$requestId"] = Receipt(digest, response)
            if (dropAfterCommit) { dropAfterCommit = false; return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) }
            return MockResponse().setBody(response)
        }

        private fun snapshot(id: String): MockResponse {
            snapshots += id
            if (snapshotHtml404) return MockResponse().setResponseCode(404).setHeader("Content-Type", "text/html").setBody("<html><body>404 page not found</body></html>")
            if (!snapshotRoute) return refuse(404, "Not Found")
            if (unknownProfile) return refuse(404, "unknown_profile")
            if (snapshotBadBody) return MockResponse().setBody("""{"session_id":"$id"}""")
            return MockResponse().setBody("""{"session_id":"$id","exists":$exists,"runtime_revision":${if (exists) revision else 0},"runtime_generation":${if (exists) generation.toString() else "null"}}""")
        }

        /** A Hermes that predates fencing: it takes the write as it is, and answers 404 for a missing session. */
        private fun unfenced(method: String): MockResponse {
            if (!exists) return refuse(404, "not_found")
            if (method == "DELETE") exists = false
            return MockResponse().setBody("""{"ok":true}""")
        }

        private fun refuse(code: Int, detail: String) = MockResponse().setResponseCode(code).setBody("""{"detail":"$detail"}""")
    }

    private fun host(configure: StrictHost.() -> Unit = {}, test: suspend (StrictHost, DashboardClient, String) -> Unit) = runBlocking {
        MockWebServer().use { server ->
            val fake = StrictHost().apply(configure)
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

    // --- delete ------------------------------------------------------------------------------------------------

    @Test fun deleteSendsTheIntegerFenceItReadFromTheSnapshot() = host { fake, client, origin ->
        client.deleteSession(origin, "s1", "coder")
        assertEquals(listOf("s1"), fake.snapshots.toList())
        val write = fake.writes.single()
        assertEquals("DELETE", write.method)
        assertEquals("coder", write.profile)
        assertEquals("7", write.revision)
        assertEquals("3", write.generation)
        assertNotNull(UUID.fromString(write.requestId))
        assertFalse(fake.exists)
    }

    @Test fun aSessionTheHostAlreadyLostIsDeletedWithoutAWrite() = host({ exists = false }) { fake, client, origin ->
        client.deleteSession(origin, "s1", "coder")
        assertTrue(fake.writes.isEmpty())
    }

    @Test fun aStaleRevisionIsReadAgainAndRetriedOnceWithANewRequestId() = host({ staleRevisionTimes = 1 }) { fake, client, origin ->
        client.deleteSession(origin, "s1", "coder")
        assertEquals(2, fake.snapshots.size)
        val (first, second) = fake.writes.toList()
        assertEquals("7", first.revision)
        assertEquals("8", second.revision)
        assertNotEquals(first.requestId, second.requestId)
        assertFalse(fake.exists)
    }

    @Test fun aStaleGenerationIsRetriedOnceToo() = host({ staleGenerationTimes = 1 }) { fake, client, origin ->
        client.deleteSession(origin, "s1", "coder")
        val (first, second) = fake.writes.toList()
        assertEquals("3", first.generation)
        assertEquals("4", second.generation)
        assertFalse(fake.exists)
    }

    @Test fun aSecondStaleRevisionStopsWithAPlainMessage() = host({ staleRevisionTimes = 5 }) { fake, client, origin ->
        val error = failure { client.deleteSession(origin, "s1", "coder") }
        assertEquals("http_409", error.code)
        assertEquals(SessionWriteErrors.CHANGED, error.message)
        assertEquals("revision_conflict", error.rawDetail)
        assertEquals(2, fake.writes.size)
        assertTrue(fake.exists)
    }

    @Test fun aBusySessionIsNeverRetried() = host({ busy = true }) { fake, client, origin ->
        val error = failure { client.deleteSession(origin, "s1", "coder") }
        assertEquals(SessionWriteErrors.BUSY, error.message)
        assertEquals(1, fake.writes.size)
        assertEquals(1, fake.snapshots.size)
    }

    @Test fun anUnfinishedExecutionIsNotAStaleFenceAndIsNeverRetried() {
        host({ executionDetail = "unknown_execution" }) { fake, client, origin ->
            assertEquals(SessionWriteErrors.STILL_WORKING, failure { client.deleteSession(origin, "s1", "coder") }.message)
            assertEquals(1, fake.writes.size)
        }
        host({ executionDetail = "runtime_coordination_required" }) { fake, client, origin ->
            assertEquals(SessionWriteErrors.STILL_WORKING, failure { client.deleteSession(origin, "s1", "coder") }.message)
            assertEquals(1, fake.writes.size)
        }
    }

    @Test fun aColdRowTheHostCannotRestoreIsAnErrorNotADelete() = host({ coldRow = true }) { fake, client, origin ->
        // 404 on the DELETE while the snapshot still says the session exists: it was NOT deleted.
        val error = failure { client.deleteSession(origin, "s1", "coder") }
        assertEquals("http_404", error.code)
        assertEquals(SessionWriteErrors.COULDNT, error.message)
        assertTrue(fake.exists)
        assertEquals(2, fake.snapshots.size)
    }

    @Test fun aNotFoundIsAcceptedOnlyWhenAFreshSnapshotSaysTheSessionIsGone() = host({ vanishOnWrite = true }) { fake, client, origin ->
        client.deleteSession(origin, "s1", "coder")
        assertEquals(1, fake.writes.size)
        assertFalse(fake.exists)
    }

    @Test fun anUnknownProfileIsAFailureAndNeverADelete() = host({ unknownProfile = true }) { fake, client, origin ->
        val error = failure { client.deleteSession(origin, "s1", "coder") }
        assertEquals(SessionWriteErrors.UNREACHABLE, error.message)
        assertTrue(fake.writes.isEmpty())
        assertTrue(fake.exists)
    }

    @Test fun anOlderHostWithoutTheSnapshotRouteStillGetsAnUnfencedDeleteAndA404MeansGone() =
        host({ snapshotRoute = false; fenced = false }) { fake, client, origin ->
            client.deleteSession(origin, "s1", "coder")
            val write = fake.writes.single()
            assertNull(write.requestId)
            assertNull(write.revision)
            assertNull(write.generation)
            assertEquals("coder", write.profile)
            // The old host answers 404 for a session it no longer has: today's behaviour, still treated as deleted.
            client.deleteSession(origin, "s1", "coder")
            assertEquals(2, fake.writes.size)
        }

    @Test fun aProxyOrSpaPageInPlaceOfTheSnapshotIsAFailureNotAFallback() = host({ snapshotHtml404 = true }) { fake, client, origin ->
        val error = failure { client.deleteSession(origin, "s1", "coder") }
        assertEquals(SessionWriteErrors.UNREACHABLE, error.message)
        assertNotEquals(SessionWriteErrors.OUT_OF_SYNC, error.message)
        assertTrue("no unfenced write is ever sent", fake.writes.isEmpty())
    }

    @Test fun aSnapshotWithoutARevisionIsAFailureNotAFallback() = host({ snapshotBadBody = true }) { fake, client, origin ->
        val error = failure { client.updateSession(origin, session(), pinned = true) }
        assertEquals(SessionWriteErrors.UNREACHABLE, error.message)
        assertTrue(fake.writes.isEmpty())
    }

    @Test fun aFencedHostThatLacksTheSnapshotRouteReportsTheVersionMismatchInPlainWords() = host({ snapshotRoute = false }) { fake, client, origin ->
        val error = failure { client.deleteSession(origin, "s1", "coder") }
        assertEquals(SessionWriteErrors.OUT_OF_SYNC, error.message)
        assertTrue(error.rawDetail!!.startsWith("client_upgrade_required"))
        assertEquals(1, fake.writes.size)
    }

    // --- rename, pin, archive --------------------------------------------------------------------------------

    @Test fun renamePinAndArchiveCarryIntegerFenceNumbersAndTheProfileInTheBody() = host { fake, client, origin ->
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
            assertEquals("\"coder\"", write.body["profile"])
            assertEquals("coder", write.profile)
            assertFalse("the fence is numeric in the body", write.body["expected_revision"]!!.startsWith("\""))
            assertFalse(write.body["expected_generation"]!!.startsWith("\""))
        }
        assertEquals(3, fake.writes.map { it.requestId }.toSet().size)
        assertEquals("\"New name\"", fake.writes[0].body["title"])
    }

    @Test fun theQueryAndBodyCarryTheSameNumbers() = host { fake, client, origin ->
        client.updateSession(origin, session(), pinned = true)
        client.deleteSession(origin, "s1", "coder")
        val (patch, delete) = fake.writes.toList()
        assertEquals("3", patch.generation)
        assertEquals("the same generation, in a query this time", "3", delete.generation)
        assertEquals("8", delete.revision)
    }

    @Test fun renamingASessionTheHostLostSaysSoOnlyWhenTheSnapshotAgrees() = host({ exists = false }) { fake, client, origin ->
        val error = failure { client.updateSession(origin, session(), title = "x") }
        assertEquals(SessionWriteErrors.GONE, error.message)
        assertTrue(fake.writes.isEmpty())
    }

    @Test fun aRenameNotFoundWhileTheSnapshotSaysItExistsIsANeutralError() = host({ patch404 = true }) { fake, client, origin ->
        val error = failure { client.updateSession(origin, session(), title = "x") }
        assertEquals(SessionWriteErrors.COULDNT, error.message)
        assertNotEquals(SessionWriteErrors.GONE, error.message)
        assertTrue(fake.exists)
    }

    @Test fun aRenameNotFoundThatTheSnapshotConfirmsIsGone() = host({ vanishOnWrite = true }) { _, client, origin ->
        assertEquals(SessionWriteErrors.GONE, failure { client.updateSession(origin, session(), title = "x") }.message)
    }

    @Test fun aStaleRevisionOnRenameRetriesOnceThenSucceeds() = host({ staleRevisionTimes = 1 }) { fake, client, origin ->
        val updated = client.updateSession(origin, session(), title = "Renamed")
        assertEquals("Renamed", updated.title)
        assertEquals(2, fake.writes.size)
        assertNotEquals(fake.writes[0].requestId, fake.writes[1].requestId)
    }

    @Test fun theHostsOwnTitleRuleIsShownNotHiddenBehindARefreshHint() = host({ patch400 = "Title too long (80 chars, max 64)" }) { _, client, origin ->
        val error = failure { client.updateSession(origin, session(), title = "x".repeat(80)) }
        assertEquals("Title too long (80 chars, max 64)", error.message)
        assertEquals("Title too long (80 chars, max 64)", error.rawDetail)
    }

    @Test fun hostTextIsSanitisedBeforeItIsShown() {
        host({ patch400 = "Name \\u0007is\\nbad \\u0000" + "y".repeat(400) }) { _, client, origin ->
            val message = failure { client.updateSession(origin, session(), title = "x") }.message!!
            assertTrue(message, message.startsWith("Name is bad"))
            assertTrue(message.none { it.isISOControl() })
            assertTrue(message.length <= 160)
        }
        host({ patch400 = "see https://evil.example/x?token=1" }) { _, client, origin ->
            assertEquals(SessionWriteErrors.REJECTED, failure { client.updateSession(origin, session(), title = "x") }.message)
        }
        host({ patch400 = "invalid_params" }) { _, client, origin ->
            assertEquals(SessionWriteErrors.REJECTED, failure { client.updateSession(origin, session(), title = "x") }.message)
        }
    }

    @Test fun anUnmappedRefusalNeverShowsTheUrlTheRequestIdOrTheFence() = host({ rawErrorBody = """{"detail":[{"msg":"bad","loc":["query","x"]}]}""" }) { fake, client, origin ->
        val error = failure { client.deleteSession(origin, "s1", "coder") }
        assertEquals(SessionWriteErrors.GENERIC, error.message)
        listOf("request_id", "expected_revision", "expected_generation", "?", "/api/", "http", fake.writes.single().requestId!!, "coder").forEach {
            assertFalse("leaked '$it' in '${error.message}'", error.message!!.contains(it))
        }
        assertFalse("the diagnostic text has no query string either", error.rawDetail.orEmpty().contains("request_id"))
        assertFalse(error.rawDetail.orEmpty().contains("?"))
    }

    // --- uncertain outcomes -----------------------------------------------------------------------------------

    @Test fun aLostResponseBeforeTheHostCommittedIsReplayedWithTheSameRequestId() = host({ dropBeforeCommit = true }) { fake, client, origin ->
        val lost = runCatching { client.deleteSession(origin, "s1", "coder") }.exceptionOrNull()
        assertTrue(lost is IOException)
        assertTrue("the host did not commit it", fake.exists)
        client.deleteSession(origin, "s1", "coder")
        val (first, second) = fake.writes.toList()
        assertEquals("the fence is unchanged, so the same id is safe to replay", first.requestId, second.requestId)
        assertEquals(first.revision, second.revision)
        assertFalse(fake.exists)
    }

    @Test fun aCommittedDeleteWithALostResponseIsAlreadyGoneOnTheNextTry() = host({ dropAfterCommit = true }) { fake, client, origin ->
        assertTrue(runCatching { client.deleteSession(origin, "s1", "coder") }.exceptionOrNull() is IOException)
        assertFalse("the host did commit it", fake.exists)
        client.deleteSession(origin, "s1", "coder")
        assertEquals("no second write: the snapshot says the session is gone", 1, fake.writes.size)
    }

    @Test fun pinWithALostCommittedResponseThenUnpinThenPinEndsPinned() = host({ dropAfterCommit = true }) { fake, client, origin ->
        val s = session()
        assertTrue(runCatching { client.updateSession(origin, s, pinned = true) }.exceptionOrNull() is IOException)
        assertTrue(fake.pinned)
        client.updateSession(origin, s, pinned = false)
        assertFalse(fake.pinned)
        client.updateSession(origin, s, pinned = true)
        assertTrue("an old request id replayed here would be answered from its receipt and change nothing", fake.pinned)
        assertEquals(3, fake.writes.map { it.requestId }.toSet().size)
    }

    @Test fun renameBThenALostResponseThenRenameAThenBAgainEndsAsB() = host({ dropAfterCommit = true }) { fake, client, origin ->
        val s = session()
        assertTrue(runCatching { client.updateSession(origin, s, title = "B") }.exceptionOrNull() is IOException)
        assertEquals("B", fake.title)
        client.updateSession(origin, s, title = "A")
        assertEquals("A", fake.title)
        client.updateSession(origin, s, title = "B")
        assertEquals("B", fake.title)
        assertEquals(3, fake.writes.map { it.requestId }.toSet().size)
    }

    @Test fun aServerErrorBeforeTheCommitIsReplayedWithTheSameIdAndLaterOperationsGetTheirOwn() = host({ failNext = 503 to "storage_unavailable" }) { fake, client, origin ->
        val first = failure { client.deleteSession(origin, "s1", "coder") }
        assertEquals(SessionWriteErrors.UNAVAILABLE, first.message)
        client.deleteSession(origin, "s1", "coder")
        val ids = fake.writes.map { it.requestId }
        assertEquals(ids[0], ids[1])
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
        assertEquals(2, fake.writes.map { it.requestId }.toSet().size)
        assertEquals(2, fake.snapshots.size)
    }

    @Test fun theSameRequestIdWithDifferentDetailsIsRefusedAsAnAdmissionConflictInPlainWords() {
        assertEquals(SessionWriteErrors.ADMISSION, SessionWriteErrors.plain(DashboardException("http_409", "admission_conflict")).message)
        assertEquals(SessionWriteErrors.STILL_WORKING, SessionWriteErrors.plain(DashboardException("http_409", "unknown_execution")).message)
    }

    @Test fun anExpiredPendingWriteIsNotReplayedAndTheClockRunsFromTheFirstFailure() {
        var clock = 0L
        val pending = PendingWrites(now = { clock }, ttlMs = 1_000, max = 3)
        val fence = SessionFence(1, 2)
        pending.remember("s", "pin", "id-1", fence)
        clock = 800
        pending.remember("s", "pin", "id-1", fence) // the same attempt failing again does not extend its life
        clock = 1_200
        assertNull(pending.take("s", "pin", fence))
        pending.remember("s", "pin", "id-2", fence)
        assertEquals("id-2", pending.take("s", "pin", fence))
        assertNull("taking removes", pending.take("s", "pin", fence))
    }

    @Test fun aPendingWriteIsOnlyReplayedWhileTheLiveFenceStillMatches() {
        val pending = PendingWrites()
        pending.remember("s", "pin", "id-1", SessionFence(7, 3))
        assertNull("the revision moved on", pending.take("s", "pin", SessionFence(8, 3)))
        pending.remember("s", "pin", "id-2", SessionFence(7, 3))
        assertNull("the generation moved on", pending.take("s", "pin", SessionFence(7, 4)))
        pending.remember("s", "pin", "id-3", SessionFence(7, 3))
        assertEquals("id-3", pending.take("s", "pin", SessionFence(7, 3)))
    }

    @Test fun anySuccessForgetsEveryPendingOperationOfThatSessionOnly() {
        val pending = PendingWrites()
        val fence = SessionFence(1, 1)
        pending.remember("s1", "pin", "a", fence)
        pending.remember("s1", "rename", "b", fence)
        pending.remember("s2", "pin", "c", fence)
        pending.clear("s1")
        assertNull(pending.take("s1", "pin", fence))
        assertNull(pending.take("s1", "rename", fence))
        assertEquals("c", pending.take("s2", "pin", fence))
    }

    @Test fun pendingWritesAreBounded() {
        val pending = PendingWrites(max = 2)
        val fence = SessionFence(1, 1)
        listOf("a", "b", "c").forEach { pending.remember(it, "pin", "id-$it", fence) }
        assertEquals(2, pending.size())
        assertNull(pending.take("a", "pin", fence))
        assertEquals("id-c", pending.take("c", "pin", fence))
    }

    // --- parsing and wording -----------------------------------------------------------------------------------

    @Test fun theSnapshotIsParsedForEveryShapeTheHostCanSend() {
        val present = FenceRead.parse("""{"exists":true,"runtime_revision":12,"runtime_generation":3}""") as FenceRead.Present
        assertEquals(12L, present.fence.revision)
        assertEquals(3L, present.fence.generation)
        assertTrue(present.fence.bodyFields("rid").contains("\"expected_generation\":3"))
        assertEquals(mapOf("request_id" to "rid", "expected_revision" to "12", "expected_generation" to "3"), present.fence.query("rid"))
        assertEquals(3L, (FenceRead.parse("""{"exists":true,"runtime_revision":1,"runtime_generation":"3"}""") as FenceRead.Present).fence.generation)
        assertNull((FenceRead.parse("""{"exists":true,"runtime_revision":0,"runtime_generation":null}""") as FenceRead.Present).fence.generation)
        assertTrue(FenceRead.parse("""{"exists":false,"runtime_revision":0,"runtime_generation":null}""") === FenceRead.Absent)
        assertNull(FenceRead.parse("""{"session_id":"s"}"""))
        assertNull(FenceRead.parse("""{"exists":true,"runtime_revision":"abc"}"""))
        assertNull(FenceRead.parse("<html>nope</html>"))
        assertNull(FenceRead.parse(""))
    }

    @Test fun onlyTheHostsOwnRouteMissingAnswerMeansAnOlderHost() {
        assertTrue(FenceRead.routeMissing(DashboardException("http_404", "Not Found")))
        assertTrue(FenceRead.routeMissing(DashboardException("http_405", "Method Not Allowed")))
        assertFalse(FenceRead.routeMissing(DashboardException("http_404", "http 404 · /api/sessions/s1/mutation-snapshot")))
        assertFalse(FenceRead.routeMissing(DashboardException("http_404", "unknown_profile")))
        assertFalse(FenceRead.routeMissing(DashboardException("http_501", "Not Found")))
    }

    @Test fun everyKnownRefusalReadsInPlainWords() {
        fun plain(code: String, detail: String) = SessionWriteErrors.plain(DashboardException(code, detail))
        assertEquals(SessionWriteErrors.OUT_OF_SYNC, plain("http_409", "client_upgrade_required: this app is out of sync (different versions)").message)
        assertEquals(SessionWriteErrors.OUT_OF_SYNC, plain("http_409", "mutation_identity_required").message)
        assertEquals(SessionWriteErrors.BUSY, plain("http_409", "session_busy").message)
        assertEquals(SessionWriteErrors.CHANGED, plain("http_409", "revision_conflict").message)
        assertEquals(SessionWriteErrors.FORBIDDEN, plain("http_403", "permission_denied").message)
        assertEquals(SessionWriteErrors.SIGN_IN, plain("http_401", "unauthorized").message)
        assertEquals(SessionWriteErrors.COULDNT, plain("http_404", "not_found").message)
        assertEquals(SessionWriteErrors.REJECTED, plain("http_400", "invalid_params").message)
        assertEquals(SessionWriteErrors.UNAVAILABLE, plain("http_503", "runtime_draining").message)
        assertEquals(SessionWriteErrors.GENERIC, plain("http_422", "http 422 · /api/sessions/s1").message)
        val untouched = DashboardException("host_dashboard_down", "start hermes dashboard on lab")
        assertTrue(SessionWriteErrors.plain(untouched) === untouched)
        val already = SessionWriteErrors.plain(DashboardException("http_409", "revision_conflict"))
        assertTrue("mapping twice changes nothing", SessionWriteErrors.plain(already) === already)
    }

    @Test fun plainMessagesNeverLeakIdsProfilesAddressesOrCodes() {
        val all = listOf(SessionWriteErrors.OUT_OF_SYNC, SessionWriteErrors.BUSY, SessionWriteErrors.STILL_WORKING, SessionWriteErrors.ADMISSION,
            SessionWriteErrors.CHANGED, SessionWriteErrors.FORBIDDEN, SessionWriteErrors.SIGN_IN, SessionWriteErrors.GONE, SessionWriteErrors.COULDNT,
            SessionWriteErrors.REJECTED, SessionWriteErrors.UNAVAILABLE, SessionWriteErrors.UNREACHABLE, SessionWriteErrors.GENERIC)
        all.forEach { text ->
            assertFalse(text, Regex("""(?i)https?://|\b4\d\d\b|\b5\d\d\b|http_|[a-z]+_[a-z]+""").containsMatchIn(text))
            assertTrue(text, text.first().isUpperCase() && text.endsWith("."))
        }
    }

    @Test fun theOriginalStatusCodeStaysMachineReadable() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"session_id":"s9","exists":true,"runtime_revision":1,"runtime_generation":2}"""))
            server.enqueue(MockResponse().setResponseCode(403).setBody("""{"detail":"profile_mismatch"}"""))
            val error = failure { DashboardClient(OkHttpClient()).deleteSession(server.url("/").toString().trimEnd('/'), "s9", "coder") }
            assertEquals("http_403", error.code)
            assertEquals(SessionWriteErrors.FORBIDDEN, error.message)
            assertFalse(error.message!!.contains("s9"))
            assertFalse(error.message!!.contains("coder"))
            assertEquals("profile_mismatch", error.rawDetail)
        }
    }
}
