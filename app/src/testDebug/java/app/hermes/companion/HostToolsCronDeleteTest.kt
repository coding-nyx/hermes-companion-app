package app.hermes.companion

import app.hermes.companion.data.local.OperatorCredStore
import app.hermes.companion.data.remote.DashboardClient
import app.hermes.companion.data.remote.HostClientPool
import app.hermes.companion.model.CronJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The controller against a local mock host: no real host is ever contacted. It checks the part the
 * screen cannot: a row leaves the list only after the host confirms, and only that row.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = android.app.Application::class)
class HostToolsCronDeleteTest {
    private val daily = CronJob("daily", "Daily summary")
    private val weekly = CronJob("weekly", "Weekly review")
    private val listJson = { jobs: List<String> -> jobs.joinToString(prefix = "[", postfix = "]") { """{"id":"$it","name":"$it"}""" } }

    private class Rig(val server: MockWebServer, val state: MutableStateFlow<CompanionState>, val controller: HostToolsController)

    private fun withRig(host: (RecordedRequest) -> MockResponse, body: (Rig) -> Unit) {
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = host(request)
            }
            val origin = server.url("/").toString().trimEnd('/')
            val state = MutableStateFlow(CompanionState(origin = origin, cronJobs = listOf(daily, weekly), cronLoading = false))
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val creds = OperatorCredStore(RuntimeEnvironment.getApplication().getSharedPreferences("operator-test", 0))
            val controller = HostToolsController(HostClientPool { DashboardClient() }, creds, state, scope) {}
            try { body(Rig(server, state, controller)) } finally { scope.cancel() }
        }
    }

    private fun Rig.await(condition: (CompanionState) -> Boolean) = runBlocking { withTimeout(10_000) { state.first(condition) } }
    private fun requestsOf(server: MockWebServer) = generateSequence { server.takeRequest(100, TimeUnit.MILLISECONDS) }.map { "${it.method} ${it.path}" }.toList()

    private fun answering(delete: MockResponse, list: MockResponse = MockResponse().setBody(listJson(listOf("daily", "weekly")))): (RecordedRequest) -> MockResponse =
        { if (it.method == "DELETE") delete else list }

    @Test fun aConfirmedDeleteRemovesOnlyThatRowAndSendsNoRefresh() = withRig(answering(MockResponse().setBody("""{"ok":true}"""))) { rig ->
        rig.controller.deleteCronJob("daily")
        val done = rig.await { !it.cronLoading && it.cronJobs.size == 1 }
        assertEquals(listOf(weekly), done.cronJobs)
        assertNull(done.cronDeleteFailure)
        assertEquals(listOf("DELETE /api/cron/jobs/daily"), requestsOf(rig.server))
    }

    @Test fun theRowIsNotRemovedBeforeTheHostAnswersAndTheButtonsAreDisabledMeanwhile() {
        val release = CountDownLatch(1)
        withRig({ if (it.method == "DELETE") { check(release.await(10, TimeUnit.SECONDS)); MockResponse().setBody("{}") } else MockResponse().setBody("[]") }) { rig ->
            rig.controller.deleteCronJob("daily")
            val pending = rig.await { it.cronLoading }
            assertEquals("still listed while the host has not answered", listOf(daily, weekly), pending.cronJobs)
            release.countDown()
            assertEquals(listOf(weekly), rig.await { !it.cronLoading }.cronJobs)
        }
    }

    @Test fun aServerErrorKeepsEveryScheduleAndSaysItCanBeTriedAgain() = withRig(answering(MockResponse().setResponseCode(500).setBody("""{"error":"boom"}"""))) { rig ->
        rig.controller.deleteCronJob("daily")
        val done = rig.await { !it.cronLoading && it.cronDeleteFailure != null }
        assertEquals(listOf(daily, weekly), done.cronJobs)
        assertEquals(CronDeleteFailure("daily", CRON_DELETE_FAILED), done.cronDeleteFailure)
    }

    @Test fun aHostThatRefusesTheMethodIsReportedAsUnableToDelete() = withRig(answering(MockResponse().setResponseCode(405))) { rig ->
        rig.controller.deleteCronJob("daily")
        val done = rig.await { !it.cronLoading && it.cronDeleteFailure != null }
        assertEquals(listOf(daily, weekly), done.cronJobs)
        assertEquals(CronDeleteFailure("daily", CRON_DELETE_UNSUPPORTED), done.cronDeleteFailure)
    }

    @Test fun a404ForAScheduleThatIsNoLongerOnTheHostCountsAsDeleted() =
        withRig(answering(MockResponse().setResponseCode(404).setBody("""{"detail":"Job not found"}"""), MockResponse().setBody(listJson(listOf("weekly"))))) { rig ->
            rig.controller.deleteCronJob("daily")
            val done = rig.await { !it.cronLoading && it.cronJobs.size == 1 }
            assertEquals(listOf(weekly), done.cronJobs)
            assertNull(done.cronDeleteFailure)
        }

    @Test fun a404WhileTheScheduleIsStillListedMeansTheHostHasNoDeleteRoute() =
        withRig(answering(MockResponse().setResponseCode(404).setBody("""{"detail":"Not Found"}"""))) { rig ->
            rig.controller.deleteCronJob("daily")
            val done = rig.await { !it.cronLoading && it.cronDeleteFailure != null }
            assertEquals(listOf(daily, weekly), done.cronJobs)
            assertEquals(CRON_DELETE_UNSUPPORTED, done.cronDeleteFailure?.message)
        }

    @Test fun a404ThatCannotBeCheckedIsAFailureAndKeepsTheList() =
        withRig(answering(MockResponse().setResponseCode(404), MockResponse().setResponseCode(500))) { rig ->
            rig.controller.deleteCronJob("daily")
            val done = rig.await { !it.cronLoading && it.cronDeleteFailure != null }
            assertEquals(listOf(daily, weekly), done.cronJobs)
            assertEquals(CRON_DELETE_FAILED, done.cronDeleteFailure?.message)
        }

    @Test fun anEarlierRefreshWarningSurvivesASuccessfulDelete() = withRig(answering(MockResponse().setBody("{}"))) { rig ->
        rig.state.value = rig.state.value.copy(cronError = REFRESH_FAILED_KEPT)
        rig.controller.deleteCronJob("weekly")
        val done = rig.await { !it.cronLoading && it.cronJobs.size == 1 }
        assertEquals(REFRESH_FAILED_KEPT, done.cronError)
        assertEquals(listOf(daily), done.cronJobs)
    }

    @Test fun aNewAttemptClearsTheEarlierFailure() = withRig(answering(MockResponse().setBody("{}"))) { rig ->
        rig.state.value = rig.state.value.copy(cronDeleteFailure = CronDeleteFailure("daily", CRON_DELETE_FAILED))
        rig.controller.deleteCronJob("daily")
        val done = rig.await { !it.cronLoading && it.cronJobs.size == 1 }
        assertNull(done.cronDeleteFailure)
        assertFalse(done.cronLoading)
        assertTrue(done.cronJobs.none { it.id == "daily" })
    }
}
