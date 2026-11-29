package app.hermes.companion.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.hermes.companion.calls.CallAgentRow
import app.hermes.companion.calls.CallsSettingsHost
import app.hermes.companion.calls.CallHistoryRow
import app.hermes.companion.calls.FullScreenAccess
import app.hermes.companion.calls.IncomingCallsSettingsUi
import app.hermes.companion.calls.LocalCallsSettings
import app.hermes.companion.design.ActionButton
import app.hermes.companion.design.ActionKind
import app.hermes.companion.design.CompanionColor
import app.hermes.companion.design.CompanionSheet
import app.hermes.companion.design.CompanionSpace
import app.hermes.companion.design.CompanionType
import app.hermes.companion.design.EmptyState
import app.hermes.companion.design.GroupedSection
import app.hermes.companion.design.HairlineField
import app.hermes.companion.design.PreferenceRow
import app.hermes.companion.design.PreferenceToggle
import app.hermes.companion.design.SheetHeading
import app.hermes.companion.domain.QuietHours
import java.text.DateFormat
import java.util.Date

/**
 * Settings > Incoming calls. Consent lives here and only here: off until the user turns it on, per agent, with quiet hours that
 * Do Not Disturb never overrides. Rows follow the app's copy rules: sentence case, one short line each, no zero counts.
 */
@Composable
internal fun ColumnScope.IncomingCallsPage(host: CallsSettingsHost = LocalCallsSettings.current) {
    val ui by host.ui.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { host.opened() }
    IncomingCallsContent(ui, host)
}

@Composable
internal fun ColumnScope.IncomingCallsContent(ui: IncomingCallsSettingsUi, host: CallsSettingsHost) {
    var pickingTime by remember { mutableStateOf<String?>(null) }
    Text("Let an agent ring you when something can't wait. It stays off until you turn it on, and only you can change it.",
        style = CompanionType.Caption, modifier = Modifier.testTag("calls.intro"))
    GroupedSection("Calls") {
        PreferenceToggle("Allow incoming calls", ui.enabled, { host.setEnabled(!ui.enabled) },
            summary = "Agents you allow below can ring this phone.", modifier = Modifier.testTag("calls.master"))
    }
    if (ui.enabled) {
        if (ui.hosts.all { it.agents.isEmpty() }) {
            GroupedSection("Who can call you") {
                EmptyState("chat_bubble", "No agents yet", "An agent appears here after it first tries to call. Send a test call to see how it works.",
                    if (ui.canTest) "Send a test call" else null, if (ui.canTest) ({ host.sendTest() }) else null)
            }
        } else ui.hosts.filter { it.agents.isNotEmpty() }.forEach { row ->
            GroupedSection(if (ui.hosts.size > 1) "Who can call you on ${row.name}" else "Who can call you") {
                row.hostOff.takeIf { it }?.let { Text("Calls are switched off on this host.", style = CompanionType.Caption, modifier = Modifier.padding(bottom = CompanionSpace.Sm)) }
                row.agents.forEach { agent -> AgentRow(agent, host) }
            }
        }
        ui.hosts.filter { it.schedules.isNotEmpty() }.forEach { row ->
            GroupedSection(if (ui.hosts.size > 1) "Schedules on ${row.name}" else "Schedules that may call you") {
                row.schedules.forEach { schedule ->
                    PreferenceToggle(schedule.name, schedule.on, { host.setSchedule(schedule.origin, schedule.id, !schedule.on) },
                        summary = "This scheduled task may ring you.", modifier = Modifier.testTag("calls.schedule.${schedule.id}"))
                }
            }
        }
        GroupedSection("Quiet hours") {
            PreferenceToggle("Quiet hours", ui.quiet.enabled, { host.setQuiet(ui.quiet.copy(enabled = !ui.quiet.enabled)) },
                summary = "No calls from ${ui.quiet.startText()} to ${ui.quiet.endText()}. Do Not Disturb is always respected.",
                modifier = Modifier.testTag("calls.quiet"))
            if (ui.quiet.enabled) {
                PreferenceRow("From", value = ui.quiet.startText(), onClick = { pickingTime = "start" }, modifier = Modifier.testTag("calls.quiet.start"))
                PreferenceRow("Until", value = ui.quiet.endText(), onClick = { pickingTime = "end" }, modifier = Modifier.testTag("calls.quiet.end"))
            }
        }
        GroupedSection("On a locked screen") {
            when {
                !ui.notificationsAllowed -> PreferenceRow("Notifications are off", "Android needs notifications on to ring you.",
                    value = "Turn on", onClick = host::openNotificationSettings, modifier = Modifier.testTag("calls.notifications"))
                ui.fullScreen == FullScreenAccess.NEEDS_PERMISSION -> PreferenceRow("Show calls over the lock screen",
                    "Without this, a call is a notification you can answer.", value = "Allow", onClick = host::openFullScreenSettings,
                    modifier = Modifier.testTag("calls.fullscreen"))
                ui.fullScreen == FullScreenAccess.ALLOWED -> PreferenceRow("Show calls over the lock screen", "Calls open full screen when the phone is locked.",
                    value = "Allowed", onClick = host::openFullScreenSettings, modifier = Modifier.testTag("calls.fullscreen"))
                else -> PreferenceRow("Show calls over the lock screen", "Calls open full screen when the phone is locked.", modifier = Modifier.testTag("calls.fullscreen"))
            }
        }
        GroupedSection("When Companion is closed", padded = true) {
            var server by remember(ui.pushServer) { mutableStateOf(ui.pushServer) }
            Text(ui.pushStatus, style = CompanionType.Caption, modifier = Modifier.testTag("calls.push.status"))
            HairlineField(server, { server = it }, placeholder = "Your ntfy server, like https://ntfy.example.com", onDone = { host.setPushServer(server) },
                modifier = Modifier.testTag("calls.push.input"))
            ActionButton("Save", { host.setPushServer(server) }, Modifier.testTag("calls.push.save"), ActionKind.SECONDARY)
        }
        GroupedSection("Try it") {
            PreferenceRow("Send a test call", ui.testNotice ?: "Your host rings this phone once.", onClick = host::sendTest, enabled = ui.canTest && !ui.testBusy,
                valueBusy = ui.testBusy, value = if (ui.testBusy) "Calling" else null, modifier = Modifier.testTag("calls.test"))
        }
    }
    GroupedSection("History") {
        if (ui.history.isEmpty()) EmptyState("call_log", "No calls yet", "Calls from your agents, and ones held back, show up here.", null, null)
        else {
            ui.history.forEach { HistoryRow(it) }
            ActionButton("Clear history", host::clearHistory, Modifier.testTag("calls.history.clear"), ActionKind.TERTIARY)
        }
    }
    pickingTime?.let { which ->
        val initial = if (which == "start") ui.quiet.startMinute else ui.quiet.endMinute
        QuietTimeSheet(if (which == "start") "Quiet hours start" else "Quiet hours end", initial, { pickingTime = null }) { minute ->
            pickingTime = null
            host.setQuiet(if (which == "start") ui.quiet.copy(startMinute = minute) else ui.quiet.copy(endMinute = minute))
        }
    }
}

