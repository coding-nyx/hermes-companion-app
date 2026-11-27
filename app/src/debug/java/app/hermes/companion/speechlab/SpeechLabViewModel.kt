package app.hermes.companion.speechlab

import app.hermes.companion.voice.stt.wavDurationMs

import app.hermes.companion.voice.stt.ModelInstaller
import app.hermes.companion.voice.stt.OnDeviceTranscriber
import app.hermes.companion.voice.stt.SpeechModelSpec
import app.hermes.companion.voice.stt.SpeechModels

import android.app.Application
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.hermes.companion.CompanionApp
import java.io.File
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal sealed interface ModelState {
    data class NotInstalled(val downloadedBytes: Long) : ModelState
    data class Downloading(val done: Long, val total: Long, val step: String) : ModelState
    data object Ready : ModelState
    data class Failed(val message: String) : ModelState
}

internal data class SpeechLabState(
    val prompts: List<LabPrompt> = SpeechLabPrompts.all,
    val recordings: Map<Int, LabRecording> = emptyMap(),
    val recordingPromptId: Int? = null,
    val level: Float = 0f,
    val modelId: String = SpeechModels.parakeet.id,
    val models: Map<String, ModelState> = emptyMap(),
    val compareWithHost: Boolean = false,
    val extraNoiseSuppression: Boolean = true,
    val soakMinutes: Int = 0,
    val threads: Int = 4,
    val running: Boolean = false,
    val progress: String = "",
    val loadMs: Long? = null,
    val loadPssMb: Double? = null,
    val baselinePssMb: Double? = null,
    val run: String? = null,
    val results: List<LabResult> = emptyList(),
    val hostLabel: String? = null,
    val notice: String? = null,
) {
    val recordedCount get() = recordings.size
    fun latestFor(promptId: Int, engine: String) = results.lastOrNull { it.promptId == promptId && it.engine == engine && it.run == run }
}

internal class SpeechLabViewModel(app: Application) : AndroidViewModel(app) {
    private val companion = app as CompanionApp
    private val store = SpeechLabStore(app.noBackupFilesDir)
    private val installer = ModelInstaller(File(app.noBackupFilesDir, "stt"))
    private val recorder = LabRecorder()
    private val _state = MutableStateFlow(SpeechLabState())
    val state: StateFlow<SpeechLabState> = _state
    private var work: Job? = null

    init { refresh() }

    private fun refresh() {
        val results = store.results()
        _state.update { s ->
            s.copy(
                recordings = s.prompts.mapNotNull { p -> store.recording(p)?.let { p.id to it } }.toMap(),
                models = SpeechModels.all.associate { spec ->
                    spec.id to (s.models[spec.id]?.takeIf { it is ModelState.Downloading || it is ModelState.Failed }
                        ?: if (installer.isReady(spec)) ModelState.Ready else ModelState.NotInstalled(installer.downloadedBytes(spec)))
                },
                results = results,
                run = s.run ?: results.lastOrNull()?.run,
                hostLabel = host()?.let { (origin, profile) -> "$profile on $origin" },
            )
        }
    }

    private fun host(): Pair<String, String>? {
        val sticky = runCatching { companion.sticky }.getOrNull() ?: return null
        val origin = sticky.origin ?: return null
        val profile = sticky.profileFor(origin) ?: sticky.profileId ?: return null
        return origin to profile
    }

    fun dismissNotice() = _state.update { it.copy(notice = null) }
    fun selectModel(id: String) = _state.update { it.copy(modelId = id) }
    fun setCompareWithHost(on: Boolean) = _state.update { it.copy(compareWithHost = on) }
    fun setExtraNoiseSuppression(on: Boolean) = _state.update { it.copy(extraNoiseSuppression = on) }
    fun setSoakMinutes(minutes: Int) = _state.update { it.copy(soakMinutes = minutes) }
    fun setThreads(threads: Int) = _state.update { it.copy(threads = threads) }

