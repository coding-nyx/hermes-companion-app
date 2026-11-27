package app.hermes.companion

import app.hermes.companion.data.remote.CronDeleteResult
import app.hermes.companion.model.CronJob
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CronDeleteTest {
    private val daily = CronJob("daily", "Daily summary")
    private val weekly = CronJob("weekly", "Weekly review")
    private val state = CompanionState(cronJobs = listOf(daily, weekly), cronLoading = true, cronError = REFRESH_FAILED_KEPT)

    private fun outcome(result: CronDeleteResult, listed: List<CronJob>?, rereads: IntArray = IntArray(1)) = runBlocking {
        cronDeleteOutcome(result, "daily") { rereads[0]++; listed }
    }

    // ---- what the host said ----

    @Test fun aConfirmedDeleteIsDeletedAndNeverReReadsTheList() {
        val rereads = IntArray(1)
        assertEquals(CronDeleteOutcome.DELETED, outcome(CronDeleteResult.Deleted, listOf(daily), rereads))
        assertEquals(0, rereads[0])
    }

    @Test fun anUnsupportedOrFailedAnswerIsNeverReReadAndKeepsItsMeaning() {
        val rereads = IntArray(1)
        assertEquals(CronDeleteOutcome.UNSUPPORTED, outcome(CronDeleteResult.Unsupported, null, rereads))
        assertEquals(CronDeleteOutcome.FAILED, outcome(CronDeleteResult.Failed("http_500", "boom"), null, rereads))
        assertEquals(0, rereads[0])
    }

    @Test fun a404WhereTheScheduleIsNoLongerListedMeansItIsAlreadyGone() {
        assertEquals(CronDeleteOutcome.DELETED, outcome(CronDeleteResult.NotFound, listOf(weekly)))
        assertEquals(CronDeleteOutcome.DELETED, outcome(CronDeleteResult.NotFound, emptyList()))
    }

    @Test fun a404WhereTheScheduleIsStillListedMeansTheHostHasNoDeleteRoute() {
        assertEquals(CronDeleteOutcome.UNSUPPORTED, outcome(CronDeleteResult.NotFound, listOf(daily, weekly)))
    }

    @Test fun a404ThatCannotBeCheckedIsAFailureNotAGuess() {
        assertEquals(CronDeleteOutcome.FAILED, outcome(CronDeleteResult.NotFound, null))
    }

    // ---- what the screen state does with it ----

    @Test fun onlyTheConfirmedScheduleLeavesTheListAndTheRefreshWarningStays() {
        val after = state.withCronDeleteOutcome("daily", CronDeleteOutcome.DELETED)
        assertEquals(listOf(weekly), after.cronJobs)
        assertEquals(false, after.cronLoading)
        assertEquals(REFRESH_FAILED_KEPT, after.cronError)
        assertNull(after.cronDeleteFailure)
    }

    @Test fun anUnsupportedHostKeepsEverythingAndSaysSo() {
        val after = state.withCronDeleteOutcome("daily", CronDeleteOutcome.UNSUPPORTED)
        assertEquals(listOf(daily, weekly), after.cronJobs)
        assertEquals(CronDeleteFailure("daily", "This host can’t delete schedules."), after.cronDeleteFailure)
        assertEquals(false, after.cronLoading)
    }

    @Test fun aFailedDeleteKeepsEverythingAndSaysItCanBeTriedAgain() {
        val after = state.withCronDeleteOutcome("weekly", CronDeleteOutcome.FAILED)
        assertEquals(listOf(daily, weekly), after.cronJobs)
        assertEquals(CronDeleteFailure("weekly", "Couldn’t delete this schedule. Try again."), after.cronDeleteFailure)
    }

    @Test fun deletingAnIdThatIsNotListedChangesNothingElse() {
        assertEquals(listOf(daily, weekly), state.withCronDeleteOutcome("ghost", CronDeleteOutcome.DELETED).cronJobs)
    }
}
