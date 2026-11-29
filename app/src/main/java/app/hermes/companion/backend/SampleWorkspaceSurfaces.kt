package app.hermes.companion.backend

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.companion.backend.AgentConnection
import app.companion.backend.AgentRuntime
import app.companion.backend.BackendWorkspaceState
import app.hermes.companion.CompanionState
import app.hermes.companion.model.VoiceCaption
import app.hermes.companion.VoiceStreamState
import app.hermes.companion.design.*
import app.hermes.companion.model.ProfileRef
import app.hermes.companion.model.SessionRef
import app.hermes.companion.voice.route.AudioRoute
import app.hermes.companion.voice.route.RouteKind
import app.hermes.companion.voice.route.RouteState

/** Presentation-only fixtures. No permission, microphone, host or Hands callbacks are accepted. */
internal const val SAMPLE_PHONE = 1
internal const val SAMPLE_SPEAKER = 2
internal const val SAMPLE_BUDS = 3

/** The picker's sample routes: phone, speaker and a pair of buds, with [selected] in use. */
internal fun sampleRoutes(selected: Int): RouteState {
    val all = listOf(AudioRoute(SAMPLE_PHONE, RouteKind.EARPIECE), AudioRoute(SAMPLE_SPEAKER, RouteKind.SPEAKER),
        AudioRoute(SAMPLE_BUDS, RouteKind.BLUETOOTH, "Galaxy Buds2"))
    return RouteState(available = all, active = all.first { it.id == selected }, automatic = selected == SAMPLE_SPEAKER)
}

internal fun sampleVoiceState(muted: Boolean, route: Int): CompanionState {
    val session = SessionRef("sample-voice", "coder", "Coder", 0)
    return CompanionState(hostName = "Hermes · Lab", activeProfileId = "coder",
        profiles = listOf(ProfileRef("coder", "Coder", "C")), openSessionId = session.id, openSessionRef = session,
        voiceSessionTitle = "Coder", voiceStreamState = if (muted) VoiceStreamState.MUTED else VoiceStreamState.LISTENING,
        voiceMicrophoneReady = true, voiceMicrophoneMuted = muted, voiceRoutes = sampleRoutes(route),
        voiceTranscript = listOf(VoiceCaption("user", "Check the Companion prototype."),
            VoiceCaption("assistant", "Ready to review: a compact bot roster, correct speaker names and explicit connection setup.")))
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SampleDeviceSurface(onExplain: (String) -> Unit, modifier: Modifier = Modifier) {
    var awake by rememberSaveable { mutableStateOf(true) }
    var biometric by rememberSaveable { mutableStateOf(false) }
    val demoExplanation = "This is a sample workspace. Connect a host to use Hands or forward notifications. No phone permissions or controls are changed here."
    val large = LocalDensity.current.fontScale >= 1.3f
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).testTag("sample.device")) {
        SampleDeviceRow("Device name", "Galaxy S22", "device.identity", trailing = {
            IconButton(onClick = { onExplain("Galaxy S22 is an invented sample device name.") }, modifier = Modifier.size(48.dp)
                .semantics { contentDescription = "Rename device" }) { MaterialSymbol("edit", CompanionColor.Text, size = 20.dp) }
        })
        SampleDeviceRow("Pairing", "Paired · default")
        SampleDeviceRow("Connection to Hermes", "Ready", leadingValue = { MaterialSymbol("check_circle", CompanionColor.Text, size = 20.dp) })
        SampleSectionHeading("Hands", "Phone control owner")
        SampleDeviceRow("Status", "Connected · control off")
        Column(Modifier.padding(horizontal = CompanionSpace.Page, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Hands decides what agents can do on this phone: permissions, messages, files, notifications and the screen. Companion only passes on requests you allowed.", style = CompanionType.Secondary)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SampleDeviceButton("Start control", "pan_tool", true, "device.arm") { onExplain(demoExplanation) }
                SampleDeviceButton("Open Hands", "open_in_new", false, "device.hands.open") { onExplain(demoExplanation) }
            }
        }
        HorizontalDivider(color = CompanionColor.Line)
        SampleSectionHeading("Notification forwarding", "Off")
        if (large) Column(Modifier.padding(horizontal = CompanionSpace.Page, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Notifications are not being shared.", style = CompanionType.Secondary)
            SampleDeviceButton("Start forwarding", null, false, "device.stream.start") { onExplain(demoExplanation) }
        } else Row(Modifier.fillMaxWidth().padding(horizontal = CompanionSpace.Page, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Notifications are not being shared.", style = CompanionType.Secondary, modifier = Modifier.weight(1f))
            SampleDeviceButton("Start forwarding", null, false, "device.stream.start") { onExplain(demoExplanation) }
        }
        HorizontalDivider(color = CompanionColor.Line)
        SampleSectionHeading("Companion preferences")
        SampleDeviceToggle("Keep awake during voice", awake, "device.awake") { awake = !awake }
        SampleDeviceToggle("Biometric app lock", biometric, "device.biometric") { biometric = !biometric }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun SampleDeviceRow(label: String, value: String, tag: String = "", leadingValue: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null) {
    val large = LocalDensity.current.fontScale >= 1.3f
    Column {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = CompanionSpace.Page,
            end = if (trailing != null) 8.dp else CompanionSpace.Page).testTag(tag),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f).padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(label, style = CompanionType.Secondary)
                if (large) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    leadingValue?.invoke(); Text(value, style = CompanionType.Body)
                }
            }
            if (!large) { leadingValue?.invoke(); Text(value, style = CompanionType.Body) }
            trailing?.invoke()
        }
        HorizontalDivider(color = CompanionColor.Line)
    }
}

