package app.hermes.companion.insets

import androidx.activity.ComponentActivity
import app.hermes.testsupport.insets.*
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import app.hermes.companion.*
import app.hermes.companion.data.local.DraftOwner
import app.hermes.companion.gateway.HermesSoftwareSection
import app.hermes.companion.gateway.HermesUpdateActions
import app.hermes.companion.insets.ClassicFixtures as F
import app.hermes.companion.model.*
import app.hermes.companion.reminders.RemindersScreen
import app.hermes.companion.rooms.RoomCreateSheet
import app.hermes.companion.settings.*
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Sheets, dialogs and sub-pages reached from the classic shell: each is mounted on its own with the real function and inert
 * callbacks, then checked under every device profile (the S22 at 420 dpi among them) and, for the ones with fields, with the keyboard.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = android.app.Application::class, qualifiers = "w360dp-h780dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SheetsInsetSafetyTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private var view by mutableStateOf("")
    private var tick by mutableStateOf(0)
    private val session = SessionRef("fixture", "coder", "Release plan", 0)
    private val choices = listOf(ModelOption("shared", "first", "Shared", reasoning = true, canDisableReasoning = true),
        ModelOption("other-model-with-a-long-identifier", "second", "Another model", reasoning = true, canDisableReasoning = false))
    private val panel = SessionControlsPanel(DraftOwner("http://fixture", "coder", session.id), session, 1, loading = false,
        settings = NativeSessionSettings("shared", "first", "high", "normal", choices),
        commands = listOf(NativeCommand("compress", "Summarise older turns"), NativeCommand("clear", "Start fresh")))
    private val available = HermesUpdateUi.Available("0.22.5", 3, "Fix cron drift when the host clock changes",
        listOf(UpdateCommit("a1", "Fix cron drift when the host clock changes"), UpdateCommit("a2", "Keep a long commit message readable on a narrow screen with large text")), 0L)
    private val problems = UpdateProbeReport(listOf(
        UpdateProbeItem("status", "Host status", UpdateProbeItem.Result.OK),
        UpdateProbeItem("schedules", "Schedules", UpdateProbeItem.Result.FAILED, "This version of Hermes doesn't offer it.")))

    @After fun restoreFontScale() { org.robolectric.RuntimeEnvironment.setFontScale(1f) }

    private fun mount(font: Float) = rule.mountEdgeToEdge(font) {
        val screen = F.populated()
        when (view) {
            "models" -> ModelBottomSheet(screen.modelCatalog, "claude-sonnet", F.profiles, { _, _ -> }, {})
            "room-create" -> RoomCreateSheet(F.profiles, {}, {}, error = "The host's Companion add-on is too old for rooms.")
            "session" -> SessionBottomSheet(session, false, false, {}, {}, {}, {}, {})
            "context" -> SessionContextBottomSheet(SessionContextPanel("http://fixture", session, 1, false, error = "Connection lost. Refresh to try again."), {}, {})
            "controls" -> SessionControlsBottomSheet(panel, {}, { _, _, _ -> }, {}, {}, {})
            "composer-model" -> ComposerModelBottomSheet(panel, { _, _, _ -> }, {}, {}, ComposerSettingsSection.MODEL)
            "composer-reasoning" -> ComposerModelBottomSheet(panel, { _, _, _ -> }, {}, {}, ComposerSettingsSection.REASONING)
            "host-switch" -> HostSwitchSheet(screen, {}, {}, {})
            "lock" -> BiometricLockOverlay({})
            "reminders" -> RemindersScreen(screen.cronJobs, false, {}, {}, { _, _ -> }, onDeleteJob = {},
                deleteFailure = if (tick > 0) CronDeleteFailure("daily", CRON_DELETE_FAILED) else null)
            "settings" -> SettingsBottomSheet(screen, {}, { _, _ -> }, {}, {}, onToggleStay = {}, onNtfyTopicChange = {}, onSaveNtfy = {}, onDisconnect = {}, onDismiss = {})
            "software-available" -> HermesSoftwareSection(available, "Primary Host", null, HermesUpdateActions(), origin = "http://fixture", nowMs = 0L,
                modifier = Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()))
            "software-updated" -> HermesSoftwareSection(HermesUpdateUi.Updated("0.23.0", false, problems, listOf(UpdateNotice("Restart the gateway to finish."))), "Primary Host", null,
                HermesUpdateActions(), origin = "http://fixture", nowMs = 0L, modifier = Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()))
            else -> Unit
        }
    }

    private fun show(name: String) { rule.runOnIdle { view = name }; rule.mainClock.advanceTimeBy(500) }

    private fun sweep(font: Float, theme: String) {
        mount(font)
        val run = InsetRun(rule, "sheets", "$theme-${font}x")
        val all = InsetProfiles.Everyday
        val kb = all + InsetProfiles.Keyboard + InsetProfiles.S22Keyboard
        mapOf("models" to kb, "room-create" to kb, "session" to kb, "context" to all, "controls" to kb, "composer-model" to kb,
            "composer-reasoning" to all, "host-switch" to all, "lock" to all).forEach { (name, profiles) -> show(name); run.check(name, profiles) }

        // Reminders: list, a schedule's sheet, the delete confirmation, a failed delete.
        show("reminders"); run.check("reminders-list")
        rule.onNodeWithTag("reminders.job.daily").performClick(); rule.mainClock.advanceTimeBy(500)
        run.check("reminders-detail")
        rule.onNodeWithTag("reminders.delete").performScrollTo().performClick(); rule.mainClock.advanceTimeBy(500)
        run.check("reminders-delete-dialog", scrollEnd = false)
        rule.onNodeWithTag("reminders.delete.cancel").performClick(); rule.mainClock.advanceTimeBy(500)
        rule.runOnIdle { tick++ }; rule.mainClock.advanceTimeBy(500)
        run.check("reminders-delete-failed")

        // Settings and its sub-pages.
        show("settings"); run.check("settings", kb)
        listOf("settings.speech.open", "settings.background.open", "settings.capabilities", "settings.appearance").forEach { tag ->
            rule.onNodeWithTag(tag).performScrollTo().performClick(); rule.mainClock.advanceTimeBy(500)
            run.check(tag.removePrefix("settings.").removeSuffix(".open"), all) // none of these pages has a field
            show(""); show("settings")
        }

        // Hermes Software section: the section, then the update confirmation dialog.
        show("software-available"); run.check("software-available")
        rule.onAllNodesWithText("Update Hermes").onFirst().performScrollTo().performClick(); rule.mainClock.advanceTimeBy(500)
        run.check("software-confirm-dialog", scrollEnd = false)
        show("software-updated"); run.check("software-updated")
        run.finish()
    }

    @Test fun lightGestureAndButtons() = sweep(1f, "light")
    @Config(qualifiers = "w360dp-h780dp-night-xhdpi") @Test fun darkLargeText() = sweep(1.5f, "dark")
    @Config(qualifiers = S22Qualifiers) @Test fun s22Light() = sweep(1f, "s22-light")
    @Config(qualifiers = S22NightQualifiers) @Test fun s22DarkDoubleText() = sweep(2f, "s22-dark")
}
