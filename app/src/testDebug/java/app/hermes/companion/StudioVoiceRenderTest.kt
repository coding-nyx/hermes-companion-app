package app.hermes.companion

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import app.companion.backend.*
import app.hermes.companion.backend.BackendWorkspaceScreen
import app.hermes.companion.backend.SAMPLE_PHONE
import app.hermes.companion.backend.SAMPLE_SPEAKER
import app.hermes.companion.backend.sampleRoutes
import app.hermes.companion.design.CompanionTheme
import app.hermes.companion.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.emptyFlow
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Real Studio destinations and callbacks, with no network, audio service or microphone. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = android.app.Application::class, qualifiers = "w390dp-h844dp-notnight-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StudioVoiceRenderTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val restoration by lazy { StateRestorationTester(rule) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var coordinator: BackendCoordinator
    private var companion by mutableStateOf(CompanionState())
    private var starts = 0
    private var stops = 0
    private var mutes = 0
    private var speakers = 0
    private var hermesTools = 0
    private var dictations = 0
    private var reads = 0
    private var readRetries = 0
    private var noticeDismissals = 0
    private var endVoiceOnDispose = false
    private lateinit var insetView: android.view.View
    private val connection = AgentConnection.create(AgentRuntime.HERMES, "http://127.0.0.1:8787", "Fixture host")
    private val knight = AgentBot("knight", "Knight", agent = "knight")
    private val coder = AgentBot("coder", "Coder", agent = "coder")

    @After fun close() {
        if (::coordinator.isInitialized) coordinator.close()
        scope.cancel()
        org.robolectric.RuntimeEnvironment.setFontScale(1f)
    }

    private fun listening() = CompanionState(origin = connection.endpoint, hostName = "Fixture host",
        activeProfileId = "knight", voiceSessionTitle = "Knight live session", voiceStreamState = VoiceStreamState.LISTENING,
        voiceMicrophoneReady = true, voiceRoutes = sampleRoutes(SAMPLE_SPEAKER))

    private fun mount(dark: Boolean = true, scale: Float = 1f, sample: Boolean = false,
        workspaceState: (BackendWorkspaceState) -> BackendWorkspaceState = { it }) {
        org.robolectric.RuntimeEnvironment.setFontScale(scale)
        rule.activity.actionBar?.hide()
        coordinator = BackendCoordinator(scope, PrototypeTestStore(), BackendFactory { _, _, _ ->
            check(!sample) { "The sample must never create a live host adapter" }
            FixtureBackend()
        })
        if (sample) coordinator.sample() else coordinator.openConnection(connection)
        restoration.setContent {
            EndVoiceDuringRecreation()
            insetView = androidx.compose.ui.platform.LocalView.current
            val state by coordinator.state.collectAsState()
            CompanionTheme(mode = if (dark) AppearanceMode.DARK else AppearanceMode.LIGHT) {
                BackendWorkspaceScreen(workspaceState(state), coordinator, {}, { hermesTools++ },
                    companionState = companion,
                    onStartOrOpenVoice = { check(!sample); starts++; companion = listening() },
                    onToggleVoiceMicrophone = { check(!sample); mutes++; companion = companion.copy(voiceMicrophoneMuted = !companion.voiceMicrophoneMuted) },
                    audioRoutes = AudioRouteActions(onSelect = { check(!sample); speakers++; companion = companion.copy(voiceRoutes = sampleRoutes(it ?: SAMPLE_SPEAKER)) }),
                    onStopVoiceStream = { check(!sample); stops++; companion = companion.copy(voiceStreamState = VoiceStreamState.IDLE) },
                    onReturnToVoiceConversation = { check(!sample) },
                    onVoiceClick = { check(!sample); dictations++ },
                    onReadAloud = {
                        check(!sample); reads++
                        companion = companion.copy(voiceStreamState = VoiceStreamState.IDLE,
                            voiceNotice = "Voice ended so this message can be read aloud.")
                    },
                    onDismissVoiceNotice = ::dismissNotice,
                    onRetryReadAloud = ::retryReadAloud)
            }
        }
        rule.waitUntil(5_000) { coordinator.state.value.connection != null && !coordinator.state.value.connecting }
    }

    @Composable private fun EndVoiceDuringRecreation() {
        DisposableEffect(Unit) {
            onDispose {
                // The call can end while recreation has removed the UI but kept its saved state.
                if (endVoiceOnDispose) companion = companion.copy(voiceStreamState = VoiceStreamState.IDLE)
            }
        }
    }

    @Test fun liveVoiceSheetRestoresInDarkTheme() = restoreVoiceSheet(dark = true)
    @Test fun liveVoiceSheetRestoresWithLargeTextInLightTheme() = restoreVoiceSheet(dark = false, scale = 1.5f)
    private fun restoreVoiceSheet(dark: Boolean, scale: Float = 1f) {
        mount(dark, scale)
        rule.onNodeWithTag("nav.voice").performClick()
        rule.onNodeWithTag("voice.controls").assertIsDisplayed()
        restoration.emulateSavedInstanceStateRestore()
        rule.onNodeWithTag("voice.controls").assertIsDisplayed()
        rule.onNodeWithTag("voice.controls.subtitle").assertTextEquals("Knight live session")
        assertEquals("Restoring controls must not start or stop audio", 1, starts)
        assertEquals(0, stops)
    }

    @Test fun liveVoiceSheetDoesNotReopenIfCallEndsDuringRestoration() {
        mount()
        rule.onNodeWithTag("nav.voice").performClick()
        rule.onNodeWithTag("voice.controls").assertIsDisplayed()
        rule.runOnIdle { endVoiceOnDispose = true }
        restoration.emulateSavedInstanceStateRestore()
        rule.onNodeWithTag("voice.controls").assertDoesNotExist()
        rule.onNodeWithTag("voice.stage").assertDoesNotExist()
        // Clear the restored flag too, so a later call cannot reopen the old sheet.
        rule.runOnIdle { companion = listening() }
        rule.onNodeWithTag("voice.controls").assertDoesNotExist()
        assertEquals(1, starts)
        assertEquals(0, stops)
    }

    @Test fun liveVoiceSheetResetsWhenConnectionOwnerChanges() {
        var selectedConnection by mutableStateOf(connection)
        mount(workspaceState = { it.copy(connection = selectedConnection) })
        rule.onNodeWithTag("nav.voice").performClick()
        rule.onNodeWithTag("voice.controls").assertIsDisplayed()
        // Keep the origin and live stream unchanged, isolating the owner-key reset.
        rule.runOnIdle { selectedConnection = connection.copy(id = "other-owner") }
        rule.onNodeWithTag("voice.stage").assertIsDisplayed()
        rule.onNodeWithTag("voice.controls").assertDoesNotExist()
    }

    private fun mountClassic(dark: Boolean = true, scale: Float = 1f, openControls: Boolean = true) {
        org.robolectric.RuntimeEnvironment.setFontScale(scale)
        companion = listening()
        rule.activity.actionBar?.hide()
        restoration.setContent {
            EndVoiceDuringRecreation()
            CompanionTheme(mode = if (dark) AppearanceMode.DARK else AppearanceMode.LIGHT) {
                CompanionShell(companion, onOriginChange = {}, onConnect = {}, onSelectProfile = {},
                    onTab = {}, onOpenSession = {}, onNewThread = {}, onCloseChat = {},
                    onDraftChange = {}, onSend = {}, onInterrupt = {}, onApproval = {}, imeVisible = false,
                    onDismissVoiceNotice = ::dismissNotice, onRetryReadAloud = ::retryReadAloud)
            }
        }
        if (openControls) {
            rule.onNodeWithTag("voice.stage.open").performClick()
            rule.onNodeWithTag("voice.controls").assertIsDisplayed()
        }
    }

    private fun dismissNotice() {
        noticeDismissals++
        companion = companion.copy(voiceNotice = null, voiceNoticeRetryAvailable = false)
    }

    private fun retryReadAloud() {
        readRetries++
        companion = companion.copy(voiceNotice = "Starting Read aloud…", voiceNoticeRetryAvailable = false)
    }

    @Test fun studioReadAloudFailureDark() = readAloudFailure(studio = true, dark = true)
    @Test fun studioReadAloudFailureLight() = readAloudFailure(studio = true, dark = false)
    @Test fun studioReadAloudFailureLargeDark() = readAloudFailure(studio = true, dark = true, scale = 1.5f)
    @Test fun studioReadAloudFailureLargeLight() = readAloudFailure(studio = true, dark = false, scale = 1.5f)
    @Test fun classicReadAloudFailureDark() = readAloudFailure(studio = false, dark = true)
    @Test fun classicReadAloudFailureLight() = readAloudFailure(studio = false, dark = false)
    @Test fun classicReadAloudFailureLargeDark() = readAloudFailure(studio = false, dark = true, scale = 1.5f)
    @Test fun classicReadAloudFailureLargeLight() = readAloudFailure(studio = false, dark = false, scale = 1.5f)

    private fun readAloudFailure(studio: Boolean, dark: Boolean, scale: Float = 1f) {
        if (studio) mount(dark, scale) else mountClassic(dark, scale, openControls = false)
        rule.runOnIdle {
            companion = companion.copy(voiceStreamState = VoiceStreamState.IDLE,
                voiceNotice = "Couldn't start Read aloud", voiceNoticeRetryAvailable = true)
        }
        rule.onNodeWithTag("voice.notice").assertIsDisplayed()
        rule.onNodeWithText("Couldn't start Read aloud").assertIsDisplayed()
        listOf("Retry", "Dismiss").forEach { label ->
            rule.onNodeWithText(label).assertIsDisplayed().assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
        }
        capture("${if (studio) "studio" else "classic"}-read-aloud-retry-${theme(dark)}-fs${(scale * 100).toInt()}")
        rule.onNodeWithText("Retry").performClick()
        assertEquals(1, readRetries)
        rule.onNodeWithText("Starting Read aloud…").assertIsDisplayed()
        rule.onNodeWithText("Retry").assertDoesNotExist()
        rule.onNodeWithText("Dismiss").performClick()
        assertEquals(1, noticeDismissals)
        rule.onNodeWithTag("voice.notice").assertDoesNotExist()
        assertEquals(0, starts + reads)
    }

    @Test fun classicVoiceSheetRestoresWhileCallIsActive() {
        mountClassic()
        restoration.emulateSavedInstanceStateRestore()
        rule.onNodeWithTag("voice.controls").assertIsDisplayed()
    }

    @Test fun classicVoiceSheetDoesNotReopenIfCallEndsDuringRestoration() {
        mountClassic()
        rule.runOnIdle { endVoiceOnDispose = true }
        restoration.emulateSavedInstanceStateRestore()
        rule.onNodeWithTag("voice.controls").assertDoesNotExist()
        rule.runOnIdle { companion = listening() }
        rule.onNodeWithTag("voice.controls").assertDoesNotExist()
    }

    @Test fun classicVoiceSheetResetsWhenOriginChanges() {
        mountClassic()
        rule.runOnIdle { companion = companion.copy(origin = "http://127.0.0.1:8788") }
        rule.onNodeWithTag("voice.stage").assertIsDisplayed()
        rule.onNodeWithTag("voice.controls").assertDoesNotExist()
    }

    @Test fun liveVoiceLight() = voice(false)
    @Test fun liveVoiceDark() = voice(true)
    @Test fun liveVoiceLargeLight() = voice(false, 1.5f)
    @Test fun liveVoiceLargeDark() = voice(true, 1.5f)
    private fun voice(dark: Boolean, scale: Float = 1f) {
        mount(dark, scale)
        rule.runOnIdle { coordinator.section("Connections") }
        rule.onNodeWithTag("backend.capability.Voice").assertIsDisplayed()
        rule.onNode(hasText("Available") and hasParent(hasTestTag("backend.capability.Voice")), useUnmergedTree = true).assertIsDisplayed()
        capture("connections-${theme(dark)}-fs${(scale * 100).toInt()}")
        rule.onNodeWithTag("nav.voice").assertHeightIsAtLeast(48.dp).performClick()
        rule.onNodeWithTag("voice.controls.subtitle").assertTextEquals("Knight live session")
        rule.onNodeWithTag("voice.controls").assertIsDisplayed()
        rule.onNodeWithTag("voice.stage").assertIsDisplayed()
        rule.onAllNodesWithText("Listening", useUnmergedTree = true).assertCountEquals(2)
        // Call controls read like a phone call: one word each, with on/off as state, not as label text.
        rule.onNodeWithTag("voice.controls.title").assertTextEquals("knight")
        rule.onNodeWithTag("voice.controls.mute").assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.StateDescription, "On"))
        rule.onNodeWithTag("voice.stage.speaker").assertIsDisplayed().assertContentDescriptionContains("Audio plays on Speaker", substring = true)
        rule.onNodeWithTag("voice.controls.stop").assertIsDisplayed().assert(hasText("End"))
        rule.onNodeWithTag("voice.level").assertIsDisplayed()
        rule.onNodeWithText("Open Hermes controls").assertDoesNotExist()
        listOf("voice.controls.mute", "voice.stage.speaker", "voice.controls.stop").forEach {
            rule.onNodeWithTag(it).assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
        }
        assertEquals(1, starts)
        assertEquals(0, hermesTools)
        assertTrue(coordinator.state.value.visible)
        capture("voice-${theme(dark)}-fs${(scale * 100).toInt()}")
        rule.onNodeWithTag("voice.controls.mute").performClick()
        assertEquals(1, mutes)
        rule.onNodeWithText("Speak when you are ready.").assertDoesNotExist()
        rule.onNodeWithText("Your mic is muted.").assertIsDisplayed()
        rule.onNodeWithTag("voice.stage.speaker").performClick()
        rule.onNodeWithTag("voice.route.row.$SAMPLE_PHONE").performClick()
        rule.mainClock.advanceTimeBy(600); rule.waitForIdle()
        rule.onNodeWithTag("voice.stage.speaker").assertContentDescriptionContains("Audio plays on Phone", substring = true)
        assertEquals(1, speakers)
        rule.onNodeWithTag("voice.controls.stop").performClick()
        rule.onNodeWithTag("voice.controls").assertDoesNotExist()
        assertEquals(1, stops)
    }

    @Test fun sampleVoiceOnlyMutatesDemoControls() {
        mount(sample = true)
        rule.onNodeWithTag("nav.voice").performClick()
        rule.onNodeWithTag("voice.controls.title").assertTextEquals("Coder")
        rule.onNodeWithTag("voice.controls.mute").performClick()
        assertTrue(rule.onAllNodesWithText("Mic muted", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        rule.onNodeWithTag("voice.stage.speaker").performClick()
        rule.onNodeWithTag("voice.route.row.$SAMPLE_PHONE").performClick()
        rule.mainClock.advanceTimeBy(600); rule.waitForIdle()
        rule.onNodeWithTag("voice.stage.speaker").assertContentDescriptionContains("Audio plays on Phone", substring = true)
        rule.onNodeWithTag("voice.controls.stop").performClick()
        rule.onNodeWithTag("voice.controls").assertDoesNotExist()
        assertEquals(0, starts + stops + mutes + speakers + dictations + reads + hermesTools)
        assertEquals(VoiceStreamState.IDLE, companion.voiceStreamState)
        assertFalse(coordinator.state.value.capabilities.voice)
    }

    @Test fun liveDeviceKeepsPhoneControlUnavailable() {
        mount()
        rule.onNodeWithTag("nav.device").performClick()
        rule.onNodeWithText("Phone control is set up in Hermes").assertIsDisplayed()
        rule.onNodeWithText("You can stop control at any time from Hands.").assertIsDisplayed()
        rule.onNodeWithText("Open Hermes controls").assertIsDisplayed()
        rule.onNodeWithTag("device.arm").assertDoesNotExist()
        assertFalse(coordinator.state.value.capabilities.device)
        assertEquals(0, starts + hermesTools)
        capture("device-dark")
    }

    @Test fun changingBotsDuringLiveVoiceRequiresConfirmation() {
        mount()
        rule.runOnIdle { companion = listening() }
        rule.onNodeWithTag("backend.bot.coder").performClick()
        rule.onNodeWithText("End voice to switch conversations?").assertIsDisplayed()
        assertNull(coordinator.state.value.thread)
        rule.onNodeWithText("Stay here").performClick()
        assertEquals(0, stops)
        assertTrue(companion.isVoiceStreamActive)
        rule.onNodeWithTag("backend.bot.coder").performClick()
        rule.onNodeWithText("End voice and switch").performClick()
        rule.waitUntil(5_000) { coordinator.state.value.thread?.botId == coder.id }
        assertEquals(1, stops)
        assertFalse(companion.isVoiceStreamActive)
        assertTrue(coordinator.state.value.visible)
    }

    @Test fun agentSwitcherShowsTheRetainedVoiceBotAfterReturningToTheRoster() {
        mount()
        rule.onNodeWithTag("backend.bot.knight").performClick()
        rule.waitUntil(5_000) { coordinator.state.value.thread != null && !coordinator.state.value.loadingHistory }
        rule.onNodeWithTag("backend.chat.back").performClick()
        rule.onNodeWithTag("context.agent").performClick()
        rule.onNodeWithTag("nav.profile.sheet.knight").assertIsSelected()
        rule.onNodeWithTag("nav.profile.sheet.coder").assertIsNotSelected()
        assertEquals(knight.id, studioVoiceTarget(coordinator.state.value).profile)
        assertEquals(0, starts)
    }

    @Test fun switchingAgentFromChatKeepsCallUntilConfirmed() {
        mount()
        rule.onNodeWithTag("backend.bot.knight").performClick()
        rule.waitUntil(5_000) { coordinator.state.value.thread != null && !coordinator.state.value.loadingHistory }
        rule.runOnIdle { companion = listening() }
        rule.onNodeWithTag("context.agent").performClick()
        rule.onNodeWithTag("nav.profile.sheet.coder").performClick()
        rule.onNodeWithText("End voice to switch conversations?").assertIsDisplayed()
        assertEquals(knight.id, coordinator.state.value.thread?.botId)
        assertEquals(0, stops)
        rule.onNodeWithText("End voice and switch").performClick()
        rule.waitUntil(5_000) { coordinator.state.value.thread?.botId == coder.id }
        assertEquals(1, stops)
    }

    @Test fun liveChatDockSharesComposerInsetsAndRealAudioCallbacks() {
        mount()
        rule.onNodeWithTag("backend.bot.knight").performClick()
        rule.waitUntil(5_000) { coordinator.state.value.thread != null && !coordinator.state.value.loadingHistory }
        rule.runOnIdle { companion = listening() }
        rule.onNodeWithTag("voice.stage").assertIsDisplayed()
        rule.onNodeWithTag("nav.voice").assertDoesNotExist()
        val density = rule.activity.resources.displayMetrics.density
        val navigationBottom = (24 * density).toInt()
        val keyboardBottom = (240 * density).toInt()
        fun insets(ime: Int) {
            rule.runOnIdle {
                androidx.core.view.ViewCompat.dispatchApplyWindowInsets(insetView,
                    androidx.core.view.WindowInsetsCompat.Builder()
                        .setInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars(), androidx.core.graphics.Insets.of(0, 0, 0, navigationBottom))
                        .setVisible(androidx.core.view.WindowInsetsCompat.Type.navigationBars(), true)
                        .setInsets(androidx.core.view.WindowInsetsCompat.Type.ime(), androidx.core.graphics.Insets.of(0, 0, 0, ime))
                        .setVisible(androidx.core.view.WindowInsetsCompat.Type.ime(), ime > 0).build())
            }
            rule.waitForIdle()
        }
        insets(0)
        val workspace = rule.onNodeWithTag("backend.workspace").fetchSemanticsNode().boundsInRoot
        val dock = rule.onNodeWithTag("voice.stage").fetchSemanticsNode().boundsInRoot
        assertTrue(dock.bottom <= workspace.bottom - navigationBottom)
        val composer = rule.onNodeWithTag("chat.composer").fetchSemanticsNode().boundsInRoot
        assertEquals(workspace.bottom, composer.bottom, 1f)
        capture("chat-dock-dark")
        insets(keyboardBottom)
        val keyboardDock = rule.onNodeWithTag("voice.stage").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertEquals("IME replaces rather than adds the navigation inset", (keyboardBottom - navigationBottom).toFloat(), dock.bottom - keyboardDock.bottom, 1f)
        capture("chat-dock-ime-dark")
        insets(0)
        rule.onNodeWithTag("chat.voice").performClick()
        assertEquals(1, dictations)
        rule.onNodeWithTag("voice.stage.open").performClick()
        rule.onNodeWithTag("voice.controls.subtitle").assertTextEquals("Knight live session")
        assertEquals("Opening an active call must not toggle it off", 0, starts)
        rule.onNodeWithContentDescription("Close voice controls").performClick()
        rule.onNodeWithContentDescription("Read answer aloud").performClick()
        assertEquals(1, reads)
        rule.onNodeWithTag("voice.stage").assertDoesNotExist()
        rule.onNodeWithText("Voice ended so this message can be read aloud.").assertIsDisplayed()
        capture("chat-read-aloud-notice-dark")
    }

    @Test fun voiceStagesLight() = voiceStages(dark = false)
    @Test fun voiceStagesDark() = voiceStages(dark = true)
    @Test fun voiceStagesLargeLight() = voiceStages(dark = false, scale = 1.5f)
    @Test fun voiceStagesLargeDark() = voiceStages(dark = true, scale = 1.5f)

    /** Every orb stage on the call screen: preparing, listening, hearing, waiting, speaking and muted. */
    private fun voiceStages(dark: Boolean, scale: Float = 1f) {
        org.robolectric.RuntimeEnvironment.setFontScale(scale)
        rule.activity.actionBar?.hide()
        val captions = listOf(VoiceCaption("user", "Did the reconnect test pass?"),
            VoiceCaption("assistant", "Yes. All twelve reconnect cases pass, including the 30-second expiry."))
        val stages = listOf(
            "preparing" to listening().copy(voiceMicrophoneReady = false),
            "listening" to listening(),
            "hearing" to listening().copy(voiceHearing = true, voiceTranscript = captions.take(1)),
            "waiting" to listening().copy(voiceStreamState = VoiceStreamState.THINKING, voiceTranscript = captions.take(1)),
            "speaking" to listening().copy(voiceStreamState = VoiceStreamState.SPEAKING, voiceTranscript = captions),
            "muted" to listening().copy(voiceStreamState = VoiceStreamState.MUTED, voiceMicrophoneMuted = true, voiceTranscript = captions),
        )
        var current by mutableStateOf(stages.first().second)
        var interrupts = 0
        rule.setContent {
            CompanionTheme(mode = if (dark) AppearanceMode.DARK else AppearanceMode.LIGHT) {
                VoiceControlsSheet(current, onDismiss = {}, onMute = {}, routes = AudioRouteActions.None, onStop = {}, onConversation = {},
                    onInterrupt = { interrupts++ })
            }
        }
        app.hermes.companion.voice.VoiceInputLevel.level.value = 0.6f
        try { stages.forEach { (name, state) ->
            rule.runOnIdle { current = state }
            rule.onNodeWithTag("voice.level").assertIsDisplayed()
            listOf("voice.controls.mute", "voice.stage.speaker", "voice.controls.stop").forEach {
                rule.onNodeWithTag(it).assertIsDisplayed().assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
            }
            // At most the latest two captions: what you said and what Hermes is saying.
            assertTrue(rule.onAllNodesWithText("Did the reconnect test pass?", substring = true).fetchSemanticsNodes().size <= 1)
            if (name == "speaking") rule.onNodeWithTag("voice.controls.interrupt").assertIsDisplayed().performClick()
            else rule.onNodeWithTag("voice.controls.interrupt").assertDoesNotExist()
            capture("stage-$name-${theme(dark)}-fs${(scale * 100).toInt()}")
        } } finally {
            // A global flow: never leak a level into the next test.
            app.hermes.companion.voice.VoiceInputLevel.level.value = 0f
        }
        assertEquals(1, interrupts)
    }

    @Test fun chatVoiceScreenRespectsSafeAreaLight() = chatVoiceSafeArea(dark = false, scale = 1f)
    @Test fun chatVoiceScreenRespectsSafeAreaLargeDark() = chatVoiceSafeArea(dark = true, scale = 1.5f)
    private fun chatVoiceSafeArea(dark: Boolean, scale: Float) {
        mount(dark, scale)
        rule.onNodeWithTag("backend.bot.knight").performClick()
        rule.waitUntil(5_000) { coordinator.state.value.thread != null && !coordinator.state.value.loadingHistory }
        rule.runOnIdle {
            companion = listening().copy(
                voiceTranscript = List(2) {
                    VoiceCaption(if (it % 2 == 0) "user" else "assistant", "Longer conversation turn #$it to fill the voice transcript area.")
                },
            )
        }
        rule.onNodeWithTag("voice.stage.open").performClick()
        rule.onNodeWithTag("voice.controls").assertIsDisplayed()
        assertVoiceSafeAreaAndBackDismissal("studio-chat-voice-${theme(dark)}-fs${(scale * 100).toInt()}")
        assertNotNull("Dismissing voice controls must stay in the open chat", coordinator.state.value.thread)
    }

    @Test fun classicChatVoiceScreenRespectsSafeAreaAndBackDismissal() {
        val session = SessionRef("voice-session", "knight", "Knight live session", 0)
        var chatClosed = 0
        org.robolectric.RuntimeEnvironment.setFontScale(1.5f)
        companion = listening().copy(
            tab = MainTab.THREADS,
            openSessionId = session.id,
            openSessionRef = session,
            voiceTranscript = List(2) {
                VoiceCaption(if (it % 2 == 0) "user" else "assistant", "Classic chat voice turn #$it.")
            },
        )
        rule.activity.actionBar?.hide()
        restoration.setContent {
            insetView = androidx.compose.ui.platform.LocalView.current
            CompanionTheme(mode = AppearanceMode.DARK) {
                CompanionShell(
                    companion,
                    onOriginChange = {}, onConnect = {}, onSelectProfile = {},
                    onTab = {}, onOpenSession = {}, onNewThread = {}, onCloseChat = { chatClosed++ },
                    onDraftChange = {}, onSend = {}, onInterrupt = {}, onApproval = {}, imeVisible = false,
                )
            }
        }
        rule.onNodeWithTag("voice.stage.open").performClick()
        rule.onNodeWithTag("voice.controls").assertIsDisplayed()
        assertVoiceSafeAreaAndBackDismissal("classic-chat-voice-dark-fs150")
        assertEquals("Back from voice controls must not close the chat", 0, chatClosed)
        rule.onNodeWithTag("chat.composer").assertIsDisplayed()
    }

    private fun assertVoiceSafeAreaAndBackDismissal(captureName: String) {
        val density = rule.activity.resources.displayMetrics.density
        val statusTop = (36 * density).toInt()
        val navigationBottom = (48 * density).toInt()
        val cutoutLeft = (20 * density).toInt()
        val keyboardBottom = (240 * density).toInt()
        fun dispatchInsets(ime: Int) {
            rule.runOnIdle {
                val cutout = androidx.core.view.DisplayCutoutCompat(
                    androidx.core.graphics.Insets.of(cutoutLeft, statusTop, 0, 0),
                    android.graphics.Rect(0, 0, cutoutLeft, statusTop),
                    null, null, null, androidx.core.graphics.Insets.NONE,
                )
                androidx.core.view.ViewCompat.dispatchApplyWindowInsets(
                    insetView,
                    androidx.core.view.WindowInsetsCompat.Builder()
                        .setInsets(androidx.core.view.WindowInsetsCompat.Type.statusBars(), androidx.core.graphics.Insets.of(0, statusTop, 0, 0))
                        .setVisible(androidx.core.view.WindowInsetsCompat.Type.statusBars(), true)
                        .setInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars(), androidx.core.graphics.Insets.of(0, 0, 0, navigationBottom))
                        .setVisible(androidx.core.view.WindowInsetsCompat.Type.navigationBars(), true)
                        .setInsets(androidx.core.view.WindowInsetsCompat.Type.displayCutout(), androidx.core.graphics.Insets.of(cutoutLeft, statusTop, 0, 0))
                        .setDisplayCutout(cutout)
                        .setInsets(androidx.core.view.WindowInsetsCompat.Type.ime(), androidx.core.graphics.Insets.of(0, 0, 0, ime))
                        .setVisible(androidx.core.view.WindowInsetsCompat.Type.ime(), ime > 0)
                        .build(),
                )
            }
            rule.waitForIdle()
        }
        dispatchInsets(0)
        val rootHeight = insetView.height.toFloat()
        val rootWidth = insetView.width.toFloat()
        val controls = rule.onNodeWithTag("voice.controls").fetchSemanticsNode().boundsInRoot
        assertTrue("Top must clear status bar and cutout: ${controls.top} >= $statusTop", controls.top >= statusTop - 1f)
        assertTrue("Left must clear cutout: ${controls.left} >= $cutoutLeft", controls.left >= cutoutLeft - 1f)
        assertTrue("Right must stay within root: ${controls.right} <= $rootWidth", controls.right <= rootWidth + 1f)
        assertTrue("Bottom must clear navigation bar: ${controls.bottom} <= ${rootHeight - navigationBottom}", controls.bottom <= rootHeight - navigationBottom + 1f)
        listOf("voice.controls.mute", "voice.stage.speaker", "voice.controls.stop").forEach { tag ->
            val button = rule.onNodeWithTag(tag).assertIsDisplayed().assertHeightIsAtLeast(48.dp)
                .fetchSemanticsNode().boundsInRoot
            assertTrue("$tag overflows below safe bottom: ${button.bottom} > ${rootHeight - navigationBottom}", button.bottom <= rootHeight - navigationBottom + 1f)
            assertTrue("$tag clips above safe top: ${button.top} < ${controls.top}", button.top >= controls.top - 1f)
        }
        capture(captureName)
        dispatchInsets(keyboardBottom)
        val stopWithIme = rule.onNodeWithTag("voice.controls.stop").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("Controls must clear IME when dismissing from chat: ${stopWithIme.bottom} <= ${rootHeight - keyboardBottom}",
            stopWithIme.bottom <= rootHeight - keyboardBottom + 1f)
        rule.runOnIdle { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
        rule.onNodeWithTag("voice.controls").assertDoesNotExist()
    }

    private fun theme(dark: Boolean) = if (dark) "dark" else "light"
    private fun capture(name: String) {
        rule.waitForIdle()
        val decor = rule.activity.window.decorView
        val bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
        rule.runOnIdle {
            val roots = android.view.inspector.WindowInspector.getGlobalWindowViews().filter { it.isShown && it.width > 0 }
            if (roots.isEmpty()) decor.draw(Canvas(bitmap)) else roots.forEach { it.draw(Canvas(bitmap)) }
        }
        File("build/reports/studio-voice/$name.png").apply { parentFile?.mkdirs() }.outputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        bitmap.recycle()
    }

    private inner class FixtureBackend : AgentBackend {
        override val connection get() = this@StudioVoiceRenderTest.connection
        override suspend fun connect() = AgentHandshake("Fixture host", AgentCapabilities(voice = true))
        override suspend fun bots() = listOf(knight, coder)
        override suspend fun threads(bot: AgentBot) = listOf(AgentThread("session-${bot.agent}", bot.id, bot.name))
        override suspend fun open(bot: AgentBot) = threads(bot).single()
        override suspend fun history(thread: AgentThread) = listOf(ChatMessage("answer", MessageRole.ASSISTANT, "A live host answer."))
        override fun send(thread: AgentThread, text: String, operation: String) = emptyFlow<app.companion.backend.AgentEvent>()
        override suspend fun interrupt(thread: AgentThread) = Unit
        override suspend fun approve(thread: AgentThread, request: String, decision: String) = Unit
        override fun close() = Unit
    }
}
