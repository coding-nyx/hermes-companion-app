package app.hermes.companion

import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.hermes.companion.design.CompanionColor
import app.hermes.companion.design.CompanionTheme
import app.hermes.companion.domain.GatewayBook
import app.hermes.companion.gateway.HermesSoftwareSection
import app.hermes.companion.gateway.HermesUpdateActions
import app.hermes.companion.model.CompanionAvailability
import app.hermes.companion.model.HermesUpdateUi
import app.hermes.companion.model.PairingPhase
import app.hermes.companion.model.SavedGateway
import app.hermes.companion.model.UpdateCommit
import app.hermes.companion.model.UpdateNotice
import app.hermes.companion.model.UpdateNoticeCommand
import app.hermes.companion.model.UpdateProbeItem
import app.hermes.companion.model.UpdateProbeReport
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Fixtures only. Behaviour of the Software section on a host screen, plus captures to build/reports/update/ for design review. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = android.app.Application::class, qualifiers = "w360dp-h780dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HermesUpdateRenderTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private var ui by mutableStateOf<HermesUpdateUi>(HermesUpdateUi.Unknown)
    private var busy by mutableStateOf<String?>(null)
    private val calls = mutableListOf<String>()
    private var origin by mutableStateOf("https://lab.example:9119")
    private val nowMs = 1_800_000_000_000L
    private val day = 24L * 60 * 60 * 1000
    private val actions = HermesUpdateActions(onCheck = { calls += "check" }, onUpdate = { calls += "update $it" }, onDismiss = { calls += "dismiss" })

    private val available = HermesUpdateUi.Available("0.22.5", 3, "Fix cron drift when the host clock changes",
        listOf(UpdateCommit("a1", "Fix cron drift when the host clock changes")), 0L)
    private val allOk = UpdateProbeReport(listOf(
        UpdateProbeItem("status", "Host status", UpdateProbeItem.Result.OK), UpdateProbeItem("schedules", "Schedules", UpdateProbeItem.Result.OK)))
    private val problems = UpdateProbeReport(listOf(
        UpdateProbeItem("status", "Host status", UpdateProbeItem.Result.OK),
        UpdateProbeItem("schedules", "Schedules", UpdateProbeItem.Result.FAILED, "This version of Hermes doesn't offer it."),
        UpdateProbeItem("voice", "Voice settings", UpdateProbeItem.Result.FAILED, "Couldn't reach the host.")))

    private val sha = "3f9c2a1b7d8e4f5a6b7c8d9e0f1a2b3c4d5e6f70"
    /** What the host's autostash notice becomes: the sentence, then each git command on its own line. */
    private val stashNotice = UpdateNotice("stashed 2 local modification(s) and did NOT restore them. Stash ref stash@{0} ($sha).", listOf(
        UpdateNoticeCommand("Review with", "git stash show --stat $sha"), UpdateNoticeCommand("Re-apply with", "git stash show -p $sha | git apply --3way")))

    private val gallery = linkedMapOf<String, HermesUpdateUi>(
        "unknown" to HermesUpdateUi.Unknown,
        "checking" to HermesUpdateUi.Checking(),
        "uptodate" to HermesUpdateUi.UpToDate("0.22.5", 0L),
        "available" to available,
        "cantcheck" to HermesUpdateUi.CantCheck("Couldn't reach this host."),
        "managed" to HermesUpdateUi.ManagedElsewhere("0.22.5", "Hermes runs in Docker. Pull the new image and restart the container.", "docker compose pull", false),
        "managed-behind" to HermesUpdateUi.ManagedElsewhere("0.22.5", "Update Hermes on the computer that runs it.", "hermes update", true),
        "updating" to HermesUpdateUi.Updating("a1", "Installing 12 packages", false, true, 0L),
        "updating-reconnecting" to HermesUpdateUi.Updating("a1", "Restarting services", true, true, 0L),
        "updating-nolog" to HermesUpdateUi.Updating("a1", "Hermes is updating. This host can't show progress, so Companion will wait and check.", true, false, 0L),
        "updated-probing" to HermesUpdateUi.Updated("0.23.0", true, null),
        "updated-ok" to HermesUpdateUi.Updated("0.23.0", false, allOk),
        "updated-problems" to HermesUpdateUi.Updated("0.23.0", false, problems),
        "failed" to HermesUpdateUi.Failed("Merge conflict in cron/jobs.py", listOf("Fetching…", "Merge conflict in cron/jobs.py", "Aborting update"), "hermes update"),
        "interrupted" to HermesUpdateUi.Failed("The update was interrupted.", listOf("Fetching…", "Installing 12 packages"), "hermes update"),
        "partial" to HermesUpdateUi.Updated("0.23.0", false, allOk, listOf(UpdateNotice("Restart the gateway to finish."), UpdateNotice("Re-enable the Companion add-on for the ash profile."))),
        "partial-stash" to HermesUpdateUi.Updated("0.23.0", false, allOk, listOf(stashNotice)),
        "updated-noversion" to HermesUpdateUi.Updated("", false, allOk),
        "unconfirmed" to HermesUpdateUi.Unconfirmed(0L),
        "unconfirmed-stopped" to HermesUpdateUi.Unconfirmed(0L, stopped = true),
        "rollback" to available.copy(behind = -1, rollbackTo = "0.22.9", message = "0.23.1 was withdrawn. Updating moves Hermes back."),
        "held" to available.copy(held = true, message = "Held back by the host until the next release."),
        "steward" to HermesUpdateUi.ManagedElsewhere("0.22.5", "Updates come from the desktop app. Manage updates from within the desktop app", "", false),
        "commitbuild" to HermesUpdateUi.ManagedElsewhere("0.22.5", "This is a commit build. Reinstall Hermes to update it.", "", false),
        "stale" to available.copy(checkedAtMs = nowMs - 3 * day),
    )

    private fun mountSection(font: Float = 1f, dark: Boolean = false) {
        org.robolectric.RuntimeEnvironment.setFontScale(font)
        rule.activity.actionBar?.hide()
        rule.setContent { CompanionTheme {
            CompositionLocalProvider(LocalDensity provides Density(2f, font)) {
                Box(Modifier.fillMaxSize().background(CompanionColor.Void).padding(horizontal = 16.dp, vertical = 12.dp).verticalScroll(rememberScrollState())) {
                    HermesSoftwareSection(ui, "Primary Host", busy, actions, origin = origin, nowMs = nowMs)
                }
            }
        } }
        rule.mainClock.advanceTimeBy(500)
    }
    @After fun restoreFontScale() { org.robolectric.RuntimeEnvironment.setFontScale(1f) }

    private fun show(state: HermesUpdateUi) { rule.runOnIdle { ui = state }; rule.mainClock.advanceTimeBy(300) }
    private fun makeBusy(reason: String?) { rule.runOnIdle { busy = reason } }

    private fun capture(name: String) {
        rule.mainClock.advanceTimeBy(600)
        val decor = rule.activity.window.decorView
        val bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
        rule.runOnIdle {
            val canvas = Canvas(bitmap)
            val windows = android.view.inspector.WindowInspector.getGlobalWindowViews().filter { it.isShown && it.width > 0 && it.height > 0 }
            if (windows.isEmpty()) decor.draw(canvas) else windows.forEach { it.draw(canvas) }
        }
        val file = File("build/reports/update/$name.png")
        file.parentFile?.mkdirs()
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    private fun click(tag: String) { rule.onNodeWithTag(tag).performClick(); rule.mainClock.advanceTimeBy(300) }

    // ---- behaviour ----

    @Test fun everyStateShowsItsOwnPlainWords() {
        mountSection()
        val expectations = mapOf(
            "unknown" to ("update.state.unknown" to "hasn't checked"), "uptodate" to ("update.state.uptodate" to "Hermes is up to date"),
            "available" to ("update.state.available" to "Update available"), "cantcheck" to ("update.state.cantcheck" to "Couldn't check for updates"),
            "managed" to ("update.state.managed" to "Updates are handled elsewhere"), "managed-behind" to ("update.state.managed" to "Update available"),
            "updating" to ("update.state.updating" to "Updating Hermes"), "updated-ok" to ("update.state.updated" to "Hermes updated to 0.23.0"),
            "failed" to ("update.state.failed" to "The update didn't finish"),
        )
        expectations.forEach { (key, pair) ->
            show(gallery.getValue(key))
            rule.onNodeWithTag(pair.first).assertIsDisplayed()
            rule.onNode(hasText(pair.second, substring = true)).assertIsDisplayed()
        }
    }

    @Test fun availableShowsTheVersionTheCountAndTheNewestChange() {
        mountSection(); show(available)
        rule.onNode(hasText("Version 0.22.5 · 3 changes behind")).assertIsDisplayed()
        rule.onNode(hasText("Newest: Fix cron drift", substring = true)).assertIsDisplayed()
        show(available.copy(behind = 1)); rule.onNode(hasText("Version 0.22.5 · 1 change behind")).assertIsDisplayed()
        show(available.copy(behind = -1)); rule.onNode(hasText("Version 0.22.5 · An update is available")).assertIsDisplayed()
    }

    @Test fun checkNowAsksTheHostAgain() {
        mountSection(); show(HermesUpdateUi.UpToDate("0.22.5", 0L)); click("update.check")
        assertEquals(listOf("check"), calls)
    }

    @Test fun anUpdateAsksFirstAndCancelChangesNothing() {
        mountSection(); show(available)
        click("update.apply")
        rule.onNode(hasText("Update Hermes on Primary Host?")).assertIsDisplayed()
        rule.onNode(hasText("Hermes restarts, so chats and calls on this host pause while it does.", substring = true)).assertIsDisplayed()
        assertTrue("one tap never starts an update", calls.isEmpty())
        click("update.cancel")
        assertTrue(calls.isEmpty())
        rule.onNodeWithTag("update.apply").assertIsDisplayed()
    }

    @Test fun confirmingStartsOneUpdate() {
        mountSection(); show(available)
        click("update.apply"); click("update.confirm")
        assertEquals(listOf("update https://lab.example:9119"), calls)
        rule.onNode(hasText("Companion checks on it while the app is open.", substring = true)).assertDoesNotExist() // dialog closed
    }

    @Test fun theUpdateGoesToTheHostTheQuestionWasAskedAboutEvenIfTheScreenMovesOnBehindIt() {
        mountSection(); show(available)
        click("update.apply")
        rule.runOnIdle { origin = "https://hub.example:9119" } // the connected host changes while the dialog is open
        rule.mainClock.advanceTimeBy(300)
        click("update.confirm")
        assertEquals(listOf("update https://lab.example:9119"), calls)
    }

    @Test fun theConfirmationPromisesOnlyWhatCompanionDoes() {
        mountSection(); show(available); click("update.apply")
        rule.onNode(hasText("Companion checks on it while the app is open.", substring = true)).assertIsDisplayed()
        rule.onNode(hasText("keeps checking", substring = true)).assertDoesNotExist()
        rule.onNode(hasText("Nothing is lost", substring = true)).assertDoesNotExist()
    }

    @Test fun aRollbackSaysItMovesBackNotThatItUpdates() {
        mountSection(); show(gallery.getValue("rollback"))
        rule.onNode(hasText("Hermes will move back")).assertIsDisplayed()
        rule.onNode(hasText("Now on 0.22.5 · Moves back to 0.22.9")).assertIsDisplayed()
        rule.onNode(hasText("0.23.1 was withdrawn. Updating moves Hermes back.")).assertIsDisplayed()
        rule.onNode(hasText("Move Hermes back")).assertIsDisplayed()
        click("update.apply")
        rule.onNode(hasText("Move Hermes back on Primary Host?")).assertIsDisplayed()
        rule.onNode(hasText("Hermes will move back to 0.22.9.", substring = true)).assertIsDisplayed()
        click("update.confirm")
        assertEquals(listOf("update https://lab.example:9119"), calls)
    }

    @Test fun aHeldUpdateIsSaidPlainlyWithTheHostsMessage() {
        mountSection(); show(gallery.getValue("held"))
        rule.onNodeWithTag("update.held").assertIsDisplayed()
        rule.onNode(hasText("Held back by the host until the next release.")).assertIsDisplayed()
    }

    @Test fun anOldCheckSaysHowOldItIsAndAFreshOneSaysNothing() {
        mountSection(); show(gallery.getValue("stale"))
        rule.onNode(hasText("Checked 3 days ago")).assertIsDisplayed()
        show(available.copy(checkedAtMs = nowMs - 1000)); rule.onNodeWithTag("update.checked").assertDoesNotExist()
        show(HermesUpdateUi.UpToDate("0.22.5", nowMs - 9 * day)); rule.onNode(hasText("Checked 9 days ago")).assertIsDisplayed()
    }

    @Test fun whenSomethingIsRunningItAsksASecondTimeAndWaitDoesNothing() {
        mountSection(); makeBusy("A chat is replying"); show(available)
        click("update.apply"); click("update.confirm")
        assertTrue("the first Update only moves to the warning", calls.isEmpty())
        rule.onNode(hasText("Something is running right now")).assertIsDisplayed()
        rule.onNode(hasText("A chat is replying. Updating now will interrupt it.")).assertIsDisplayed()
        click("update.cancel")                                    // "Wait"
        assertTrue(calls.isEmpty())
        click("update.apply"); click("update.confirm"); click("update.confirm.anyway")
        assertEquals(listOf("update https://lab.example:9119"), calls)
    }

    @Test fun theConfirmationClosesWhenTheStateMovesOn() {
        mountSection(); show(available); click("update.apply")
        show(HermesUpdateUi.Updating("a1", "Starting the update…", false, true, 0L))
        rule.onNode(hasText("Update Hermes on Primary Host?")).assertDoesNotExist()
    }

    @Test fun whileUpdatingThereIsNothingToTapAndOnlyStateChangesAreAnnounced() {
        mountSection(); show(gallery.getValue("updating-reconnecting"))
        rule.onNodeWithTag("update.apply").assertDoesNotExist()
        rule.onNodeWithTag("update.check").assertDoesNotExist()
        rule.onNode(hasText("Reconnecting to the host. This is normal while Hermes restarts.")).assertIsDisplayed()
        rule.onNode(hasText("Updating Hermes…")).assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        rule.onNodeWithTag("update.reconnecting").assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        // A log line changes every few seconds: it must never be a live region, or it would talk over the screen reader all update long.
        rule.onNodeWithTag("update.line").assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.LiveRegion))
        rule.onNodeWithTag("update.state.updating").assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.LiveRegion))
        show(gallery.getValue("updating")); rule.onNodeWithTag("update.reconnecting").assertDoesNotExist()
    }

    @Test fun theResultsAreAnnouncedOnceAsTheirHeading() {
        mountSection()
        listOf("updated-ok" to "Hermes updated to 0.23.0", "failed" to "The update didn't finish", "unconfirmed" to "Couldn't confirm the update").forEach { (state, words) ->
            show(gallery.getValue(state))
            rule.onNode(hasText(words)).assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        }
    }

    @Test fun aManagedHostShowsTheHostsWordsAndCopiesItsCommand() {
        mountSection(); show(gallery.getValue("managed"))
        rule.onNode(hasText("Hermes runs in Docker. Pull the new image and restart the container.")).assertIsDisplayed()
        rule.onNodeWithTag("update.apply").assertDoesNotExist()
        click("update.copy")
        val clip = (rule.activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip
        assertEquals("docker compose pull", clip?.getItemAt(0)?.text?.toString())
    }

    @Test fun aManagedHostWithNoCommandShowsNoCopyRow() {
        mountSection(); show(HermesUpdateUi.ManagedElsewhere("", "Updates are managed by the launcher.", "", false))
        rule.onNodeWithTag("update.copy").assertDoesNotExist()
    }

    @Test fun aStewardsWordsAndACommitBuildShowAMessageAndNoCommandBox() {
        mountSection()
        show(gallery.getValue("steward"))
        rule.onNode(hasText("Manage updates from within the desktop app", substring = true)).assertIsDisplayed()
        rule.onNodeWithTag("update.command").assertDoesNotExist(); rule.onNodeWithTag("update.copy").assertDoesNotExist()
        show(gallery.getValue("commitbuild"))
        rule.onNode(hasText("Reinstall Hermes to update it.", substring = true)).assertIsDisplayed()
        rule.onNodeWithTag("update.copy").assertDoesNotExist()
    }

    @Test fun aPartialUpdateIsNeverPlainSuccessAndShowsTheHostsSteps() {
        mountSection(); show(gallery.getValue("partial"))
        rule.onNode(hasText("Hermes updated to 0.23.0")).assertIsDisplayed()
        rule.onNode(hasText("A few more steps")).assertIsDisplayed()
        rule.onNode(hasText("Restart the gateway to finish.")).assertIsDisplayed()
        rule.onNode(hasText("Re-enable the Companion add-on for the ash profile.")).assertIsDisplayed()
        rule.onNodeWithTag("update.copy").assertDoesNotExist() // the host named no command here
        show(HermesUpdateUi.Updated("0.23.0", false, allOk, listOf(UpdateNotice("Restart the gateway to finish."))))
        rule.onNode(hasText("One more step")).assertIsDisplayed()
    }

    @Test fun theStashNoticeShowsEachGitCommandOnItsOwnLineWithItsOwnCopyButton() {
        mountSection(); show(gallery.getValue("partial-stash"))
        rule.onNode(hasText("stashed 2 local modification(s) and did NOT restore them.", substring = true)).assertIsDisplayed()
        rule.onNode(hasText("Review with")).assertIsDisplayed(); rule.onNode(hasText("Re-apply with")).assertIsDisplayed()
        rule.onNode(hasText("git stash show --stat $sha")).assertIsDisplayed()
        rule.onNode(hasText("git stash show -p $sha | git apply --3way")).assertIsDisplayed()
        val copies = rule.onAllNodesWithTag("update.copy")
        assertEquals(2, copies.fetchSemanticsNodes().size)
        copies[0].assertHeightIsAtLeast(48.dp); copies[1].assertHeightIsAtLeast(48.dp)
        copies[1].performClick(); rule.mainClock.advanceTimeBy(300)
        assertEquals("git stash show -p $sha | git apply --3way", (rule.activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip?.getItemAt(0)?.text?.toString())
        copies[0].performClick(); rule.mainClock.advanceTimeBy(300)
        assertEquals("git stash show --stat $sha", (rule.activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip?.getItemAt(0)?.text?.toString())
        rule.onNodeWithTag("update.dismiss").assertIsDisplayed()
    }

    @Test fun aNoticeWithNoRecognisedCommandsIsJustItsSentence() {
        mountSection(); show(HermesUpdateUi.Updated("0.23.0", false, allOk, listOf(UpdateNotice("Reinstall the add-on from the host."))))
        rule.onNode(hasText("Reinstall the add-on from the host.")).assertIsDisplayed()
        rule.onNodeWithTag("update.copy").assertDoesNotExist()
    }

    @Test fun anUpdateWithNoKnownVersionSaysJustUpdated() {
        mountSection(); show(gallery.getValue("updated-noversion"))
        rule.onNode(hasText("Hermes updated")).assertIsDisplayed()
        rule.onNode(hasText("Hermes updated to", substring = true)).assertDoesNotExist()
    }

    @Test fun anInterruptedUpdateSaysSoAndAnUnconfirmedOneOffersCheckNow() {
        mountSection(); show(gallery.getValue("interrupted"))
        rule.onNode(hasText("The update was interrupted.")).assertIsDisplayed()
        show(gallery.getValue("unconfirmed"))
        rule.onNode(hasText("We stopped waiting. Check again to see whether it finished.")).assertIsDisplayed()
        click("update.check"); assertEquals(listOf("check"), calls)
        rule.onNodeWithTag("update.apply").assertDoesNotExist()
        show(gallery.getValue("unconfirmed-stopped"))
        rule.onNode(hasText("The update stopped, but Hermes didn't say how it ended. Check the host.")).assertIsDisplayed()
    }

    @Test fun theConfirmationNamesTheHostItWasOpenedFor() {
        mountSection(); show(available)
        click("update.apply")
        rule.onNode(hasText("Update Hermes on Primary Host?")).assertIsDisplayed()
    }

    @Test fun doneWaitsForTheCompatibilityCheckToFinish() {
        mountSection(); show(gallery.getValue("updated-probing"))
        rule.onNodeWithTag("update.dismiss").assertDoesNotExist()
        show(gallery.getValue("updated-ok")); rule.onNodeWithTag("update.dismiss").assertIsDisplayed()
    }

    @Test fun updatedReportsWhetherCompanionStillWorks() {
        mountSection()
        show(gallery.getValue("updated-probing")); rule.onNodeWithTag("update.probing").assertIsDisplayed()
        show(gallery.getValue("updated-ok")); rule.onNodeWithTag("update.probe.ok").assertIsDisplayed()
        show(gallery.getValue("updated-problems"))
        rule.onNodeWithTag("update.probe.failed").assertIsDisplayed()
        rule.onNode(hasText("Schedules: This version of Hermes doesn't offer it.")).assertIsDisplayed()
        rule.onNode(hasText("Voice settings: Couldn't reach the host.")).assertIsDisplayed()
        rule.onNode(hasText("Host status")).assertDoesNotExist() // only the things that didn't answer are listed
        click("update.dismiss")
        assertEquals(listOf("dismiss"), calls)
    }

    @Test fun aFailedUpdateKeepsTheLogHiddenUntilAsked() {
        mountSection(); show(gallery.getValue("failed"))
        rule.onNode(hasText("Merge conflict in cron/jobs.py")).assertIsDisplayed() // the reason
        rule.onNodeWithTag("update.log").assertDoesNotExist()
        click("update.details")
        rule.onNodeWithTag("update.log").assertIsDisplayed()
        rule.onNode(hasText("Aborting update")).assertIsDisplayed()
        click("update.details"); rule.onNodeWithTag("update.log").assertDoesNotExist()
        click("update.dismiss"); assertEquals(listOf("dismiss"), calls)
        rule.onNodeWithTag("update.command").assertIsDisplayed()
    }

    @Test fun everyButtonIsAtLeast48dpTall() {
        mountSection()
        mapOf("available" to listOf("update.apply", "update.check"), "uptodate" to listOf("update.check"), "managed" to listOf("update.copy", "update.check"),
            "updated-ok" to listOf("update.dismiss"), "unconfirmed" to listOf("update.check"), "partial-stash" to listOf("update.dismiss"), "failed" to listOf("update.details", "update.dismiss", "update.copy")).forEach { (state, tags) ->
            show(gallery.getValue(state)); tags.forEach { rule.onNodeWithTag(it).assertHeightIsAtLeast(48.dp) }
        }
    }

    @Test fun theMoreItemAndTheHostsRowAnnounceAHostThatIsBehind() {
        val lab = GatewayBook.key("http://100.85.151.99:9120")
        val none = CompanionState()
        assertNull(navigationStatus(none, NavigationDestination.MORE))
        val behind = none.copy(hostUpdates = mapOf(lab to available))
        assertEquals("Hermes update available", navigationStatus(behind, NavigationDestination.MORE))
        assertEquals("Hermes update available", navigationStatus(none.copy(hostUpdates = mapOf(lab to gallery.getValue("managed-behind"))), NavigationDestination.MORE))
        assertNull("a host that is up to date or cannot say gets no badge", navigationStatus(none.copy(hostUpdates = mapOf(
            lab to gallery.getValue("uptodate"), "x" to gallery.getValue("cantcheck"), "y" to gallery.getValue("managed"), "z" to gallery.getValue("updating"))), NavigationDestination.MORE))
    }

    @Test fun aBadgeFromACheckOlderThanAWeekIsNotShown() {
        val none = CompanionState()
        val old = available.copy(checkedAtMs = System.currentTimeMillis() - 8 * day)
        assertNull(navigationStatus(none.copy(hostUpdates = mapOf("lab" to old)), NavigationDestination.MORE))
        val recent = available.copy(checkedAtMs = System.currentTimeMillis() - 6 * day)
        assertEquals("Hermes update available", navigationStatus(none.copy(hostUpdates = mapOf("lab" to recent)), NavigationDestination.MORE))
    }

    // ---- captures ----

    private fun gallery(theme: String, font: Float) {
        mountSection(font)
        gallery.forEach { (name, state) -> show(state); capture("section-$name-$theme-${font}x") }
        makeBusy(null); show(available); click("update.apply"); capture("dialog-first-$theme-${font}x"); click("update.cancel")
        makeBusy("A voice call is running"); show(available); click("update.apply"); click("update.confirm"); capture("dialog-second-$theme-${font}x")
    }
    @Test fun captureLight() = gallery("light", 1f)
    @Config(qualifiers = "w360dp-h780dp-night-xhdpi") @Test fun captureDark() = gallery("dark", 1f)
    @Test fun captureLightLarge() = gallery("light", 1.5f)
    @Config(qualifiers = "w360dp-h780dp-night-xhdpi") @Test fun captureDarkLarge() = gallery("dark", 1.5f)

    private fun hostScreen(theme: String, font: Float) {
        val lab = "http://100.85.151.99:9120"; val hub = "http://100.88.4.63:9120"
        val screen = CompanionState(origin = "http://fixture", hostName = "Primary Host", activeProfileId = "ash", pairingPhase = PairingPhase.PAIRED,
            deviceId = "fixture", companionAvailability = CompanionAvailability.AVAILABLE, tab = MainTab.GATEWAY,
            savedGateways = listOf(SavedGateway("lab", "Primary Host", lab, isActive = true), SavedGateway("hub", "hub-11", hub)),
            hostUpdates = mapOf(GatewayBook.key(lab) to available, GatewayBook.key(hub) to HermesUpdateUi.UpToDate("0.22.2", 0L)))
        org.robolectric.RuntimeEnvironment.setFontScale(font)
        rule.activity.actionBar?.hide()
        var shown by mutableStateOf(screen)
        rule.setContent { CompanionTheme { CompositionLocalProvider(LocalDensity provides Density(2f, font)) {
            Box(Modifier.fillMaxSize()) {
                CompanionShell(shown, onOriginChange = {}, onConnect = {}, onSelectProfile = {}, onTab = {}, onOpenSession = {}, onNewThread = {}, onCloseChat = {},
                    onDraftChange = {}, onSend = {}, onInterrupt = {}, onApproval = {}, imeVisible = false, hermesUpdate = actions)
            }
        } } }
        rule.mainClock.advanceTimeBy(500)
        capture("host-screen-behind-$theme-${font}x")
        rule.runOnIdle { shown = screen.copy(hostUpdates = mapOf(GatewayBook.key(lab) to HermesUpdateUi.Updating("a1", "Installing 12 packages", true, true, 0L))) }
        capture("host-screen-updating-$theme-${font}x")
        rule.runOnIdle { shown = screen.copy(tab = MainTab.BOTS) }
        rule.mainClock.advanceTimeBy(300)
        capture("nav-badge-$theme-${font}x")
        rule.onNodeWithTag("nav.more").performClick(); rule.mainClock.advanceTimeBy(500)
        capture("more-badge-$theme-${font}x")
    }
    @Test fun captureHostScreenLight() = hostScreen("light", 1f)
    @Config(qualifiers = "w360dp-h780dp-night-xhdpi") @Test fun captureHostScreenDark() = hostScreen("dark", 1f)
    @Test fun captureHostScreenLarge() = hostScreen("light", 1.5f)

    @Test fun theBadgeIsDrawnAndSpokenOnTheMoreItem() {
        val lab = "http://100.85.151.99:9120"
        rule.setContent { CompanionTheme { Box(Modifier.fillMaxSize()) {
            CompanionShell(CompanionState(origin = "http://fixture", tab = MainTab.BOTS, pairingPhase = PairingPhase.PAIRED, hostUpdates = mapOf(GatewayBook.key(lab) to available)),
                onOriginChange = {}, onConnect = {}, onSelectProfile = {}, onTab = {}, onOpenSession = {}, onNewThread = {}, onCloseChat = {},
                onDraftChange = {}, onSend = {}, onInterrupt = {}, onApproval = {}, imeVisible = false)
        } } }
        rule.mainClock.advanceTimeBy(500)
        // Spoken as state and drawn as the dot (the dot sits inside the item's merged semantics, so look at the raw tree).
        rule.onNodeWithTag("nav.more").assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Hermes update available"))
        assertFalse(rule.onAllNodesWithTag("nav.badge", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        rule.onNodeWithTag("nav.more").performClick(); rule.mainClock.advanceTimeBy(500)
        rule.onNode(hasText("Update available")).assertIsDisplayed() // said in words, not just a dot
    }

    private fun mountHostScreen(first: HermesUpdateUi): (HermesUpdateUi) -> Unit {
        val lab = "http://100.85.151.99:9120"
        fun screen(state: HermesUpdateUi) = CompanionState(origin = "http://fixture", hostName = "Primary Host", tab = MainTab.GATEWAY, pairingPhase = PairingPhase.PAIRED,
            savedGateways = listOf(SavedGateway("lab", "Primary Host", lab, isActive = true)), hostUpdates = mapOf(GatewayBook.key(lab) to state))
        var shown by mutableStateOf(screen(first))
        rule.setContent { CompanionTheme { Box(Modifier.fillMaxSize()) {
            CompanionShell(shown, onOriginChange = {}, onConnect = {}, onSelectProfile = {}, onTab = {}, onOpenSession = {}, onNewThread = {}, onCloseChat = {},
                onDraftChange = {}, onSend = {}, onInterrupt = {}, onApproval = {}, imeVisible = false, hermesUpdate = actions)
        } } }
        rule.mainClock.advanceTimeBy(500)
        return { state -> rule.runOnIdle { shown = screen(state) }; rule.mainClock.advanceTimeBy(300) }
    }

    @Test fun theSectionOpensOnTopWhenThereIsSomethingToDo() {
        val set = mountHostScreen(available)
        rule.onNodeWithTag("update.section").assertIsDisplayed()
        // Once open it stays where it is, whatever happens next: a result arriving never moves the page under the finger.
        listOf(HermesUpdateUi.Updating("a1", "Installing…", false, true, 0L), HermesUpdateUi.Failed("x", emptyList(), null), HermesUpdateUi.UpToDate("0.22.5", 0L)).forEach {
            set(it); rule.onNodeWithTag("update.section").assertIsDisplayed()
        }
    }

    @Test fun theSectionDoesNotJumpToTheTopWhileTheScreenIsOpen() {
        val set = mountHostScreen(HermesUpdateUi.UpToDate("0.22.5", 0L))
        rule.onNodeWithTag("update.section").assertIsNotDisplayed() // up to date: it waits below the connection details
        set(available)
        rule.onNodeWithTag("update.section").assertIsNotDisplayed() // moves up the next time the screen is opened, not now
    }

    @Test fun anUnconfirmedUpdateOpensOnTop() {
        mountHostScreen(HermesUpdateUi.Unconfirmed(0L))
        rule.onNodeWithTag("update.section").assertIsDisplayed()
    }
}
