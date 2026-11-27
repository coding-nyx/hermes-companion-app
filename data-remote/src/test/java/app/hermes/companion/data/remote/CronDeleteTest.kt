package app.hermes.companion.data.remote

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/** Local fixtures only: nothing here talks to a real host. */
class CronDeleteTest {
    private fun delete(respond: MockResponse?, jobId: String = "daily"): Pair<CronDeleteResult, okhttp3.mockwebserver.RecordedRequest?> = runBlocking {
        MockWebServer().use { server ->
            if (respond != null) server.enqueue(respond)
            val origin = server.url("/").toString().trimEnd('/')
            val api = DashboardClient().apply { bindOrigin(origin) }
            val result = api.deleteCronJob(origin, jobId)
            result to server.takeRequest(200, TimeUnit.MILLISECONDS)
        }
    }

    @Test fun aSuccessfulDeleteIsDeletedAndUsesTheDeleteVerb() {
        val (result, request) = delete(MockResponse().setBody("""{"ok":true}"""))
        assertEquals(CronDeleteResult.Deleted, result)
        assertEquals("DELETE", request?.method)
        assertEquals("/api/cron/jobs/daily", request?.path)
    }

    @Test fun anEmptyNoContentAnswerCountsAsDeleted() {
        assertEquals(CronDeleteResult.Deleted, delete(MockResponse().setResponseCode(204)).first)
    }

    @Test fun a404IsNotAVerdictItIsLeftToTheCallerToCheckTheList() {
        // The host says 404 for a missing job and for a host with no route, so the client must not guess.
        assertEquals(CronDeleteResult.NotFound, delete(MockResponse().setResponseCode(404).setBody("""{"detail":"Not Found"}""")).first)
        assertEquals(CronDeleteResult.NotFound, delete(MockResponse().setResponseCode(404).setBody("""{"detail":"Job not found"}""")).first)
    }

    @Test fun aHostThatRefusesTheMethodIsUnsupported() {
        assertEquals(CronDeleteResult.Unsupported, delete(MockResponse().setResponseCode(405)).first)
        assertEquals(CronDeleteResult.Unsupported, delete(MockResponse().setResponseCode(501)).first)
    }

    @Test fun serverAndAuthenticationFailuresAreFailedWithTheirStatusCode() {
        val server = delete(MockResponse().setResponseCode(500).setBody("""{"error":"boom"}""")).first as CronDeleteResult.Failed
        assertEquals("http_500", server.code)
        assertEquals("boom", server.message)
        assertEquals("http_401", (delete(MockResponse().setResponseCode(401).setBody("""{"error":"unauthorized"}""")).first as CronDeleteResult.Failed).code)
    }

    @Test fun aDeadNetworkIsFailedNotAnException() = runBlocking {
        val origin = MockWebServer().use { server -> server.start(); server.url("/").toString().trimEnd('/') }
        val result = DashboardClient().apply { bindOrigin(origin) }.deleteCronJob(origin, "daily")
        assertTrue("expected Failed, got $result", result is CronDeleteResult.Failed)
        assertEquals("network", (result as CronDeleteResult.Failed).code)
    }

    @Test fun theJobIdIsOnePercentEncodedPathSegment() {
        val (_, request) = delete(MockResponse().setBody("{}"), jobId = "team a/b c?x=1#y")
        // Slash, space, question mark and hash must not split the path or start a query.
        assertEquals("/api/cron/jobs/team%20a%2Fb%20c%3Fx%3D1%23y", request?.path)
    }
}
