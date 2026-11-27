package app.hermes.companion.reminders

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import app.hermes.companion.design.*
import app.hermes.companion.CronDeleteFailure
import app.hermes.companion.model.CronJob

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RemindersScreen(
    jobs: List<CronJob>, isLoading: Boolean, onRefresh: () -> Unit,
    onTriggerJob: (String) -> Unit, onToggleJob: (String, Boolean) -> Unit,
    modifier: Modifier = Modifier,
    onStartChat: (() -> Unit)? = null,
    /** A failed refresh: shown as one line above the kept list, or instead of an empty state. */
    error: String? = null,
    /** Removes a schedule. Called only after the person confirms in the dialog. */
    onDeleteJob: (String) -> Unit = {},
    /** The last delete that did not go through; shown inside that schedule's sheet. */
    deleteFailure: CronDeleteFailure? = null,
) {
    var selectedId by remember { mutableStateOf<String?>(null) }
    var runRequest by remember { mutableStateOf<CronJob?>(null) }
    var deleteRequest by remember { mutableStateOf<CronJob?>(null) }
    val selected = jobs.firstOrNull { it.id == selectedId }
    // A deleted schedule leaves the list, so its sheet closes and the selection is cleared.
    LaunchedEffect(selected == null) { if (selected == null) selectedId = null }
    Column(modifier.fillMaxSize().testTag("reminders.screen")) {
        // No summary line or Refresh button: the sections carry their counts and refresh is a pull.
        if (!error.isNullOrBlank() && jobs.isNotEmpty()) StatusStrip(error, modifier = Modifier.testTag("reminders.error"))
        app.hermes.companion.design.PullRefresh(isLoading, onRefresh, Modifier.weight(1f).testTag("reminders.refresh")) {
        if (jobs.isEmpty() && !error.isNullOrBlank() && !isLoading) FetchPane("Couldn’t load schedules", hint = error,
            retryLabel = "Retry", onRetry = onRefresh, modifier = Modifier.fillMaxSize().testTag("reminders.failed"))
        else if (jobs.isEmpty()) FetchPane(if (isLoading) "Loading schedules…" else "No schedules yet",
            hint = if (isLoading) "Reading scheduled work from this host."
                else "To create one, ask an agent in a chat, for example “Every morning at 8, summarise my inbox.” It will show up here.",
            actionLabel = if (isLoading) null else onStartChat?.let { "Start a chat" }, onAction = if (isLoading) null else onStartChat,
            // FetchPane scrolls itself, which is also what lets an empty list be pulled to refresh.
            scanning = isLoading, modifier = Modifier.fillMaxSize().testTag(if (isLoading) "reminders.loading" else "reminders.empty"))
        else LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(CompanionSpace.Page), verticalArrangement = Arrangement.spacedBy(20.dp)) {
            listOf(true to "Active", false to "Paused").forEach { (enabled, label) ->
                val group = jobs.filter { it.enabled == enabled }
                if (group.isNotEmpty()) item(key = label) {
                    // The section says Active or Paused, so rows don't repeat it.
                    GroupedSection("$label · ${group.size}") {
                        group.forEach { job -> PreferenceRow(job.name.ifBlank { job.id }, job.scheduleDisplay,
                            onClick = { selectedId = job.id },
                            modifier = Modifier.testTag("reminders.job.${job.id}")) }
                    }
                }
            }
        }
        }
    }
    if (selected != null) ModalBottomSheet(onDismissRequest = { selectedId = null },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = CompanionColor.Void, contentColor = CompanionColor.Text) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = CompanionSpace.Page).padding(bottom = 24.dp)
            .testTag("reminders.detail"), verticalArrangement = Arrangement.spacedBy(20.dp)) {
            SheetHeading(selected.name.ifBlank { "Schedule" }, { selectedId = null })
            GroupedSection("Schedule") {
                PreferenceRow("Repeat", selected.scheduleDisplay.ifBlank { "Not reported" })
                PreferenceRow("Profile", selected.profile.ifBlank { "Host default" })
                PreferenceRow("State", if (selected.enabled) "Active" else "Paused")
                PreferenceRow("Next run", selected.nextRunAt ?: if (selected.enabled) "Not reported" else "Paused")
            }
            if (selected.prompt.isNotBlank()) GroupedSection("Instruction", padded = true) { Text(selected.prompt, style = CompanionType.Body) }
            GroupedSection("Latest outcome") {
                PreferenceRow("Last run", selected.lastRunAt ?: "Not reported")
                PreferenceRow("Result", selected.lastStatus ?: "No outcome reported yet")
                selected.lastError?.takeIf { it.isNotBlank() }?.let { PreferenceRow("Error", it) }
            }
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                deleteFailure?.takeIf { it.jobId == selected.id }?.let { StatusStrip(it.message, modifier = Modifier.testTag("reminders.delete.error")) }
                ActionButton(if (selected.enabled) "Pause schedule" else "Resume schedule", { onToggleJob(selected.id, selected.enabled) },
                    enabled = !isLoading, modifier = Modifier.testTag("reminders.toggle"))
                ActionButton("Run now", { runRequest = selected }, enabled = !isLoading, kind = ActionKind.PRIMARY,
                    modifier = Modifier.testTag("reminders.run"))
                ActionButton("Delete schedule", { deleteRequest = selected }, enabled = !isLoading, kind = ActionKind.DANGER,
                    modifier = Modifier.testTag("reminders.delete"))
            }
        }
    }
    runRequest?.let { job -> AlertDialog(onDismissRequest = { runRequest = null }, title = { Text("Run this schedule now?") },
        text = { Text("Start one run of ${job.name.ifBlank { job.id }}. The recurring schedule stays unchanged.") },
        confirmButton = { TextButton(onClick = { runRequest = null; onTriggerJob(job.id) }) { Text("Run now") } },
        dismissButton = { TextButton(onClick = { runRequest = null }) { Text("Cancel") } }) }
    deleteRequest?.let { job -> AlertDialog(onDismissRequest = { deleteRequest = null }, containerColor = CompanionColor.VoidElevated,
        modifier = Modifier.testTag("reminders.delete.dialog"), title = { Text("Delete this schedule?") },
        text = { Text("\u201c${job.name.ifBlank { job.id }}\u201d will stop running and be removed from this host. This can\u2019t be undone.", style = CompanionType.Body) },
        confirmButton = { ActionButton("Delete", { deleteRequest = null; onDeleteJob(job.id) }, kind = ActionKind.DANGER_CONFIRM,
            modifier = Modifier.testTag("reminders.delete.confirm")) },
        dismissButton = { ActionButton("Cancel", { deleteRequest = null }, kind = ActionKind.TERTIARY,
            modifier = Modifier.testTag("reminders.delete.cancel")) }) }
}
