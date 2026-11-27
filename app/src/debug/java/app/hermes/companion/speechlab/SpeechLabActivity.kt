package app.hermes.companion.speechlab

import app.hermes.companion.voice.stt.ModelInstaller
import app.hermes.companion.voice.stt.SpeechModels

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.hermes.companion.design.*
import java.util.Locale

/** Debug-only screen: record the user's voice against fixed prompts and score on-device models. */
class SpeechLabActivity : ComponentActivity() {
    private val model: SpeechLabViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            CompanionTheme {
                val state by model.state.collectAsStateWithLifecycle()
                SpeechLabScreen(state, model, onBack = ::finish, onShare = ::share)
            }
        }
    }

    private fun share() {
        runCatching {
            val zip = model.export()
            val uri = FileProvider.getUriForFile(this, "$packageName.files", zip)
            val send = Intent(Intent.ACTION_SEND).setType("application/zip").putExtra(Intent.EXTRA_STREAM, uri)
                .putExtra(Intent.EXTRA_SUBJECT, "Companion speech lab results").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(send, "Share speech lab results"))
        }.onFailure { android.widget.Toast.makeText(this, "Export failed: ${it.message}", android.widget.Toast.LENGTH_LONG).show() }
    }
}

@Composable
private fun SpeechLabScreen(state: SpeechLabState, model: SpeechLabViewModel, onBack: () -> Unit, onShare: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var pending by remember { mutableStateOf<LabPrompt?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        pending?.let { if (granted) model.startRecording(it) }
        pending = null
    }
    fun record(prompt: LabPrompt) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) model.startRecording(prompt)
        else { pending = prompt; permission.launch(Manifest.permission.RECORD_AUDIO) }
    }
    val busy = state.running || state.recordingPromptId != null || state.models.values.any { it is ModelState.Downloading }
    LocalView.current.keepScreenOn = busy

    Column(Modifier.fillMaxSize().background(CompanionColor.Void).safeDrawingPadding()) {
        PageToolbar("Speech lab", "${state.recordedCount} of ${state.prompts.size} recorded · debug build only",
            leading = { BackButton(onBack) })
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 32.dp)) {
            state.notice?.let { notice ->
                item { StatusStrip(notice, Modifier.padding(horizontal = CompanionSpace.Page, vertical = 8.dp), actionLabel = "Dismiss", onAction = model::dismissNotice) }
            }
            item { ModelSection(state, model, busy) }
            item { OptionsSection(state, model, busy) }
            item { BenchmarkSection(state, model, onShare) }
            item {
                Text("Prompts", style = CompanionType.Meta, modifier = Modifier.padding(start = CompanionSpace.Page, top = 20.dp, bottom = 4.dp))
                Text("Read each line as you would say it to a bot. Tap Record, speak, then Stop.",
                    style = CompanionType.Secondary, modifier = Modifier.padding(horizontal = CompanionSpace.Page))
            }
            items(state.prompts, key = { it.id }) { prompt -> PromptRow(prompt, state, model, onRecord = { record(prompt) }) }
        }
    }
}

/** Icon-only back control with a full 48 dp target and a spoken name. */
@Composable
private fun BackButton(onBack: () -> Unit) {
    androidx.compose.material3.IconButton(onClick = onBack,
        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).semantics { contentDescription = "Back" }) {
        StudioSymbol("arrow_back", CompanionColor.Text)
    }
}

