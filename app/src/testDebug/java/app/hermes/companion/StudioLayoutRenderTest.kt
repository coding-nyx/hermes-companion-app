package app.hermes.companion

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.hermes.companion.design.*
import app.hermes.companion.model.*
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Synthetic Studio layout evidence; never starts a microphone or contacts a host. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = android.app.Application::class, qualifiers = "w390dp-h844dp-notnight-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StudioLayoutRenderTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @org.junit.After fun restoreScale() { org.robolectric.RuntimeEnvironment.setFontScale(1f) }

    private fun voice(dark: Boolean, scale: Float, muted: Boolean, hearing: Boolean = false, notice: String = "") {
        val session = SessionRef("fixture", "coder", "Coder", 0)
        var mute = 0; var speaker = 0; var end = 0
        val state = CompanionState(origin = "https://fixture.invalid", hostName = "Hermes · Lab",
            activeProfileId = "coder", profiles = listOf(ProfileRef("coder", "Coder", "C")),
            openSessionId = session.id, openSessionRef = session,
            voiceStreamState = if (muted) VoiceStreamState.MUTED else VoiceStreamState.LISTENING,
            voiceMicrophoneReady = true, voiceMicrophoneMuted = muted, voiceRoutes = app.hermes.companion.backend.sampleRoutes(if (muted) app.hermes.companion.backend.SAMPLE_PHONE else app.hermes.companion.backend.SAMPLE_SPEAKER),
            voiceHearing = hearing, voiceTurnNotice = notice,
            voiceTranscript = listOf(VoiceCaption("user", "Check the Companion prototype."),
                VoiceCaption("assistant", "Ready to review: a compact bot roster, correct speaker names and explicit connection setup.")))
        org.robolectric.RuntimeEnvironment.setFontScale(scale)
        rule.activity.actionBar?.hide()
        app.hermes.companion.voice.VoiceInputLevel.level.value = if (hearing) 0.8f else 0.1f
        rule.setContent { CompanionTheme(mode = if (dark) AppearanceMode.DARK else AppearanceMode.LIGHT) {
            CompositionLocalProvider(LocalDensity provides Density(2f, scale)) {
                VoiceControlsSheet(state, {}, { mute++ }, AudioRouteActions(onSelect = { speaker++ }), { end++ }, {})
            }
        } }
        rule.onNodeWithTag("voice.controls.mute").assertHeightIsAtLeast(48.dp).performClick()
        // The route control opens the picker; choosing a row is what changes the route.
        rule.onNodeWithTag("voice.stage.speaker").assertHeightIsAtLeast(48.dp).performClick()
        rule.onNodeWithTag("voice.route.panel").assertIsDisplayed()
        rule.onNodeWithTag("voice.route.row.${app.hermes.companion.backend.SAMPLE_BUDS}").assertHeightIsAtLeast(48.dp).performClick()
        // This fixture's route never changes, so the picker closes by its own time limit.
        rule.mainClock.advanceTimeBy(9_000); rule.waitForIdle()
        rule.onNodeWithTag("voice.route.panel").assertDoesNotExist()
        rule.onNodeWithTag("voice.controls.stop").assertHeightIsAtLeast(48.dp).performClick()
        assertEquals(listOf(1, 1, 1), listOf(mute, speaker, end))
        capture("voice-${if (dark) "dark" else "light"}-${if (muted) "muted" else if (hearing) "hearing" else if (notice.isNotBlank()) "notice" else "on"}-fs${(scale * 100).toInt()}")
        app.hermes.companion.voice.VoiceInputLevel.level.value = 0f
        assertWrappingText()
    }
    @Test fun voiceLight() = voice(false, 1f, false)
    @Test fun voiceDark() = voice(true, 1f, false)
    @Test fun voiceMutedLight() = voice(false, 1f, true)
    @Test fun voiceMutedDark() = voice(true, 1f, true)
    @Test fun voiceLargeLight() = voice(false, 1.5f, false)
    @Test fun voiceLargeDark() = voice(true, 1.5f, true)
    @Test fun voiceHearingLight() = voice(false, 1f, false, hearing = true)
    @Test fun voiceHearingDark() = voice(true, 1f, false, hearing = true)
    @Test fun voiceNoticeLight() = voice(false, 1f, false, notice = "Couldn't play the reply aloud. It's in the chat.")
    @Test fun voiceNoticeLargeDark() = voice(true, 1.5f, false, notice = "Couldn't reach the host's speech service. Say that again.")

    @Test fun offlineVoiceDockLight() = offlineVoiceDock(false, 1f)
    @Test fun offlineVoiceDockLargeDark() = offlineVoiceDock(true, 1.5f)
    private fun offlineVoiceDock(dark: Boolean, scale: Float) {
        val notice = app.hermes.companion.voice.OFFLINE_REPLY_NOTICE
        org.robolectric.RuntimeEnvironment.setFontScale(scale)
        rule.activity.actionBar?.hide()
        rule.setContent {
            CompanionTheme(mode = if (dark) AppearanceMode.DARK else AppearanceMode.LIGHT) {
                CompositionLocalProvider(LocalDensity provides Density(2f, scale)) {
                    androidx.compose.foundation.layout.Box(
                        modifier = androidx.compose.ui.Modifier.fillMaxSize()
                            .background(CompanionColor.Void),
                        contentAlignment = androidx.compose.ui.Alignment.BottomCenter,
                    ) {
                        VoiceDock(CompanionState(voiceStreamState = VoiceStreamState.SPEAKING,
                            voiceMicrophoneReady = true, voiceTurnNotice = notice),
                            {}, {}, {}, compact = true)
                    }
                }
            }
        }
        rule.onNodeWithText(notice).assertIsDisplayed()
        assertWrappingText()
        capture("voice-offline-${if (dark) "dark" else "light"}-fs${(scale * 100).toInt()}")
    }

    /** The compact dock on the S22's 360 dp width with each new spoken-reply notice, at larger text. */
    private fun dockNotice(dark: Boolean, scale: Float, stream: VoiceStreamState, notice: String, name: String) {
        org.robolectric.RuntimeEnvironment.setFontScale(scale)
        rule.activity.actionBar?.hide()
        rule.setContent {
            CompanionTheme(mode = if (dark) AppearanceMode.DARK else AppearanceMode.LIGHT) {
                CompositionLocalProvider(LocalDensity provides Density(2f, scale)) {
                    androidx.compose.foundation.layout.Box(
                        modifier = androidx.compose.ui.Modifier.fillMaxSize().background(CompanionColor.Void),
                        contentAlignment = androidx.compose.ui.Alignment.BottomCenter,
                    ) {
                        VoiceDock(CompanionState(voiceStreamState = stream, voiceMicrophoneReady = true, voiceTurnNotice = notice),
                            {}, {}, {}, compact = true)
                    }
                }
            }
        }
        rule.onNodeWithText(notice).assertIsDisplayed()
        // TalkBack reads the notice, and a change to it is announced politely.
        rule.onNodeWithTag("voice.stage.open").assertContentDescriptionContains(notice, substring = true)
        rule.onNodeWithTag("voice.stage.open").assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        assertWrappingText()
        capture("voice-dock-$name-${if (dark) "dark" else "light"}-fs${(scale * 100).toInt()}")
    }
    private companion object { const val s22 = "w360dp-h780dp-notnight-xhdpi" }
    @Test @Config(qualifiers = s22) fun dockFallbackNoticeS22Large() = dockNotice(false, 1.5f, VoiceStreamState.SPEAKING, app.hermes.companion.voice.OFFLINE_REPLY_NOTICE, "fallback")
    @Test @Config(qualifiers = s22) fun dockFallbackNoticeS22Largest() = dockNotice(true, 2f, VoiceStreamState.SPEAKING, app.hermes.companion.voice.OFFLINE_REPLY_NOTICE, "fallback")
    @Test @Config(qualifiers = s22) fun dockCutOutNoticeS22Large() = dockNotice(false, 1.5f, VoiceStreamState.LISTENING, "The voice cut out. It's in the chat.", "cutout")
    @Test @Config(qualifiers = s22) fun dockCutOutNoticeS22Largest() = dockNotice(true, 2f, VoiceStreamState.LISTENING, "The voice cut out. It's in the chat.", "cutout")
    @Test @Config(qualifiers = s22) fun dockNoVoiceNoticeS22Large() = dockNotice(false, 1.5f, VoiceStreamState.LISTENING, "No voice is available. It's in the chat.", "novoice")
    @Test @Config(qualifiers = s22) fun dockNoVoiceNoticeS22Largest() = dockNotice(true, 2f, VoiceStreamState.LISTENING, "No voice is available. It's in the chat.", "novoice")
    @Test @Config(qualifiers = s22) fun dockFailedNoticeS22Largest() = dockNotice(false, 2f, VoiceStreamState.LISTENING, "The voice didn't work. It's in the chat.", "failed")
    @Test @Config(qualifiers = s22) fun voiceSheetFallbackNoticeS22Largest() = voice(true, 2f, false, notice = "The voice cut out. It's in the chat.")

    @Test fun chatControlsLight() = chatControls(false, 1f)
    @Test fun chatControlsDark() = chatControls(true, 1f)
    @Test fun chatControlsLargeLight() = chatControls(false, 1.5f)
    @Test fun chatControlsLargeDark() = chatControls(true, 1.5f)
    private fun chatControls(dark: Boolean, scale: Float) {
        org.robolectric.RuntimeEnvironment.setFontScale(scale)
        rule.activity.actionBar?.hide()
        val actions = mutableListOf<String>()
        rule.setContent { CompanionTheme(mode = if (dark) AppearanceMode.DARK else AppearanceMode.LIGHT) {
            CompositionLocalProvider(LocalDensity provides Density(2f, scale)) {
                app.hermes.companion.chat.ChatScreen(
                    messages = listOf(ChatMessage("studio-user", MessageRole.USER, "Review the launch plan."),
                        ChatMessage("studio-reply", MessageRole.ASSISTANT, "Ready to review.", speaker = "Coder")),
                    draft = "Review it", streaming = false, error = null, approval = null,
                    onDraftChange = {}, onSend = { actions += "send" }, onInterrupt = {}, onApproval = {},
                    onToggleAttach = { actions += "attach" }, onVoiceClick = { actions += "dictate" },
                    onOpenModelPicker = { actions += "model" }, onOpenReasoningPicker = { actions += "reasoning" },
                    threadId = "studio-fixture", assistantName = "Launch team",
                    participants = listOf(RoomParticipant("Coder", "C")), showComposerOptionsInRoom = true)
            }
        } }
        // Idle: one line. The editing tools and model chips belong to the active composer.
        rule.onNodeWithTag("chat.tools").assertDoesNotExist()
        rule.onNodeWithTag("chat.draft").assertHeightIsAtLeast(48.dp)
        listOf("attach", "model.chip", "reasoning.chip", "voice", "send").forEach { suffix ->
            if (rule.onAllNodesWithTag("chat.$suffix").fetchSemanticsNodes().isEmpty()) rule.onNodeWithTag("chat.draft").performClick()
            rule.onNodeWithTag("chat.$suffix").assertIsDisplayed().assertWidthIsAtLeast(48.dp)
                .assertHeightIsAtLeast(48.dp).performClick()
        }
        assertEquals(listOf("attach", "model", "reasoning", "dictate", "send"), actions)
        rule.onNodeWithTag("chat.draft").performClick()
        capture("chat-controls-${if (dark) "dark" else "light"}-fs${(scale * 100).toInt()}")
        assertWrappingText()
    }

    @Test fun coldStartUsesStudioLightResources() {
        assertEquals(android.graphics.Color.parseColor("#FAFAF9"), rule.activity.getColor(R.color.studio_background))
        assertEquals(android.graphics.Color.parseColor("#161514"), rule.activity.getColor(R.color.studio_ink))
    }
    @Test @Config(qualifiers = "w390dp-h844dp-night-xhdpi")
    fun coldStartUsesStudioDarkResources() {
        assertEquals(android.graphics.Color.parseColor("#111110"), rule.activity.getColor(R.color.studio_background))
        assertEquals(android.graphics.Color.parseColor("#EDEDEB"), rule.activity.getColor(R.color.studio_ink))
    }

    @Test fun calmBootLight() = boot(false)
    @Test fun calmBootDark() = boot(true)
    private fun boot(dark: Boolean) {
        rule.activity.actionBar?.hide()
        rule.setContent { CompanionTheme(mode = if (dark) AppearanceMode.DARK else AppearanceMode.LIGHT) { BootScreen() } }
        rule.onNodeWithText("Companion").assertIsDisplayed()
        rule.onNodeWithContentDescription("Companion logo").assertExists()
        rule.onNodeWithText("COMPANION / ESTABLISHING LINK").assertDoesNotExist()
        capture("boot-${if (dark) "dark" else "light"}")
    }

    @Test fun simpleBiometricLock() {
        var unlocks = 0
        rule.setContent { CompanionTheme { BiometricLockOverlay { unlocks++ } } }
        rule.onNodeWithText("Unlock Companion").assertIsDisplayed()
        rule.onNodeWithTag("lock.unlock").assertHeightIsAtLeast(48.dp).performClick()
        assertEquals(1, unlocks)
        capture("lock-light")
    }

    @Test @Config(qualifiers = "w700dp-h900dp-notnight-xhdpi")
    fun wideLayoutUsesTheSameDestinationsInARail() {
        rule.setContent { CompanionTheme { CompanionShell(CompanionState(origin = "https://fixture.invalid", tab = MainTab.THREADS),
            onOriginChange = {}, onConnect = {}, onSelectProfile = {}, onTab = {}, onOpenSession = {},
            onNewThread = {}, onCloseChat = {}, onDraftChange = {}, onSend = {}, onInterrupt = {}, onApproval = {}, imeVisible = false) } }
        rule.onNodeWithTag("navigation.rail").assertIsDisplayed()
        rule.onNodeWithTag("navigation.bar").assertDoesNotExist()
        listOf("bots", "threads", "voice", "device", "more").forEach {
            rule.onNodeWithTag("nav.$it").assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
        }
        capture("rail-light")
    }

    @Test fun moreLight() = more(false)
    @Test fun moreDark() = more(true)
    private fun more(dark: Boolean) {
        var opened = false
        rule.activity.actionBar?.hide()
        rule.setContent { CompanionTheme(mode = if (dark) AppearanceMode.DARK else AppearanceMode.LIGHT) {
            NavigationMoreSheet(CompanionState(), {}, {}, {}, onConnections = { opened = true })
        } }
        rule.onNodeWithTag("nav.appearance").assertIsDisplayed()
        rule.onNodeWithTag("nav.connections").assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        capture("more-${if (dark) "dark" else "light"}")
        rule.onNodeWithTag("nav.connections").performClick()
        assertTrue(opened)
    }

    @Test fun connectSampleCtaOpensTheFixtureDirectly() {
        var sample = 0
        var hosts = 0
        rule.setContent { CompanionTheme { CompanionShell(CompanionState(),
            onOriginChange = {}, onConnect = {}, onSelectProfile = {}, onTab = {}, onOpenSession = {},
            onNewThread = {}, onCloseChat = {}, onDraftChange = {}, onSend = {}, onInterrupt = {}, onApproval = {},
            onBackendConnections = { hosts++ }, onExploreSample = { sample++ }, imeVisible = false) } }
        rule.onNodeWithTag("connect.sample").assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
        assertEquals(1, sample)
        assertEquals(0, hosts)
    }

    @Test fun connectLargeLight() = connect(false)
    @Test fun connectLargeDark() = connect(true)
    private fun connect(dark: Boolean) {
        org.robolectric.RuntimeEnvironment.setFontScale(1.5f)
        rule.activity.actionBar?.hide()
        rule.setContent { CompanionTheme(mode = if (dark) AppearanceMode.DARK else AppearanceMode.LIGHT) {
            app.hermes.companion.connect.ConnectScreen(origin = "https://fixture.invalid", loading = false, error = null,
                onOriginChange = {}, onConnect = {}, authRequired = true)
        } }
        rule.onNodeWithTag("connect.go").assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        capture("connect-${if (dark) "dark" else "light"}-fs150-top")
        val helper = rule.onNodeWithText(app.hermes.companion.connect.ConnectHelperText)
        helper.performScrollTo().assertIsDisplayed()
        val helperBounds = helper.fetchSemanticsNode().boundsInRoot
        val ctaBounds = rule.onNodeWithTag("connect.go").fetchSemanticsNode().boundsInRoot
        assertTrue("Helper must scroll fully clear of the pinned CTA", helperBounds.bottom <= ctaBounds.top)
        capture("connect-${if (dark) "dark" else "light"}-fs150-helper")
    }

    private fun assertWrappingText() {
        rule.waitForIdle()
        rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult), useUnmergedTree = true)
            .fetchSemanticsNodes().forEach { node ->
                val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
                layouts.forEach { layout ->
                    // Paragraph intrinsic widths round to integer pixels; tolerate <1 px only.
                    assertFalse("Clipped Studio text: ${layout.layoutInput.text} size=${layout.size} c=${layout.layoutInput.constraints} h=${layout.didOverflowHeight} lines=${layout.lineCount}", layout.multiParagraph.height > layout.size.height + 1f ||
                        (0 until layout.lineCount).any { layout.isLineEllipsized(it) || layout.getLineRight(it) > layout.multiParagraph.width + 1f })
                }
            }
    }

    private fun capture(name: String) {
        rule.waitForIdle()
        val decor = rule.activity.window.decorView
        val bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
        rule.runOnIdle {
            val roots = android.view.inspector.WindowInspector.getGlobalWindowViews().filter { it.isShown && it.width > 0 }
            if (roots.isEmpty()) decor.draw(Canvas(bitmap)) else roots.forEach { it.draw(Canvas(bitmap)) }
        }
        File("build/reports/studio/$name.png").apply { parentFile.mkdirs() }.outputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        bitmap.recycle()
    }
}
