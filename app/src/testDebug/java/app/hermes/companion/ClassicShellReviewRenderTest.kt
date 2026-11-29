package app.hermes.companion

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import app.hermes.companion.design.CompanionTheme
import app.hermes.companion.model.*
import app.hermes.companion.profiles.ProfileBottomSheet
import app.hermes.companion.settings.*
import java.io.File
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

/**
 * Visual review of the classic shell (the one a native Hermes host uses) with realistic data.
 * Captures only; writes build/reports/classic-review/<name>.png for design review.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = android.app.Application::class, qualifiers = "w360dp-h780dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ClassicShellReviewRenderTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private var screen by mutableStateOf(CompanionState())
    private var view by mutableStateOf("shell")
    private val owner = BotOwner("http://fixture", "ash")
    private val profiles = listOf(ProfileRef("ash", "ash", "A", "anthropic/claude-sonnet", sessionCount = 12),
        ProfileRef("knight", "knight", "K", "openai/gpt-5", sessionCount = 4), ProfileRef("coder", "coder", "C"), ProfileRef("default", "default", "D"))
    private val bots = listOf(
        NativeBot(owner.copy(profile = "knight"), "knight", preview = "what'z up", updatedAt = 1763980000000, metadataRevision = 0),
        NativeBot(owner, "ash", preview = "Personal · mail.me@example.com · 0 unread\nNone. Side · raju", updatedAt = 1762850000000, metadataRevision = 0),
        NativeBot(owner.copy(profile = "default"), "default", metadataRevision = 0),
        NativeBot(owner.copy(profile = "coder"), "coder", metadataRevision = 0))
    private val room = RoomRef("launch", "Launch team", listOf(RoomParticipant("coder", "COD"), RoomParticipant("ops", "OPS"), RoomParticipant("ash", "ASH")), seq = 6, messageCount = 6)

    private fun populated() = CompanionState(origin = "http://fixture", hostName = "Primary Host", activeProfileId = "ash",
        pairingPhase = PairingPhase.PAIRED, deviceId = "fixture", companionAvailability = CompanionAvailability.AVAILABLE,
        profiles = profiles,
        botMode = BotModeState(owner = owner, bots = bots, groups = emptyList(), capabilities = NativeGroupCapabilities(true, setOf("groups.send", "groups.create"))),
        sessions = listOf(SessionRef("design", "ash", "Plan the weekend trip", 1764150000000, messageCount = 12, pinned = true, preview = "Booked the train for Saturday morning."),
            SessionRef("release", "ash", "Release checklist and Android build verification", 1764140000000, unread = true, messageCount = 26, preview = "Personal · me@example.com · 2 unread · inbox"),
            SessionRef("notes", "ash", "A very long conversation title that should truncate gracefully instead of pushing out its timestamp", 1763998000000, messageCount = 8, preview = "Here are the notes from Tuesday.")),
        rooms = listOf(room),
        cronJobs = listOf(CronJob("daily", "Daily project summary and outstanding work", scheduleDisplay = "Every weekday at 09:00", nextRunAt = "Tomorrow, 09:00", profile = "ash", lastStatus = "ok"),
            CronJob("weekly", "Weekly dependency review", scheduleDisplay = "Every Friday at 18:00", enabled = false, profile = "coder")),
        gitStatus = GitStatus(branch = "builder/release-revamp", stagedFiles = listOf("app/src/main/java/app/hermes/companion/CompanionShell.kt"),
            modifiedFiles = listOf("feature-chat/src/main/java/app/hermes/companion/chat/ChatScreen.kt"), untrackedFiles = listOf("docs/design-review.md")),
        agentSessions = listOf(AgentSession("agent-one", "codex", title = "Review Android layouts", cwd = "/work/hermes-companion-app", status = "running", lastLine = "Checking the conversation controls"),
            AgentSession("agent-two", "claude", title = "Prepare the release summary", cwd = "/work/hermes", status = "waiting_input")),
        hud = GatewayHud(gateway = HudState.ON, api = HudState.ON),
        modelCatalog = ModelCatalog("claude-sonnet", "anthropic", listOf(ModelOption("claude-sonnet", "anthropic", "Claude Sonnet"))),
        savedGateways = listOf(SavedGateway("lab", "Primary Host", "http://100.85.151.99:9120", isActive = true), SavedGateway("hub", "hub-11", "http://100.88.4.63:9120")),
        hostMetrics = HostMetrics(cpu = HostCpuMetrics(24.5, 4)),
        deviceLabel = "Samsung Galaxy S22", externalHands = true, externalHandsReachable = true,
    )
    private val chatMessages = listOf(
        ChatMessage("u", MessageRole.USER, "Can you summarise the release checks?", delivery = MessageDelivery.SENT),
        ChatMessage("a", MessageRole.ASSISTANT, "The Android build is ready.\n\n- Conversation controls are tested\n- Model changes are scoped to this chat\n- Spoken validation is still pending\n\nReview `ChatScreen.kt` before the next build."))
    private val roomMessages = listOf(
        ChatMessage("u", MessageRole.USER, "Gateway restarted twice, who owns it?", delivery = MessageDelivery.SENT),
        ChatMessage("c", MessageRole.ASSISTANT, "Ticket mint fails after 30s. @ops can you pull the journal?", speaker = "coder"),
        ChatMessage("p", MessageRole.ASSISTANT, "", speaker = "ash", passed = true),
        ChatMessage("o", MessageRole.ASSISTANT, "Journal shows two restarts at 02:14 and 02:31.", speaker = "ops"))

    private fun mount(fontScale: Float) {
        org.robolectric.RuntimeEnvironment.setFontScale(fontScale)
        rule.activity.actionBar?.hide()
        rule.setContent { CompanionTheme {
            CompositionLocalProvider(LocalDensity provides Density(2f, fontScale)) {
                Box(Modifier.fillMaxSize()) {
                    when (view) {
                        "settings" -> SettingsBottomSheet(screen, {}, { _, _ -> }, {}, {}, onToggleStay = {},
                            onNtfyTopicChange = {}, onSaveNtfy = {}, onDisconnect = {}, onDismiss = {})
                        "profiles" -> ProfileBottomSheet(profiles, "ash", {}, {}, {})
                        "voice" -> VoiceControlsSheet(screen.copy(voiceStreamState = VoiceStreamState.LISTENING), {}, {}, AudioRouteActions.None, {}, {})
                        "appearance" -> AppearanceScreen(AppearancePreferences(), {}, {}, {}, {})
                        else -> CompanionShell(screen, onOriginChange = {}, onConnect = {}, onSelectProfile = {}, onTab = {},
                            onOpenSession = {}, onNewThread = {}, onCloseChat = {}, onDraftChange = {}, onSend = {}, onInterrupt = {}, onApproval = {}, imeVisible = false)
                    }
                }
            }
        } }
        rule.mainClock.advanceTimeBy(500)
    }
    @After fun restoreFontScale() { org.robolectric.RuntimeEnvironment.setFontScale(1f) }
    private fun capture(name: String) {
        rule.mainClock.advanceTimeBy(600)
        rule.waitForIdle()
        val decor = rule.activity.window.decorView
        val bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
        rule.runOnIdle {
            val canvas = Canvas(bitmap)
            val windows = android.view.inspector.WindowInspector.getGlobalWindowViews().filter { it.isShown && it.width > 0 && it.height > 0 }
            if (windows.isEmpty()) decor.draw(canvas) else windows.forEach { it.draw(canvas) }
        }
        val file = File("build/reports/classic-review/$name.png")
        file.parentFile?.mkdirs()
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }
    private fun review(font: Float, theme: String) {
        val s = "${theme}-${font}x"
        mount(font)
        listOf(MainTab.BOTS, MainTab.THREADS, MainTab.DEVICE, MainTab.GATEWAY, MainTab.PROFILES, MainTab.REMINDERS, MainTab.CONSOLE, MainTab.REVIEW).forEach { tab ->
            rule.runOnIdle { screen = populated().copy(tab = tab) }
            capture("${tab.name.lowercase()}-$s")
        }
        rule.runOnIdle { screen = populated().copy(tab = MainTab.THREADS, openSessionId = "design", messages = chatMessages) }
        capture("chat-$s")
        rule.runOnIdle { screen = populated().copy(tab = MainTab.THREADS, openSessionId = "design", messages = chatMessages, voiceStreamState = VoiceStreamState.LISTENING) }
        capture("voice-dock-$s")
        rule.runOnIdle { screen = populated().copy(tab = MainTab.THREADS, openRoomId = room.id, openRoom = room, messages = roomMessages) }
        capture("room-$s")
        rule.runOnIdle { screen = populated().copy(tab = MainTab.BOTS) }
        rule.onNodeWithTag("nav.more").performClick()
        capture("more-$s")
        listOf("settings", "profiles", "voice", "appearance").forEach { mode ->
            rule.runOnIdle { screen = populated(); view = mode }
            capture((if (mode == "profiles") "profile-sheet" else mode) + "-$s")
        }
    }
    @Test fun lightReview() = review(1f, "light")
    @Config(qualifiers = "w360dp-h780dp-night-xhdpi") @Test fun darkReview() = review(1f, "dark")
    @Test fun lightLargeReview() = review(1.5f, "light")
    @Config(qualifiers = "w360dp-h780dp-night-xhdpi") @Test fun darkLargeReview() = review(1.5f, "dark")
}