    fun startRecording(prompt: LabPrompt) {
        if (work?.isActive == true) return
        _state.update { it.copy(recordingPromptId = prompt.id, notice = null) }
        val extraNs = _state.value.extraNoiseSuppression
        work = viewModelScope.launch {
            val meter = launch { while (isActive) { _state.update { it.copy(level = recorder.level) }; delay(80) } }
            try {
                val wav = recorder.record(extraNs)
                if (wavDurationMs(wav) < 300) _state.update { it.copy(notice = "That was too short to keep. Hold record while you speak.") }
                else store.save(prompt, wav, extraNs, note = "")
            } catch (e: CancellationException) { throw e
            } catch (e: Throwable) { _state.update { it.copy(notice = "Recording failed: ${e.message ?: e.javaClass.simpleName}") }
            } finally { meter.cancel(); _state.update { it.copy(recordingPromptId = null, level = 0f) }; refresh() }
        }
    }

    fun stopRecording() = recorder.stop()

    fun deleteRecording(prompt: LabPrompt) { store.delete(prompt); refresh() }

    fun download(id: String) {
        val spec = SpeechModels.byId(id) ?: return
        if (work?.isActive == true) return
        work = viewModelScope.launch {
            setModel(id, ModelState.Downloading(installer.downloadedBytes(spec), spec.totalBytes, "Starting"))
            try {
                installer.install(spec) { done, total, step -> setModel(id, ModelState.Downloading(done, total, step)) }
                setModel(id, ModelState.Ready)
            } catch (e: CancellationException) {
                setModel(id, ModelState.NotInstalled(installer.downloadedBytes(spec))); throw e
            } catch (e: Throwable) { setModel(id, ModelState.Failed(e.message ?: "Download failed")) }
        }
    }

    fun removeModel(id: String) {
        val spec = SpeechModels.byId(id) ?: return
        if (work?.isActive == true) return
        installer.remove(spec)
        setModel(id, ModelState.NotInstalled(0))
    }

    private fun setModel(id: String, model: ModelState) = _state.update { it.copy(models = it.models + (id to model)) }

    fun cancel() { recorder.stop(); work?.cancel() }

    /** Scores every recording with the chosen model (optionally soaking), then the host if asked. */
    fun runBenchmark() {
        if (work?.isActive == true) return
        val s = _state.value
        val spec = SpeechModels.byId(s.modelId) ?: return
        val prompts = s.prompts.filter { it.id in s.recordings }
        if (prompts.isEmpty()) { _state.update { it.copy(notice = "Record at least one prompt first.") }; return }
        if (!installer.isReady(spec)) { _state.update { it.copy(notice = "Download ${spec.label} first.") }; return }
        val hostTarget = if (s.compareWithHost) host() ?: run {
            _state.update { it.copy(notice = "Connect Companion to a host to compare with host speech.") }; return
        } else null
        val run = "run-${System.currentTimeMillis()}"
        _state.update { it.copy(running = true, run = run, loadMs = null, loadPssMb = null, baselinePssMb = null, progress = "Loading ${spec.label}…", notice = null) }
        work = viewModelScope.launch {
            val started = SystemClock.elapsedRealtime()
            try {
                val probe = MemoryProbe()
                val baseline = MemoryProbe().apply { sampleNow() }.peakPssMb
                val (transcriber, loadMs) = timed {
                    probe.during { loadOnDevice(spec, s.threads) }
                }
                transcriber.use { engine ->
                    _state.update { it.copy(loadMs = loadMs, loadPssMb = probe.peakPssMb, baselinePssMb = baseline, progress = "Warming up…") }
                    engine.transcribe(app.hermes.companion.voice.wavPcm16(ByteArray(32_000)))
                    val soakMs = s.soakMinutes * 60_000L
                    var pass = 1
                    while (true) {
                        score(engine, prompts, run, pass, started, probe)
                        if (soakMs == 0L || SystemClock.elapsedRealtime() - started >= soakMs) break
                        pass++
                    }
                    if (soakMs > 0) score(engine, prompts, run, pass + 1, started, probe) // the "after N minutes" pass
                }
                hostTarget?.let { (origin, profile) ->
                    score(HostLabTranscriber(companion.clientFor(origin), origin, profile), prompts, run, 1, started, MemoryProbe())
                }
                _state.update { it.copy(progress = "Done in ${(SystemClock.elapsedRealtime() - started) / 1000} s") }
            } catch (e: CancellationException) {
                _state.update { it.copy(progress = "Stopped. Results so far are saved.") }; throw e
            } catch (e: Throwable) {
                // UnsatisfiedLinkError (wrong CPU) and OOM are Errors, not Exceptions; show them instead of crashing.
                _state.update { it.copy(progress = "", notice = "Benchmark failed: ${e.message ?: e.javaClass.simpleName}") }
            } finally {
                _state.update { it.copy(running = false) }
                refresh()
            }
        }
    }

