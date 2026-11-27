package app.hermes.companion.gateway

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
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

/** What the Software section can ask for. Each call names the host it was shown for, taken when the screen drew it, not when the tap landed. */
class HermesUpdateActions(
    /** "Check now": asks the host again, bypassing its own daily cache. After an unconfirmed update it looks at that update again. */
    val onCheck: (origin: String) -> Unit = {},
    /** Starts the update after the user confirmed. */
    val onUpdate: (origin: String) -> Unit = {},
    /** Leaves a result (updated, didn't finish, refused) and looks at the host again. */
    val onDismiss: (origin: String) -> Unit = {},
    /** A saved host's row is on screen: check it if its last answer is old. */
    val onRowSeen: (origin: String) -> Unit = {},
)

/** A host row's supporting line: the address, and in words when that host is behind. */
internal fun hostSummary(origin: String, ui: HermesUpdateUi?, nowMs: Long = System.currentTimeMillis()): String =
    if (ui?.offersUpdateBadge(nowMs) == true) "$origin · Update available" else origin

private fun changes(behind: Int): String = when {
    behind == 1 -> "1 change behind"
    behind > 1 -> "$behind changes behind"
    else -> "An update is available"
}

/** "Checked 3 days ago", only once a check is a day or more old; a fresh one needs no caption. */
internal fun checkedAgo(checkedAtMs: Long, nowMs: Long): String? {
    val days = (nowMs - checkedAtMs) / (24L * 60 * 60 * 1000)
    return when {
        checkedAtMs <= 0 || days < 1 -> null
        days == 1L -> "Checked 1 day ago"
        else -> "Checked $days days ago"
    }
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
    origin: String = "",
    nowMs: Long = System.currentTimeMillis(),
) {
    var confirm by remember { mutableIntStateOf(0) } // 0 closed, 1 first question, 2 "something is running"
    // The host this question was asked about: taken when the dialog opens, so a host switch behind it can't redirect the update.
    var confirmOrigin by remember { mutableStateOf("") }
    var confirmHost by remember { mutableStateOf("") }
    LaunchedEffect(ui) { if (ui !is HermesUpdateUi.Available) confirm = 0 }
    val check = { actions.onCheck(origin) }

    GroupedSection("Software", modifier.testTag("update.section"), padded = true) {
        when (ui) {
            is HermesUpdateUi.Unknown -> Column(Modifier.testTag("update.state.unknown"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Companion hasn't checked this host for updates yet.", style = CompanionType.Body)
                ActionButton("Check now", check, modifier = Modifier.testTag("update.check"))
            }
            is HermesUpdateUi.Checking -> FetchRow("Checking for updates…", padded = false, modifier = Modifier.testTag("update.state.checking"))
            is HermesUpdateUi.UpToDate -> Column(Modifier.testTag("update.state.uptodate"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Hermes is up to date", style = CompanionType.BodyEmphasis)
                if (ui.version.isNotBlank()) Text("Version ${ui.version}", style = CompanionType.Secondary)
                checkedAgo(ui.checkedAtMs, nowMs)?.let { Text(it, style = CompanionType.Caption, modifier = Modifier.testTag("update.checked")) }
                ActionButton("Check now", check, modifier = Modifier.testTag("update.check"))
            }
            is HermesUpdateUi.Available -> Column(Modifier.testTag("update.state.available"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                val rollback = ui.rollbackTo.isNotBlank()
                Text(if (rollback) "Hermes will move back" else "Update available", style = CompanionType.BodyEmphasis, modifier = Modifier.semantics { heading() })
                Text(
                    if (rollback) listOfNotNull(ui.version.takeIf(String::isNotBlank)?.let { "Now on $it" }, "Moves back to ${ui.rollbackTo}").joinToString(" · ")
                    else listOf(ui.version.takeIf(String::isNotBlank)?.let { "Version $it" }, changes(ui.behind)).filterNotNull().joinToString(" · "),
                    style = CompanionType.Secondary, modifier = Modifier.testTag("update.summary"),
                )
                if (ui.held) Text("This update is on hold.", style = CompanionType.Secondary, modifier = Modifier.testTag("update.held"))
                if (ui.message.isNotBlank()) Text(ui.message, style = CompanionType.Secondary, modifier = Modifier.testTag("update.message"))
                if (ui.summary.isNotBlank() && !rollback) Text("Newest: ${ui.summary}", style = CompanionType.Caption)
                checkedAgo(ui.checkedAtMs, nowMs)?.let { Text(it, style = CompanionType.Caption, modifier = Modifier.testTag("update.checked")) }
                ActionButton(if (rollback) "Move Hermes back" else "Update Hermes", { confirmOrigin = origin; confirmHost = hostName; confirm = 1 }, kind = ActionKind.PRIMARY, modifier = Modifier.testTag("update.apply"))
                ActionButton("Check now", check, modifier = Modifier.testTag("update.check"))
            }
            is HermesUpdateUi.CantCheck -> Column(Modifier.testTag("update.state.cantcheck"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Couldn't check for updates", style = CompanionType.BodyEmphasis)
                Text(ui.reason, style = CompanionType.Secondary)
                ActionButton("Check now", check, modifier = Modifier.testTag("update.check"))
            }
            is HermesUpdateUi.ManagedElsewhere -> Column(Modifier.testTag("update.state.managed"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(if (ui.updateAvailable) "Update available" else "Updates are handled elsewhere", style = CompanionType.BodyEmphasis, modifier = Modifier.semantics { heading() })
                if (ui.version.isNotBlank()) Text("Version ${ui.version}", style = CompanionType.Secondary)
                Text(ui.message, style = CompanionType.Secondary, modifier = Modifier.testTag("update.message"))
                if (ui.command.isNotBlank()) {
                    Text("Run this on the computer that runs Hermes:", style = CompanionType.Caption)
                    CommandRow(ui.command)
                }
                checkedAgo(ui.checkedAtMs, nowMs)?.let { Text(it, style = CompanionType.Caption, modifier = Modifier.testTag("update.checked")) }
                ActionButton("Check now", check, modifier = Modifier.testTag("update.check"))
            }
            // Only the state is announced (starting, reconnecting), never each log line: that would talk over the screen reader all update long.
            is HermesUpdateUi.Updating -> Column(Modifier.testTag("update.state.updating"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Updating Hermes…", style = CompanionType.BodyEmphasis,
                    modifier = Modifier.semantics { heading(); liveRegion = LiveRegionMode.Polite; stateDescription = "Updating" })
                LinearProgressIndicator(Modifier.fillMaxWidth(), color = CompanionColor.Signal, trackColor = CompanionColor.CardBorder)
                Text(ui.lastLine, style = CompanionType.Secondary, modifier = Modifier.testTag("update.line"))
                if (ui.reconnecting) Text("Reconnecting to the host. This is normal while Hermes restarts.", style = CompanionType.Caption,
                    modifier = Modifier.testTag("update.reconnecting").semantics { liveRegion = LiveRegionMode.Polite })
            }
            is HermesUpdateUi.Updated -> Column(Modifier.testTag("update.state.updated"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(if (ui.version.isBlank()) "Hermes updated" else "Hermes updated to ${ui.version}", style = CompanionType.BodyEmphasis,
                    modifier = Modifier.semantics { heading(); liveRegion = LiveRegionMode.Polite })
                if (ui.followUps.isNotEmpty()) Column(Modifier.testTag("update.followup"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(if (ui.followUps.size == 1) "One more step" else "A few more steps", style = CompanionType.RowTitle, modifier = Modifier.semantics { heading() })
                    ui.followUps.forEach { notice ->
                        // The sentence is always selectable; each command the host names gets its own mono line and Copy button.
                        if (notice.text.isNotBlank()) SelectionContainer { Text(notice.text, style = CompanionType.Secondary) }
                        notice.commands.forEach { c ->
                            Text(c.label, style = CompanionType.Caption)
                            CommandRow(c.command)
                        }
                    }
                }
                val probe = ui.probe
                when {
                    ui.probing -> Text("Checking that Companion works with this version…", style = CompanionType.Secondary, modifier = Modifier.testTag("update.probing"))
                    probe != null && probe.works -> Text("Companion works with this version.", style = CompanionType.Secondary, modifier = Modifier.testTag("update.probe.ok"))
                    probe != null -> Column(Modifier.testTag("update.probe.failed"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Some things didn't answer after the update:", style = CompanionType.Secondary)
                        probe.failed.forEach { Text(listOf(it.label, it.detail).filter(String::isNotBlank).joinToString(": "), style = CompanionType.Caption) }
                        Text("If something looks wrong, update the Companion app or its Hermes add-on.", style = CompanionType.Caption)
                    }
                }
                // Done waits for the compatibility check: leaving now would start a new check over the one still running.
                if (!ui.probing) ActionButton("Done", { actions.onDismiss(origin) }, modifier = Modifier.testTag("update.dismiss"))
            }
            is HermesUpdateUi.Unconfirmed -> Column(Modifier.testTag("update.state.unconfirmed"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Couldn't confirm the update", style = CompanionType.BodyEmphasis, modifier = Modifier.semantics { heading(); liveRegion = LiveRegionMode.Polite })
                Text(
                    if (ui.stopped) "The update stopped, but Hermes didn't say how it ended. Check the host."
                    else "We stopped waiting. Check again to see whether it finished.",
                    style = CompanionType.Secondary, modifier = Modifier.testTag("update.unconfirmed.reason"),
                )
                ActionButton("Check now", check, modifier = Modifier.testTag("update.check"))
            }
            is HermesUpdateUi.Failed -> Column(Modifier.testTag("update.state.failed"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                var details by rememberSaveable { mutableStateOf(false) }
                Text("The update didn't finish", style = CompanionType.BodyEmphasis, modifier = Modifier.semantics { heading(); liveRegion = LiveRegionMode.Polite })
                Text(ui.reason, style = CompanionType.Secondary, modifier = Modifier.testTag("update.reason"))
                if (ui.logTail.isNotEmpty()) {
                    ActionButton(if (details) "Hide details" else "Details", { details = !details }, kind = ActionKind.TERTIARY, modifier = Modifier.testTag("update.details"))
                    if (details) SelectionContainer {
                        Column(Modifier.testTag("update.log"), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            ui.logTail.forEach { Text(it, style = CompanionType.MonoSmall) }
                        }
                    }
                }
                ui.command?.let {
                    Text("You can also run this on the computer that runs Hermes:", style = CompanionType.Caption)
                    CommandRow(it)
                }
                ActionButton("Check the host", { actions.onDismiss(origin) }, modifier = Modifier.testTag("update.dismiss"))
            }
        }
    }

    if (confirm != 0) {
        val second = confirm == 2 && busyReason != null
        val back = (ui as? HermesUpdateUi.Available)?.rollbackTo.orEmpty()
        AlertDialog(
            onDismissRequest = { confirm = 0 },
            containerColor = CompanionColor.VoidElevated, titleContentColor = CompanionColor.Text, textContentColor = CompanionColor.Text,
            title = { Text(if (second) "Something is running right now" else if (back.isNotBlank()) "Move Hermes back on $confirmHost?" else "Update Hermes on $confirmHost?") },
            text = {
                Text(
                    if (second) "$busyReason. ${if (back.isNotBlank()) "Moving back" else "Updating"} now will interrupt it."
                    else (if (back.isNotBlank()) "Hermes will move back to $back. " else "") +
                        "Hermes restarts, so chats and calls on this host pause while it does. Companion checks on it while the app is open.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (!second && busyReason != null) confirm = 2 else { confirm = 0; actions.onUpdate(confirmOrigin) }
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = CompanionColor.Text),
                    modifier = Modifier.testTag(if (second) "update.confirm.anyway" else "update.confirm"),
                ) { Text(if (second) (if (back.isNotBlank()) "Move back anyway" else "Update anyway") else if (back.isNotBlank()) "Move back" else "Update") }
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
        SelectionContainer { Text(command, style = CompanionType.Mono, modifier = Modifier.horizontalScroll(rememberScrollState()).testTag("update.command")) }
        ActionButton("Copy command", { clipboard.setText(AnnotatedString(command)) }, modifier = Modifier.testTag("update.copy"))
    }
}
