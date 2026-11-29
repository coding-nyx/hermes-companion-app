package app.hermes.companion.insets

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import app.hermes.companion.*
import app.hermes.companion.design.CompanionTheme
import app.hermes.companion.model.*
import app.hermes.companion.settings.AppearanceScreen
import app.hermes.companion.settings.SettingsBottomSheet
import app.hermes.companion.insets.ClassicFixtures as F
import app.hermes.companion.profiles.ProfileBottomSheet
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Renders every classic-shell page, sheet and call screen with the insets of a real phone (gesture bar, three-button bar,
 * tall notch, keyboard) and fails when a tappable or editable control sits under a system bar, the keyboard or another
 * control. Pictures with the unsafe areas shaded are written to build/reports/insets.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = android.app.Application::class, qualifiers = "w360dp-h780dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ClassicShellInsetSafetyTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private var screen by mutableStateOf(CompanionState())
    private var view by mutableStateOf("shell")
    private val density = 2f

    @After fun restoreFontScale() { org.robolectric.RuntimeEnvironment.setFontScale(1f) }

    private fun mount(font: Float, dark: Boolean) {
        org.robolectric.RuntimeEnvironment.setFontScale(font)
        rule.activity.actionBar?.hide()
        prepareEdgeToEdge(rule)
        rule.setContent { CompanionTheme(mode = if (dark) AppearanceMode.DARK else AppearanceMode.LIGHT) {
            CompositionLocalProvider(LocalDensity provides Density(density, font)) {
                Box(Modifier.fillMaxSize()) {
                    when (view) {
                        "settings" -> SettingsBottomSheet(screen, {}, { _, _ -> }, {}, {}, onToggleStay = {},
                            onNtfyTopicChange = {}, onSaveNtfy = {}, onDisconnect = {}, onDismiss = {})
                        "profiles" -> ProfileBottomSheet(F.profiles, "ash", {}, {}, {})
                        "voice" -> VoiceControlsSheet(screen.copy(voiceStreamState = VoiceStreamState.LISTENING), {}, {}, AudioRouteActions.None, {}, {})
                        "appearance" -> AppearanceScreen(AppearancePreferences(), {}, {}, {}, {}, modifier = Modifier.safeDrawingPadding()) // as AppearanceDestination does
                        else -> CompanionShell(screen, onOriginChange = {}, onConnect = {}, onSelectProfile = {}, onTab = {},
                            onOpenSession = {}, onNewThread = {}, onCloseChat = {}, onDraftChange = {}, onSend = {}, onInterrupt = {}, onApproval = {})
                    }
                }
            }
        } }
        rule.mainClock.advanceTimeBy(500)
    }

    private fun sweep(font: Float, theme: String) {
        val tag = "$theme-${font}x"
        mount(font, theme == "dark")
        val all = mutableListOf<InsetViolation>()
        fun check(name: String, profiles: List<InsetProfile>) {
            rule.mainClock.advanceTimeBy(600)
            profiles.forEach { p ->
                applyInsets(rule, density, p)
                val found = findViolations(rule, name, density, p)
                all += found
                if (found.isNotEmpty() || p == InsetProfiles.Gesture || p.keyboard) captureWithInsets(rule, "classic-$name-$tag-${p.name}", density, p, found)
            }
            applyInsets(rule, density, InsetProfiles.Gesture) // leave the keyboard closed for the next screen
        }
        val everyday = InsetProfiles.Everyday
        val withKeyboard = everyday + InsetProfiles.Keyboard
        listOf(MainTab.BOTS, MainTab.THREADS, MainTab.DEVICE, MainTab.GATEWAY, MainTab.PROFILES, MainTab.REMINDERS, MainTab.CONSOLE, MainTab.REVIEW).forEach { t ->
            rule.runOnIdle { screen = F.populated().copy(tab = t) }
            check(t.name.lowercase(), if (t == MainTab.GATEWAY || t == MainTab.CONSOLE || t == MainTab.REVIEW) withKeyboard else everyday)
        }
        rule.runOnIdle { screen = F.populated().copy(tab = MainTab.THREADS, openSessionId = "design", messages = F.chatMessages) }
        check("chat", withKeyboard)
        rule.runOnIdle { screen = F.populated().copy(tab = MainTab.THREADS, openSessionId = "design", messages = F.chatMessages, voiceStreamState = VoiceStreamState.LISTENING) }
        check("chat-voice-dock", everyday)
        rule.runOnIdle { screen = F.populated().copy(tab = MainTab.THREADS, openRoomId = F.room.id, openRoom = F.room, messages = F.roomMessages) }
        check("room", withKeyboard)
        rule.runOnIdle { screen = F.populated().copy(tab = MainTab.BOTS) }
        rule.onNodeWithTag("nav.more").performClick()
        check("more-sheet", everyday)
        listOf("settings", "profiles", "voice", "appearance").forEach { mode ->
            rule.runOnIdle { screen = F.populated(); view = mode }
            check(if (mode == "profiles") "profile-sheet" else mode, if (mode == "settings") withKeyboard else everyday)
        }
        writeReport("classic-$tag.txt", all)
        assertTrue("Inset violations (${all.size}), see build/reports/insets/classic-$tag.txt:\n" + all.joinToString("\n"), all.isEmpty())
    }

    @Test fun lightGestureAndButtons() = sweep(1f, "light")
    @Config(qualifiers = "w360dp-h780dp-night-xhdpi") @Test fun darkLargeText() = sweep(1.5f, "dark")
}