    private suspend fun loadOnDevice(spec: SpeechModelSpec, threads: Int): LabTranscriber = try {
        OnDeviceLabTranscriber(spec, OnDeviceTranscriber.open(spec, installer.directory(spec), threads))
    } catch (e: UnsatisfiedLinkError) {
        throw IllegalStateException("sherpa-onnx native code is missing for this CPU. The speech lab runs on arm64 phones only.", e)
    }

    private suspend fun score(engine: LabTranscriber, prompts: List<LabPrompt>, run: String, pass: Int, started: Long, probe: MemoryProbe) {
        prompts.forEachIndexed { index, prompt ->
            _state.update { it.copy(progress = "${engine.engine} · pass $pass · ${index + 1} of ${prompts.size} (${prompt.key})") }
            val wav = store.wav(prompt).readBytes()
            val duration = wavDurationMs(wav)
            probe.reset()
            val result = try {
                val (text, latency) = timed { probe.during { engine.transcribe(wav) } }
                val score = WordErrorRate.score(prompt.text, text)
                LabResult(prompt.id, engine.engine, run, pass, text, score.errors, score.referenceWords, latency, duration,
                    probe.peakNativeMb, probe.peakPssMb, batteryTemperatureC(getApplication()), SystemClock.elapsedRealtime() - started)
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) {
                LabResult(prompt.id, engine.engine, run, pass, "", 0, 0, 0, duration, 0.0, 0.0,
                    batteryTemperatureC(getApplication()), SystemClock.elapsedRealtime() - started, e.message ?: e.javaClass.simpleName)
            }
            store.append(result)
            _state.update { it.copy(results = it.results + result) }
        }
    }

    fun clearResults() { if (work?.isActive == true) return; store.clearResults(); _state.update { it.copy(results = emptyList(), run = null, loadMs = null, progress = "") } }

    fun summaryText(): String {
        val s = _state.value
        val rows = s.results.filter { it.run == s.run }
        return buildString {
            appendLine("Companion speech lab")
            appendLine("Device: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE}")
            appendLine("Run: ${s.run ?: "none"} · model ${s.modelId} · threads ${s.threads} · soak ${s.soakMinutes} min · load ${s.loadMs ?: "?"} ms")
            appendLine("Memory (PSS): before load ${s.baselinePssMb?.let { "%.0f".format(it) } ?: "?"} MB, after load ${s.loadPssMb?.let { "%.0f".format(it) } ?: "?"} MB")
            appendLine("Recordings: ${s.recordedCount} of ${s.prompts.size}")
            LabSummary.of(rows).forEach { appendLine(it.line()) }
            appendLine("Licences: ${SpeechModels.all.joinToString("; ") { it.licence }}; sherpa-onnx 2.0.1 Apache-2.0")
        }
    }

    /** Zips recordings, results.csv and the summary into cache for the share sheet. */
    fun export(): File = store.export(File(getApplication<Application>().cacheDir, "speechlab"), summaryText())
}
