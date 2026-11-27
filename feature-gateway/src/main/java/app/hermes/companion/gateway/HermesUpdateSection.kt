package app.hermes.companion.gateway

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import app.hermes.companion.design.ActionButton
import app.hermes.companion.design.ActionKind
import app.hermes.companion.design.CompanionColor
import app.hermes.companion.design.CompanionType
import app.hermes.companion.design.FetchRow
import app.hermes.companion.design.GroupedSection
import app.hermes.companion.model.HermesUpdateUi

/** What the Software section can ask for. Each call is for the host the app is connected to. */
class HermesUpdateActions(
    /** "Check now": asks the host again, bypassing its own daily cache. */
    val onCheck: () -> Unit = {},
    /** Starts the update after the user confirmed. */
    val onUpdate: () -> Unit = {},
    /** Leaves a result (updated, didn't finish, refused) and looks at the host again. */
    val onDismiss: () -> Unit = {},
)

/** A host row's supporting line: the address, and in words when that host is behind. */
internal fun hostSummary(origin: String, ui: HermesUpdateUi?): String =
    if (ui?.offersUpdateBadge == true) "$origin · Update available" else origin

private fun changes(behind: Int): String = when {
    behind == 1 -> "1 change behind"
    behind > 1 -> "$behind changes behind"
    else -> "An update is available"
}

/**
 * Hermes software on the connected host: its version, whether it is behind, and the update itself.
 * An update never starts from one tap: it asks first, and asks again when a reply or call is running.
 */