@Composable
private fun SampleSectionHeading(label: String, value: String = "") {
    Column {
        Row(Modifier.fillMaxWidth().padding(horizontal = CompanionSpace.Page).padding(top = 16.dp, bottom = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = CompanionType.Label, modifier = Modifier.weight(1f))
            if (value.isNotBlank()) Text(value, style = CompanionType.Meta)
        }
        HorizontalDivider(color = CompanionColor.Line)
    }
}

@Composable
private fun SampleDeviceToggle(label: String, checked: Boolean, tag: String, onToggle: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).toggleable(checked, role = Role.Switch, onValueChange = { onToggle() })
        .padding(horizontal = CompanionSpace.Page, vertical = 4.dp).testTag(tag), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(label, style = CompanionType.Body, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = null)
    }
    HorizontalDivider(color = CompanionColor.Line)
}

@Composable
private fun SampleDeviceButton(label: String, icon: String?, primary: Boolean, tag: String, onClick: () -> Unit) {
    val tokens = LocalCompanionTokens.current
    val shape = tokens.shapes.shape(tokens.shapes.small)
    val color = if (primary) tokens.colors.onInk else tokens.colors.textPrimary
    Row(Modifier.heightIn(min = 48.dp).widthIn(min = 48.dp).clip(shape)
        .background(if (primary) tokens.colors.ink else tokens.colors.surface)
        .border(1.dp, if (primary) tokens.colors.ink else tokens.colors.border, shape)
        .clickable(role = Role.Button, onClick = onClick).testTag(tag).padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (primary && icon != null) MaterialSymbol(icon, color, size = 20.dp)
        Text(label, style = CompanionType.Button, color = color)
        if (!primary && icon != null) MaterialSymbol(icon, color, size = 20.dp)
    }
}

@Composable
internal fun BackendUnavailableSurface(state: BackendWorkspaceState, connection: AgentConnection, onHermesTools: (String) -> Unit) {
    Column(Modifier.fillMaxSize().background(CompanionColor.Void).verticalScroll(rememberScrollState())) {
        if (connection.runtime == AgentRuntime.HERMES) {
            EmptyState("pan_tool", "Phone control is set up in Hermes",
                "Open the full Hermes controls to pair Hands and choose what your agents can do on this phone.",
                "Open Hermes controls", { onHermesTools(connection.endpoint) })
            Text("You can stop control at any time from Hands.", style = CompanionType.Meta, textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 40.dp))
        } else EmptyState("pan_tool", if (state.section == "Voice") "Voice isn’t available" else "Phone control isn’t available",
            "${connection.runtime.label} connections can chat, but can’t ${if (state.section == "Voice") "talk by voice" else "use this phone"}.", null, null)
    }
}

@Composable
internal fun SampleWorkspaceEmptySurface(section: String, onConnections: () -> Unit) {
    val (symbol, title) = when (section) {
        "Hermes hosts" -> "computer" to "No hosts in the sample"
        "Code review" -> "difference" to "Nothing to review"
        "Schedules" -> "schedule" to "No scheduled jobs"
        "Coding sessions" -> "terminal" to "No coding sessions"
        "Settings" -> "settings" to "Settings stay on this phone"
        else -> "help" to "Nothing here yet"
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        EmptyState(symbol, title, "Connect your own host to use ${section.lowercase()}.", "Connections", onConnections)
    }
}