@Composable
private fun AgentRow(agent: CallAgentRow, host: CallsSettingsHost) {
    val summary = if (agent.pausedUntilMs > 0L) "Paused after missed calls until ${DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(agent.pausedUntilMs))}. Turn it off and on to resume."
    else "May ring you."
    PreferenceToggle(agent.name, agent.on, { host.setAgent(agent.origin, agent.profile, !agent.on) },
        summary = if (agent.on) summary else null, modifier = Modifier.testTag("calls.agent.${agent.profile}"))
}

@Composable
private fun HistoryRow(row: CallHistoryRow) {
    PreferenceRow(row.agent, listOf(row.outcome, row.reason).filter { it.isNotBlank() }.joinToString(" · "),
        value = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(row.atMs)), modifier = Modifier.testTag("calls.history.row"))
}

/** A bottom sheet that moves a time in half-hour steps. No clock face: big targets, plain words, nothing that needs a keyboard. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun QuietTimeSheet(title: String, initialMinute: Int, onDismiss: () -> Unit, onPick: (Int) -> Unit) {
    var minute by remember { mutableStateOf(initialMinute) }
    CompanionSheet(onDismissRequest = onDismiss, containerColor = CompanionColor.Void, contentColor = CompanionColor.Text,
        modifier = Modifier.testTag("calls.time.sheet")) {
        Column(Modifier.padding(horizontal = CompanionSpace.Page).padding(bottom = CompanionSpace.Xl), verticalArrangement = Arrangement.spacedBy(CompanionSpace.Lg)) {
            SheetHeading(title, onDismiss)
            Text(QuietHours.hhmm(minute), style = CompanionType.Display, textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().testTag("calls.time.value"))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Md)) {
                ActionButton("30 minutes earlier", { minute = (minute + 24 * 60 - 30) % (24 * 60) }, Modifier.weight(1f).testTag("calls.time.earlier"))
                ActionButton("30 minutes later", { minute = (minute + 30) % (24 * 60) }, Modifier.weight(1f).testTag("calls.time.later"))
            }
            ActionButton("Save", { onPick(minute) }, Modifier.fillMaxWidth().testTag("calls.time.save"), ActionKind.PRIMARY)
        }
    }
}