@Composable
private fun ModelSection(state: SpeechLabState, model: SpeechLabViewModel, busy: Boolean) {
    GroupedSection("On-device model") {
        SpeechModels.all.forEach { spec ->
            val modelState = state.models[spec.id] ?: ModelState.NotInstalled(0)
            val detail = when (modelState) {
                is ModelState.Ready -> "Downloaded · ${ModelInstaller.mb(spec.totalBytes)}"
                is ModelState.Downloading -> "${modelState.step} · ${ModelInstaller.mb(modelState.done)} of ${ModelInstaller.mb(modelState.total)}"
                is ModelState.Failed -> modelState.message
                is ModelState.NotInstalled -> if (modelState.downloadedBytes > 0) "Paused at ${ModelInstaller.mb(modelState.downloadedBytes)} of ${ModelInstaller.mb(spec.totalBytes)}"
                    else "Not downloaded · ${ModelInstaller.mb(spec.totalBytes)}"
            }
            PreferenceRow(spec.label, detail, selected = state.modelId == spec.id, enabled = !busy,
                onClick = { model.selectModel(spec.id) }, valueBusy = modelState is ModelState.Downloading,
                value = if (state.modelId == spec.id) "Selected" else null, modifier = Modifier.testTag("speechlab.model.${spec.id}"))
            Row(Modifier.padding(horizontal = CompanionSpace.Page, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                when (modelState) {
                    is ModelState.Ready -> ActionButton("Remove", { model.removeModel(spec.id) }, kind = ActionKind.TERTIARY, enabled = !busy)
                    is ModelState.Downloading -> ActionButton("Pause", model::cancel, kind = ActionKind.SECONDARY)
                    else -> ActionButton(if ((modelState as? ModelState.NotInstalled)?.downloadedBytes?.let { it > 0 } == true) "Resume download" else "Download",
                        { model.download(spec.id) }, kind = ActionKind.SECONDARY, enabled = !busy)
                }
            }
        }
    }
}

@Composable
private fun OptionsSection(state: SpeechLabState, model: SpeechLabViewModel, busy: Boolean) {
    GroupedSection("Options") {
        PreferenceToggle("Compare with host", state.compareWithHost, { model.setCompareWithHost(!state.compareWithHost) },
            summary = state.hostLabel?.let { "Also send each recording to $it, today's speech path" } ?: "Connect Companion to a host first",
            enabled = !busy && state.hostLabel != null)
        PreferenceToggle("Extra noise suppression", state.extraNoiseSuppression, { model.setExtraNoiseSuppression(!state.extraNoiseSuppression) },
            summary = "On matches voice calls today. Applies to new recordings.", enabled = !busy)
        PreferenceToggle("Run for 5 minutes", state.soakMinutes > 0, { model.setSoakMinutes(if (state.soakMinutes > 0) 0 else 5) },
            summary = "Repeats the set to measure speed once the phone is warm", enabled = !busy)
        PreferenceToggle("Use 4 threads", state.threads == 4, { model.setThreads(if (state.threads == 4) 2 else 4) },
            summary = "Off uses 2 threads", enabled = !busy)
    }
}

@Composable
private fun BenchmarkSection(state: SpeechLabState, model: SpeechLabViewModel, onShare: () -> Unit) {
    val rows = state.results.filter { it.run == state.run }
    GroupedSection("Benchmark") {
        Column(Modifier.padding(horizontal = CompanionSpace.Page, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (state.progress.isNotBlank()) Text(state.progress, style = CompanionType.Secondary, modifier = Modifier.testTag("speechlab.progress"))
            state.loadMs?.let { Text("Model loaded in $it ms" + (state.loadPssMb?.let { pss -> " · ${"%.0f".format(Locale.ROOT, pss)} MB in use" } ?: ""), style = CompanionType.Meta) }
            LabSummary.of(rows).forEach { Text(it.line(), style = CompanionType.Body, modifier = Modifier.testTag("speechlab.summary.${it.engine}")) }
            if (rows.isEmpty() && !state.running) Text("No results yet.", style = CompanionType.Secondary)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state.running) ActionButton("Stop", model::cancel, kind = ActionKind.DANGER, modifier = Modifier.testTag("speechlab.stop"))
                else ActionButton("Run benchmark", model::runBenchmark, kind = ActionKind.PRIMARY,
                    enabled = state.recordedCount > 0 && state.recordingPromptId == null, modifier = Modifier.testTag("speechlab.run"))
                ActionButton("Share results", onShare, kind = ActionKind.SECONDARY, enabled = !state.running && state.recordedCount > 0)
            }
            if (state.results.isNotEmpty() && !state.running) ActionButton("Clear results", model::clearResults, kind = ActionKind.TERTIARY)
        }
    }
}

@Composable
private fun PromptRow(prompt: LabPrompt, state: SpeechLabState, model: SpeechLabViewModel, onRecord: () -> Unit) {
    val recording = state.recordings[prompt.id]
    val active = state.recordingPromptId == prompt.id
    val locked = state.running || (state.recordingPromptId != null && !active)
    Column(Modifier.fillMaxWidth().padding(horizontal = CompanionSpace.Page, vertical = 10.dp).testTag("speechlab.prompt.${prompt.key}"),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("${prompt.id}. ${prompt.text}", style = CompanionType.Body)
        Text(when {
            active -> "Recording… tap Stop when you finish"
            recording != null -> "Recorded · ${"%.1f".format(Locale.ROOT, recording.durationMs / 1000.0)} s" + if (recording.extraNoiseSuppression) "" else " · no extra noise suppression"
            else -> "Not recorded"
        }, style = CompanionType.Meta)
        if (active) Box(Modifier.fillMaxWidth().height(6.dp).background(CompanionColor.VoidSurface, RoundedCornerShape(3.dp))) {
            Box(Modifier.fillMaxWidth(state.level.coerceIn(0.02f, 1f)).fillMaxHeight().background(CompanionColor.Accent, RoundedCornerShape(3.dp)))
        }
        listOfNotNull(state.latestFor(prompt.id, state.modelId), state.latestFor(prompt.id, "host")).forEach { result ->
            val label = if (result.engine == "host") "Host" else SpeechModels.byId(result.engine)?.label ?: result.engine
            Text(if (result.error.isNotEmpty()) "$label: failed · ${result.error}"
                else "$label · ${"%.0f".format(Locale.ROOT, result.wer * 100)}% WER · ${result.latencyMs} ms: “${result.text}”",
                style = CompanionType.Secondary)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (active) ActionButton("Stop", model::stopRecording, kind = ActionKind.PRIMARY, modifier = Modifier.testTag("speechlab.stoprec.${prompt.key}"))
            else ActionButton(if (recording != null) "Record again" else "Record", onRecord, kind = ActionKind.SECONDARY,
                enabled = !locked, modifier = Modifier.testTag("speechlab.record.${prompt.key}"))
            if (recording != null && !active) ActionButton("Delete", { model.deleteRecording(prompt) }, kind = ActionKind.TERTIARY, enabled = !locked)
        }
    }
}
