package app.hermes.companion.speechlab

import app.hermes.companion.voice.stt.wavDurationMs

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

@Serializable
internal data class LabRecording(
    val promptId: Int,
    val reference: String,
    val recordedAtMs: Long,
    val durationMs: Long,
    val extraNoiseSuppression: Boolean,
    val note: String = "",
)

@Serializable
internal data class LabResult(
    val promptId: Int,
    val engine: String,
    val run: String,
    val pass: Int,
    val text: String,
    val errors: Int,
    val referenceWords: Int,
    val latencyMs: Long,
    val durationMs: Long,
    val peakNativeMb: Double,
    val peakPssMb: Double,
    val batteryC: Double?,
    val elapsedSinceRunStartMs: Long,
    val error: String = "",
) {
    val wer get() = WordErrorRate.Score(errors, referenceWords).rate
    val realTimeFactor get() = if (durationMs > 0) latencyMs.toDouble() / durationMs else 0.0
}

/**
 * App-private, no-backup storage for the lab: `speechlab/recordings/pNN.{wav,json}` and
 * `speechlab/results.json`. Results append as each utterance finishes, so a crash or a
 * killed app loses nothing already measured.
 */
internal class SpeechLabStore(base: File) {
    private val root = File(base, "speechlab").apply { mkdirs() }
    private val recordings = File(root, "recordings").apply { mkdirs() }
    private val resultsFile = File(root, "results.json")
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

    fun wav(prompt: LabPrompt) = File(recordings, "${prompt.key}.wav")
    private fun meta(prompt: LabPrompt) = File(recordings, "${prompt.key}.json")

    fun recording(prompt: LabPrompt): LabRecording? = runCatching {
        meta(prompt).takeIf { it.isFile && wav(prompt).isFile }?.let { json.decodeFromString(LabRecording.serializer(), it.readText()) }
    }.getOrNull()

    fun save(prompt: LabPrompt, wav: ByteArray, extraNs: Boolean, note: String) {
        val tmp = File(recordings, "${prompt.key}.wav.tmp").apply { writeBytes(wav) }
        check(tmp.renameTo(wav(prompt))) { "Could not save recording ${prompt.key}" }
        meta(prompt).writeText(json.encodeToString(LabRecording.serializer(),
            LabRecording(prompt.id, prompt.text, System.currentTimeMillis(), wavDurationMs(wav), extraNs, note)))
    }

    fun delete(prompt: LabPrompt) { wav(prompt).delete(); meta(prompt).delete() }

    @Synchronized fun results(): List<LabResult> = runCatching {
        if (resultsFile.isFile) json.decodeFromString(ListSerializer(LabResult.serializer()), resultsFile.readText()) else emptyList()
    }.getOrDefault(emptyList())

    @Synchronized fun append(result: LabResult) {
        val next = results() + result
        val tmp = File(root, "results.json.tmp").apply { writeText(json.encodeToString(ListSerializer(LabResult.serializer()), next)) }
        check(tmp.renameTo(resultsFile)) { "Could not save results" }
    }

    @Synchronized fun clearResults() { resultsFile.delete() }

    /** One zip with every recording, its reference, all results as CSV and a device summary. */
    fun export(into: File, summary: String): File {
        into.mkdirs()
        val zip = File(into, "speech-lab-${System.currentTimeMillis()}.zip")
        ZipOutputStream(zip.outputStream().buffered()).use { out ->
            fun put(name: String, bytes: ByteArray) { out.putNextEntry(ZipEntry(name)); out.write(bytes); out.closeEntry() }
            recordings.listFiles().orEmpty().filter { it.extension == "wav" || it.extension == "json" }.sortedBy { it.name }
                .forEach { put("recordings/${it.name}", it.readBytes()) }
            put("results.csv", resultsCsv(results()).toByteArray())
            put("summary.txt", summary.toByteArray())
        }
        return zip
    }

    companion object {
        fun resultsCsv(rows: List<LabResult>): String = buildString {
            appendLine("prompt,engine,run,pass,errors,reference_words,wer,latency_ms,duration_ms,rtf,peak_native_mb,peak_pss_mb,battery_c,elapsed_ms,text,error")
            rows.forEach { r ->
                appendLine(listOf("p%02d".format(r.promptId), r.engine, r.run, r.pass, r.errors, r.referenceWords,
                    num(r.wer, 4), r.latencyMs, r.durationMs, num(r.realTimeFactor, 3),
                    num(r.peakNativeMb, 1), num(r.peakPssMb, 1), r.batteryC?.let { num(it, 1) } ?: "",
                    r.elapsedSinceRunStartMs, csv(r.text), csv(r.error)).joinToString(","))
            }
        }
        private fun num(value: Double, digits: Int) = String.format(java.util.Locale.ROOT, "%.${digits}f", value)
        private fun csv(value: String) = "\"" + value.replace("\"", "\"\"").replace('\n', ' ') + "\""
    }
}
