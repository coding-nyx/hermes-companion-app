package app.hermes.companion

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import app.hermes.companion.design.CompanionTheme
import app.hermes.companion.model.CronJob
import app.hermes.companion.reminders.RemindersScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Deleting a schedule is destructive, so it is always behind a confirmation and never optimistic. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = android.app.Application::class, qualifiers = "w360dp-h780dp-notnight-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SchedulesDeleteScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val daily = CronJob("daily", "Daily summary", scheduleDisplay = "Every weekday at 09:00", prompt = "Summarise my inbox.")
    private val weekly = CronJob("weekly", "Weekly review", scheduleDisplay = "Every Friday at 18:00", enabled = false)
    private val deleted = mutableListOf<String>()
    private var jobs by mutableStateOf(listOf(daily, weekly))
    private var loading by mutableStateOf(false)
    private var failure by mutableStateOf<CronDeleteFailure?>(null)

    private fun mount(onDelete: (String) -> Unit = { deleted += it }) {
        rule.setContent { CompanionTheme {
            RemindersScreen(jobs, loading, {}, {}, { _, _ -> }, onDeleteJob = onDelete, deleteFailure = failure)
        } }
    }

    private fun openSchedule(id: String) {
        rule.onNodeWithTag("reminders.job.$id").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("reminders.detail").assertIsDisplayed()
    }

    private fun tapDelete() {
        rule.onNodeWithTag("reminders.delete").performScrollTo().performClick()
        rule.waitForIdle()
    }

    @Test fun theDetailSheetOffersDeleteScheduleBelowRunNow() {
        mount(); openSchedule("daily")
        rule.onNodeWithTag("reminders.run").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("reminders.delete").performScrollTo().assertIsDisplayed().assertIsEnabled()
        rule.onNodeWithText("Delete schedule").assertExists()
        val run = rule.onNodeWithTag("reminders.run").fetchSemanticsNode().boundsInRoot.top
        val del = rule.onNodeWithTag("reminders.delete").fetchSemanticsNode().boundsInRoot.top
        assertTrue("Delete schedule must sit below Run now", del > run)
    }

    @Test fun nothingIsDeletedUntilTheConfirmationIsAccepted() {
        mount(); openSchedule("daily"); tapDelete()
        rule.onNodeWithTag("reminders.delete.dialog").assertIsDisplayed()
        assertTrue("opening the dialog must not delete", deleted.isEmpty())
    }

    @Test fun theConfirmationNamesTheScheduleAndSaysItCannotBeUndone() {
        mount(); openSchedule("weekly"); tapDelete()
        rule.onNodeWithText("Delete this schedule?").assertIsDisplayed()
        rule.onNodeWithText("“Weekly review” will stop running and be removed from this host. This can’t be undone.").assertIsDisplayed()
        rule.onNodeWithTag("reminders.delete.confirm").assertIsDisplayed().assertHasClickAction()
        rule.onNodeWithTag("reminders.delete.cancel").assertIsDisplayed().assertHasClickAction()
    }

    @Test fun cancelDoesNothingAndLeavesTheSheetOpen() {
        mount(); openSchedule("daily"); tapDelete()
        rule.onNodeWithTag("reminders.delete.cancel").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("reminders.delete.dialog").assertDoesNotExist()
        rule.onNodeWithTag("reminders.detail").assertIsDisplayed()
        assertTrue(deleted.isEmpty())
    }

    @Test fun confirmDeletesExactlyTheOpenSchedule() {
        mount(); openSchedule("weekly"); tapDelete()
        rule.onNodeWithTag("reminders.delete.confirm").performClick()
        rule.waitForIdle()
        assertEquals(listOf("weekly"), deleted)
        rule.onNodeWithTag("reminders.delete.dialog").assertDoesNotExist()
    }

    @Test fun theScheduleStaysOnScreenUntilTheHostConfirmsAndThenTheSheetClosesAndTheListKeepsTheRest() {
        mount(onDelete = { deleted += it })
        openSchedule("daily"); tapDelete()
        rule.onNodeWithTag("reminders.delete.confirm").performClick()
        rule.waitForIdle()
        // The request was sent, but the host has not answered: nothing has been removed yet.
        rule.onNodeWithTag("reminders.detail").assertIsDisplayed()
        rule.onNodeWithTag("reminders.job.daily").assertExists()
        // The host confirms: that one row leaves, the sheet closes, the other schedule is untouched.
        rule.runOnIdle { jobs = jobs.filterNot { it.id == "daily" } }
        rule.waitForIdle()
        rule.onNodeWithTag("reminders.detail").assertDoesNotExist()
        rule.onNodeWithTag("reminders.job.daily").assertDoesNotExist()
        rule.onNodeWithTag("reminders.job.weekly").assertIsDisplayed()
    }

    @Test fun theButtonIsDisabledWhileAnythingIsLoadingSoASecondDeleteCannotBeSent() {
        loading = true
        mount(); openSchedule("daily")
        rule.onNodeWithTag("reminders.delete").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithTag("reminders.toggle").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithTag("reminders.run").performScrollTo().assertIsNotEnabled()
    }

    @Test fun aFailedDeleteShowsItsMessageInsideThatSchedulesSheetAndKeepsTheSchedule() {
        failure = CronDeleteFailure("daily", CRON_DELETE_FAILED)
        mount(); openSchedule("daily")
        rule.onNodeWithTag("reminders.delete.error").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Couldn’t delete this schedule. Try again.").assertExists()
        rule.onNodeWithTag("reminders.delete").performScrollTo().assertIsEnabled()
    }

    @Test fun aHostThatCannotDeleteSaysSo() {
        failure = CronDeleteFailure("daily", CRON_DELETE_UNSUPPORTED)
        mount(); openSchedule("daily")
        rule.onNodeWithText("This host can’t delete schedules.").performScrollTo().assertIsDisplayed()
    }

    @Test fun aFailureForAnotherScheduleIsNotShownHere() {
        failure = CronDeleteFailure("weekly", CRON_DELETE_FAILED)
        mount(); openSchedule("daily")
        rule.onNodeWithTag("reminders.delete.error").assertDoesNotExist()
    }

    @Test fun theDeleteButtonAndDialogButtonsMeetTheTouchTargetMinimum() {
        mount(); openSchedule("daily")
        val density = rule.density.density
        val del = rule.onNodeWithTag("reminders.delete").performScrollTo().fetchSemanticsNode().size
        assertTrue("Delete schedule is ${del.height / density} dp tall", del.height / density >= 47.5f)
        tapDelete()
        for (tag in listOf("reminders.delete.confirm", "reminders.delete.cancel")) {
            val size = rule.onNodeWithTag(tag).fetchSemanticsNode().size
            assertTrue("$tag is ${size.height / density} dp tall", size.height / density >= 47.5f)
        }
    }
}
