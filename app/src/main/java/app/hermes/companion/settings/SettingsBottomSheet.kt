package app.hermes.companion.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.hermes.companion.CompanionState
import app.hermes.companion.MainTab
import app.hermes.companion.design.*
import app.hermes.companion.device.BatteryBackgroundPolicy
import app.hermes.companion.model.SpeechChoice
import app.hermes.companion.voice.stt.SpeechModelStatus
import app.hermes.companion.voice.stt.SpeechSupport

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsBottomSheet(
    state: CompanionState,
    onSelectProfile: (String) -> Unit,
    onSwitchModel: (model: String, provider: String) -> Unit,
    onOpenModelPicker: () -> Unit,
    onTab: (MainTab) -> Unit,
    onSpeechChoice: (app.hermes.companion.model.SpeechChoice) -> Unit = {},
    speechModel: SpeechModelActions = SpeechModelActions.None,
    onRefreshVoiceSettings: () -> Unit = {},
    onSaveVoiceSettings: (Map<String, String>) -> Unit = {},
    onVoicePacing: (Int) -> Unit = {},
    onLoadVoiceOptions: (String) -> Unit = {},
    onToggleStay: () -> Unit,
    onToggleKeepA11y: () -> Unit = {},
    onNtfyTopicChange: (String) -> Unit,
    onSaveNtfy: () -> Unit,
    onDisconnect: () -> Unit,
    onDismiss: () -> Unit,
    onAppearance: () -> Unit = {},
    sheetState: SheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
) {
    var page by rememberSaveable(state.origin) { mutableStateOf("Settings") }
    LaunchedEffect(page, state.origin, state.activeProfileId) { if (page == "Speech") onRefreshVoiceSettings() }
    var confirmDisconnect by remember { mutableStateOf(false) }
    val context = androidx.compose.ui.platform.LocalContext.current
    var backgroundPolicy by remember(context) { mutableStateOf(BatteryBackgroundPolicy.status(context)) }
    var backgroundSettingsError by remember { mutableStateOf<String?>(null) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                backgroundPolicy = BatteryBackgroundPolicy.status(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(page) {
        if (page == "Background connection") backgroundPolicy = BatteryBackgroundPolicy.status(context)
    }
    CompanionSheet(onDismissRequest = { if (page == "Settings") onDismiss() else page = "Settings" }, sheetState = sheetState,
        containerColor = CompanionColor.Void, contentColor = CompanionColor.Text,
        modifier = Modifier.testTag("settings.sheet")) {
        val scroll = remember(page) { androidx.compose.foundation.ScrollState(0) }
        Column(Modifier.fillMaxWidth().verticalScroll(scroll).padding(horizontal = CompanionSpace.Page).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)) {
            SheetHeading(page, onDismiss, onBack = if (page != "Settings") ({ page = "Settings" }) else null,
                closeModifier = Modifier.testTag("settings.sheet.close"))
            when (page) {
                "Settings" -> {
                    GroupedSection("Connection") {
                        PreferenceRow("Host", state.hostName.ifBlank { state.origin ?: "Disconnected" },
                            onClick = { onTab(MainTab.GATEWAY) }, modifier = Modifier.testTag("settings.host.dashboard"))
                        PreferenceRow("Profile", state.activeProfile?.displayName ?: state.activeProfileId ?: "Choose a profile",
                            onClick = { onTab(MainTab.PROFILES) }, modifier = Modifier.testTag("settings.profile"))
                    }
                    GroupedSection("Conversation") {
                        PreferenceRow("Model", state.modelOverride.ifBlank { state.modelCatalog?.currentModel.orEmpty() }.ifBlank { "Host default" },
                            onClick = onOpenModelPicker, modifier = Modifier.testTag("settings.model.change"))
                        PreferenceRow("Speech", speechSummary(state),
                            onClick = { page = "Speech" }, modifier = Modifier.testTag("settings.speech.open"))
                    }
                    GroupedSection("App & privacy") {
                        PreferenceRow("Appearance", "Theme and Android text settings", onClick = { page = "Appearance" }, modifier = Modifier.testTag("settings.appearance"))
                        val callsOn by app.hermes.companion.calls.LocalCallsSettings.current.ui.collectAsStateWithLifecycle()
                        PreferenceRow("Incoming calls", "Let agents you choose ring you", value = if (callsOn.enabled) "On" else "Off",
                            onClick = { page = "Incoming calls" }, modifier = Modifier.testTag("settings.calls.open"))
                        PreferenceRow("Background connection", if (state.stayConnected) "On" else "Off", onClick = { page = "Background connection" }, modifier = Modifier.testTag("settings.background.open"))
                        PreferenceRow("Privacy & phone access", "Hands phone control, notification sharing and app lock", onClick = { onTab(MainTab.DEVICE) })
                    }
                    GroupedSection("About") {
                        PreferenceRow("What this host offers", "Features available on your Hermes", onClick = { page = "What this host offers" }, modifier = Modifier.testTag("settings.capabilities"))
                        PreferenceRow("About Hermes Deck", "Version and connection", onClick = { page = "About Hermes Deck" })
                        PreferenceRow("Disconnect", "Sign out of this host on this phone", onClick = { confirmDisconnect = true }, modifier = Modifier.testTag("settings.disconnect"))
                    }
                    // Debug builds carry the speech lab; release has no such activity, so the row never shows there.
                    val speechLab = remember(context) {
                        android.content.Intent().setClassName(context.packageName, "app.hermes.companion.speechlab.SpeechLabActivity")
                            .takeIf { app.hermes.companion.BuildConfig.DEBUG && it.resolveActivity(context.packageManager) != null }
                    }
                    if (speechLab != null) GroupedSection("Developer") {
                        PreferenceRow("Speech lab", "Record your voice and test on-device speech recognition",
                            onClick = { context.startActivity(speechLab) }, modifier = Modifier.testTag("settings.speechlab"))
                    }
                }
                "Speech" -> {
                    GroupedSection("Who understands you") {
                        SpeechChoice.entries.forEach { choice ->
                            // On a phone the speech libraries aren't built for, "On this phone" is shown but cannot be chosen.
                            val available = choice != SpeechChoice.PHONE || state.onDeviceSpeechSupported
                            PreferenceRow(speechChoiceTitle(choice), speechChoiceSummary(choice, available),
                                selected = state.speechChoice == choice, enabled = available,
                                value = if (state.speechChoice == choice) "Selected" else null,
                                onClick = { onSpeechChoice(choice) }, modifier = Modifier.testTag("settings.speech.${choice.name.lowercase()}"))
                        }
                    }
                    // Not a promise about this setting: the wake-word listener is separate, and uses Android's recogniser.
                    Text(SpeechSupport.WAKE_WORD_NOTE, style = CompanionType.Caption, modifier = Modifier.testTag("settings.speech.wakeword"))
                    if (state.onDeviceSpeechSupported && (state.speechChoice == SpeechChoice.PHONE || state.speechModel != SpeechModelStatus.NotInstalled))
                        SpeechModelSection(state.speechModel, speechModel, inUse = state.speechChoice == SpeechChoice.PHONE)
                    VoiceSettingsControls(state, onRefreshVoiceSettings, onSaveVoiceSettings, onVoicePacing, onLoadVoiceOptions)
                    GroupedSection("Voice behavior") {
                        PreferenceRow("Spoken replies", "Complete conversational answers; code and formatting stay in chat")
                        PreferenceRow("Background calls", "Continue through screen lock; mute or end from the ongoing notification")
                        PreferenceRow("Interrupting", "Start talking to stop playback. The agent keeps working unless you change or cancel the request.")
                    }
                }
                "Background connection" -> {
                    GroupedSection("Connection") {
                        PreferenceToggle("Stay connected", state.stayConnected, onToggleStay,
                            summary = "Stay connected to Hermes in the background and reconnect after the phone restarts", modifier = Modifier.testTag("settings.stay"))
                        if (state.keepA11yAvailable) PreferenceToggle("Keep screen control ready", state.keepA11yOn, onToggleKeepA11y,
                            summary = "Turn screen control back on if Android switches it off while control is on.", modifier = Modifier.testTag("settings.keep_a11y"))
                    }
                    GroupedSection("Battery & background") {
                        PreferenceRow("Battery optimization",
                            if (backgroundPolicy.ignoringBatteryOptimizations) "Hermes Deck is exempt from Android's battery optimization."
                            else "Allow Hermes Deck to keep its connection while the screen is off. Android asks for your approval.",
                            value = if (backgroundPolicy.ignoringBatteryOptimizations) "Exempt" else "Optimized",
                            selected = backgroundPolicy.ignoringBatteryOptimizations,
                            onClick = {
                                backgroundSettingsError = if (BatteryBackgroundPolicy.openSettings(context) == null)
                                    "Open Android Settings → Apps → Hermes Deck → Battery to review background access." else null
                            }, modifier = Modifier.testTag("settings.battery.open"))
                        PreferenceRow("Battery Saver",
                            if (backgroundPolicy.powerSaveMode) "Android may limit background networking while Battery Saver is on." else null,
                            value = if (backgroundPolicy.powerSaveMode) "On" else "Off",
                            modifier = Modifier.testTag("settings.power_saver"))
                        PreferenceRow("Background activity",
                            if (backgroundPolicy.backgroundRestricted) "Android restricts Hermes Deck. Open app settings and review Battery access."
                            else "Android reports no app background restriction.",
                            value = if (backgroundPolicy.backgroundRestricted) "Restricted" else "Allowed",
                            onClick = {
                                backgroundSettingsError = if (!BatteryBackgroundPolicy.openAppSettings(context))
                                    "Open Android Settings → Apps → Hermes Deck → Battery to review background access." else null
                            }, modifier = Modifier.testTag("settings.background.restriction"))
                    }
                    if (android.os.Build.MANUFACTURER.equals("samsung", ignoreCase = true)) {
                        Text("Samsung: add Hermes Deck to Battery → Background usage limits → Never sleeping apps (Never auto sleeping apps on some versions).",
                            style = CompanionType.Caption, color = CompanionColor.TextDim,
                            modifier = Modifier.testTag("settings.battery.samsung"))
                    }
                    backgroundSettingsError?.let { message ->
                        Text(message, style = CompanionType.Caption, color = CompanionColor.Warn,
                            modifier = Modifier.testTag("settings.battery.error"))
                    }
                    GroupedSection("Push alerts via ntfy", padded = true) {
                        Text("Optional. ntfy is a free push service. Paste the ntfy address your Hermes posts agent room alerts to, and they arrive even when the app is closed. Saved for this host only.", style = CompanionType.Caption)
                        HairlineField(state.ntfyTopic, onNtfyTopicChange, placeholder = "ntfy address, like https://ntfy.sh/my-alerts", onDone = onSaveNtfy,
                            modifier = Modifier.testTag("settings.ntfy.input"))
                        ActionButton("Save", onSaveNtfy, modifier = Modifier.testTag("settings.ntfy.save"), kind = ActionKind.PRIMARY)
                    }
                }
                "Incoming calls" -> IncomingCallsPage()
                "Appearance" -> {
                    // The sheet heading already says Appearance.
                    GroupedSection("Display") {
                        PreferenceRow("Theme", "System, light or dark", onClick = onAppearance, modifier = Modifier.testTag("settings.appearance.open"))
                        PreferenceRow("Text size", "Follow Android font size", onClick = {
                            context.startActivity(android.content.Intent(android.provider.Settings.ACTION_DISPLAY_SETTINGS))
                        })
                        PreferenceRow("Accessibility", "Android text, contrast and motion settings", onClick = {
                            context.startActivity(android.content.Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        })
                    }
                    Text("Labels and actions reflow with large text. Formatting and recovery controls stay available.", style = CompanionType.Caption)
                }
                "What this host offers" -> {
                    GroupedSection("Current host") {
                        PreferenceRow("Connection", state.hostName.ifBlank { state.origin.orEmpty() })
                        PreferenceRow("Chats", if (state.gatewayHello != null) "Connected" else "Waiting for the host")
                        PreferenceRow("Companion add-on", when (state.companionAvailability) {
                            app.hermes.companion.model.CompanionAvailability.AVAILABLE -> "Installed. Adds agent rooms and phone tools once this phone is paired."
                            app.hermes.companion.model.CompanionAvailability.UNAVAILABLE -> "Not installed. Agent rooms and phone tools are unavailable."
                            else -> "Checking…"
                        })
                        PreferenceRow("Live voice calls", state.nativeVoiceStatus?.reason?.takeIf { it.isNotBlank() } ?: "Talk with your agent in real time. Not turned on for this host yet.")
                    }
                    GroupedSection("Planned") {
                        PreferenceRow("Managing your host", "Projects, skills, tools and connectors. Coming later.")
                    }
                    Text("If something here shows an error, check your sign-in or network first. It doesn’t always mean the feature is missing.", style = CompanionType.Caption)
                }
                "About Hermes Deck" -> GroupedSection("App") {
                    PreferenceRow("Version", app.hermes.companion.BuildConfig.VERSION_NAME)
                    PreferenceRow("Host", state.hostName.ifBlank { state.origin.orEmpty() })
                    PreferenceRow("Profile", state.activeProfile?.displayName ?: state.activeProfileId.orEmpty())
                    PreferenceRow("Open-source licences", "Geist, Geist Mono, Material Symbols and on-device speech", onClick = { page = "Open-source licences" })
                }
                "Open-source licences" -> {
                    listOf("Geist" to "OFL-Geist.txt", "Geist Mono" to "OFL-GeistMono.txt",
                        "Material Symbols (Outlined and Rounded)" to "Apache-2.0-MaterialSymbols.txt",
                        "Speech recognition: NVIDIA Parakeet TDT 0.6B v2" to "CC-BY-4.0-Parakeet.txt",
                        "sherpa-onnx and ONNX Runtime" to "Apache-2.0-MIT-SherpaOnnx.txt").forEach { (name, asset) ->
                        val licence = remember(asset) { context.assets.open("licenses/$asset").bufferedReader().use { it.readText() } }
                        GroupedSection(name, padded = true) { Text(licence, style = CompanionType.Caption) }
                    }
                }
            }
        }
    }
    if (confirmDisconnect) AlertDialog(onDismissRequest = { confirmDisconnect = false },
        title = { Text("Disconnect from ${state.hostName.ifBlank { "this host" }}?") },
        text = { Text("Any voice call ends. Your chats and drafts stay saved with this host.") },
        confirmButton = { TextButton(onClick = { confirmDisconnect = false; onDisconnect() }) { Text("Disconnect", color = CompanionColor.Danger) } },
        dismissButton = { TextButton(onClick = { confirmDisconnect = false }) { Text("Keep connected") } })
}

/** What the Speech row says under its title. */
internal fun speechSummary(state: CompanionState): String = when (state.speechChoice) {
    SpeechChoice.PHONE -> when {
        !state.onDeviceSpeechSupported -> "On this phone · not available"
        state.speechModel == SpeechModelStatus.Ready -> "On this phone"
        else -> "On this phone · not downloaded"
    }
    SpeechChoice.HOST -> "Hermes host"
    SpeechChoice.SYSTEM -> "Android voice"
}

internal fun speechChoiceTitle(choice: SpeechChoice) = when (choice) {
    SpeechChoice.PHONE -> "On this phone"
    SpeechChoice.HOST -> "Hermes host"
    SpeechChoice.SYSTEM -> "Android voice"
}

internal fun speechChoiceSummary(choice: SpeechChoice, available: Boolean = true) = when (choice) {
    SpeechChoice.PHONE -> if (available) "Your voice is turned into words on this phone. Only the words are sent to Hermes."
        else SpeechSupport.UNSUPPORTED_HERE
    SpeechChoice.HOST -> "Your Hermes host turns speech into text. Realtime voice, if your host offers it, needs Hermes host."
    SpeechChoice.SYSTEM -> "Android's built-in speech. You take turns speaking."
}