@Composable
fun HermesSoftwareSection(
    ui: HermesUpdateUi,
    hostName: String,
    busyReason: String?,
    actions: HermesUpdateActions,
    modifier: Modifier = Modifier,
) {
    var confirm by remember { mutableIntStateOf(0) } // 0 closed, 1 first question, 2 "something is running"
    LaunchedEffect(ui) { if (ui !is HermesUpdateUi.Available) confirm = 0 }

    GroupedSection("Software", modifier.testTag("update.section"), padded = true) {
        when (ui) {
            is HermesUpdateUi.Unknown -> Column(Modifier.testTag("update.state.unknown"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Companion hasn't checked this host for updates yet.", style = CompanionType.Body)
                ActionButton("Check now", actions.onCheck, modifier = Modifier.testTag("update.check"))
            }
            is HermesUpdateUi.Checking -> FetchRow("Checking for updates…", padded = false, modifier = Modifier.testTag("update.state.checking"))
            is HermesUpdateUi.UpToDate -> Column(Modifier.testTag("update.state.uptodate"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Hermes is up to date", style = CompanionType.BodyEmphasis)
                if (ui.version.isNotBlank()) Text("Version ${ui.version}", style = CompanionType.Secondary)
                ActionButton("Check now", actions.onCheck, modifier = Modifier.testTag("update.check"))
            }
            is HermesUpdateUi.Available -> Column(Modifier.testTag("update.state.available"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Update available", style = CompanionType.BodyEmphasis, modifier = Modifier.semantics { heading() })
                Text(listOf(ui.version.takeIf(String::isNotBlank)?.let { "Version $it" }, changes(ui.behind)).filterNotNull().joinToString(" · "), style = CompanionType.Secondary)
                if (ui.summary.isNotBlank()) Text("Newest: ${ui.summary}", style = CompanionType.Caption)
                ActionButton("Update Hermes", { confirm = 1 }, kind = ActionKind.PRIMARY, modifier = Modifier.testTag("update.apply"))
                ActionButton("Check now", actions.onCheck, modifier = Modifier.testTag("update.check"))
            }
            is HermesUpdateUi.CantCheck -> Column(Modifier.testTag("update.state.cantcheck"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Couldn't check for updates", style = CompanionType.BodyEmphasis)
                Text(ui.reason, style = CompanionType.Secondary)
                ActionButton("Check now", actions.onCheck, modifier = Modifier.testTag("update.check"))
            }
            is HermesUpdateUi.ManagedElsewhere -> Column(Modifier.testTag("update.state.managed"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(if (ui.updateAvailable) "Update available" else "Updates are handled elsewhere", style = CompanionType.BodyEmphasis, modifier = Modifier.semantics { heading() })
                if (ui.version.isNotBlank()) Text("Version ${ui.version}", style = CompanionType.Secondary)
                Text(ui.message, style = CompanionType.Secondary, modifier = Modifier.testTag("update.message"))
                if (ui.command.isNotBlank()) {
                    Text("Run this on the computer that runs Hermes:", style = CompanionType.Caption)
                    CommandRow(ui.command)
                }
                ActionButton("Check now", actions.onCheck, modifier = Modifier.testTag("update.check"))
            }
            is HermesUpdateUi.Updating -> Column(
                Modifier.testTag("update.state.updating").semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite; stateDescription = "Updating" },
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("Updating Hermes…", style = CompanionType.BodyEmphasis)
                LinearProgressIndicator(Modifier.fillMaxWidth(), color = CompanionColor.Signal, trackColor = CompanionColor.CardBorder)
                Text(ui.lastLine, style = CompanionType.Secondary, modifier = Modifier.testTag("update.line"))
                if (ui.reconnecting) Text("Reconnecting to the host. This is normal while Hermes restarts.", style = CompanionType.Caption, modifier = Modifier.testTag("update.reconnecting"))
            }
            is HermesUpdateUi.Updated -> Column(Modifier.testTag("update.state.updated"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(if (ui.version.isBlank()) "Hermes updated" else "Hermes updated to ${ui.version}", style = CompanionType.BodyEmphasis, modifier = Modifier.semantics { heading() })
                val probe = ui.probe
                when {
                    ui.probing -> Text("Checking that Companion works with this version…", style = CompanionType.Secondary,
                        modifier = Modifier.testTag("update.probing").semantics { liveRegion = LiveRegionMode.Polite })
                    probe != null && probe.works -> Text("Companion works with this version.", style = CompanionType.Secondary, modifier = Modifier.testTag("update.probe.ok"))
                    probe != null -> Column(Modifier.testTag("update.probe.failed"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Some things didn't answer after the update:", style = CompanionType.Secondary)
                        probe.failed.forEach { Text(listOf(it.label, it.detail).filter(String::isNotBlank).joinToString(": "), style = CompanionType.Caption) }
                        Text("If something looks wrong, update the Companion app or its Hermes add-on.", style = CompanionType.Caption)
                    }
                }
                ActionButton("Done", actions.onDismiss, modifier = Modifier.testTag("update.dismiss"))
            }
            is HermesUpdateUi.Failed -> Column(Modifier.testTag("update.state.failed"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                var details by rememberSaveable { mutableStateOf(false) }
                Text("The update didn't finish", style = CompanionType.BodyEmphasis, modifier = Modifier.semantics { heading() })
                Text(ui.reason, style = CompanionType.Secondary, modifier = Modifier.testTag("update.reason"))
                if (ui.logTail.isNotEmpty()) {
                    ActionButton(if (details) "Hide details" else "Details", { details = !details }, kind = ActionKind.TERTIARY, modifier = Modifier.testTag("update.details"))
                    if (details) Column(Modifier.testTag("update.log"), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        ui.logTail.forEach { Text(it, style = CompanionType.MonoSmall) }
                    }
                }
                ui.command?.let {
                    Text("You can also run this on the computer that runs Hermes:", style = CompanionType.Caption)
                    CommandRow(it)
                }
                ActionButton("Check the host", actions.onDismiss, modifier = Modifier.testTag("update.dismiss"))
            }
        }
    }

    if (confirm != 0) {
        val second = confirm == 2 && busyReason != null
        AlertDialog(
            onDismissRequest = { confirm = 0 },
            containerColor = CompanionColor.VoidElevated, titleContentColor = CompanionColor.Text, textContentColor = CompanionColor.Text,
            title = { Text(if (second) "Something is running right now" else "Update Hermes on $hostName?") },
            text = {
                Text(
                    if (second) "$busyReason. Updating now will interrupt it."
                    else "Hermes restarts, so chats and calls on this host pause while it does. Companion keeps checking until the update finishes.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (!second && busyReason != null) confirm = 2 else { confirm = 0; actions.onUpdate() }
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = CompanionColor.Text),
                    modifier = Modifier.testTag(if (second) "update.confirm.anyway" else "update.confirm"),
                ) { Text(if (second) "Update anyway" else "Update") }
            },
            dismissButton = {
                TextButton(
                    onClick = { confirm = 0 },
                    colors = ButtonDefaults.textButtonColors(contentColor = CompanionColor.Text),
                    modifier = Modifier.testTag("update.cancel"),
                ) { Text(if (second) "Wait" else "Cancel") }
            },
        )
    }
}

/** A command to run by hand, readable at any text size, with Copy below it. */
@Composable
private fun CommandRow(command: String) {
    val clipboard = LocalClipboardManager.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(command, style = CompanionType.Mono, modifier = Modifier.horizontalScroll(rememberScrollState()).testTag("update.command"))
        ActionButton("Copy command", { clipboard.setText(AnnotatedString(command)) }, modifier = Modifier.testTag("update.copy"))
    }
}
