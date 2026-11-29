package app.hermes.companion.voice

import android.os.SystemClock
import android.util.Log

/**
 * Local timing only: no transcript, audio, identifiers or provider credentials. Every line is `name=value` under the
 * `VoiceTiming` log tag so the S22 acceptance numbers can be read straight from logcat. [summary] prints the
 * percentiles for the call.
 */
internal class VoiceTimings(
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
    private val log: (String) -> Unit = { Log.i("VoiceTiming", it) },
) {
    private var callStart = 0L
    private var turnStart = 0L
    private var sttStart = 0L
    private var pendingWaitMs = 0L
    private var endpointWaitMs = 0L
    private var firstText = false
    private var firstAudio = false
    private val endToAudio = mutableListOf<Long>()
    private val gaps = mutableListOf<Long>()
    private var underruns = 0
    private var replies = 0
    private var merged = 0
    private var expired = 0

    @Synchronized fun start() {
        callStart = clock(); turnStart = callStart
        endToAudio.clear(); gaps.clear(); underruns = 0; replies = 0; merged = 0; expired = 0
    }
    @Synchronized fun ready() = record("capture_ready_ms", callStart)

    /**
     * An utterance reached transcription. [waitedMs] is how long the capture waited after the last word before calling
     * it finished. This does not start a turn: a cough or echo that transcribes to nothing leaves the turn alone.
     */
    @Synchronized fun utterance(waitedMs: Long = 0) { sttStart = clock(); pendingWaitMs = waitedMs }

    /** The latest utterance became a request to Hermes: measure the turn from where that utterance began. */
    @Synchronized fun turnSubmitted() {
        turnStart = sttStart; endpointWaitMs = pendingWaitMs; firstText = false; firstAudio = false
    }
    @Synchronized fun transcribed() = record("stt_ms", sttStart)
    @Synchronized fun text() { if (!firstText) { firstText = true; record("first_hermes_text_ms", turnStart) } }

    @Synchronized fun audio() {
        if (firstAudio) return
        firstAudio = true
        record("first_playback_callback_ms", turnStart)
        val total = endpointWaitMs + (clock() - turnStart)
        endToAudio += total
        log("end_of_speech_to_first_audio_ms=$total")
    }

    /** One reply finished playing. */
    @Synchronized fun playback(report: PcmPlaybackReport) {
        replies++
        underruns += report.underruns
        gaps += report.gapsMs
        log("playback_underruns=${report.underruns} prebuffer_ms=${report.prebufferMs}")
        report.gapsMs.forEach { log("inter_chunk_gap_ms=$it") }
    }

    /** Fragments joined into one turn before sending. */
    @Synchronized fun heldAndMerged(parts: Int) { merged++; log("held_merged_parts=$parts") }

    /** A held fragment got no continuation and went out as it was. */
    @Synchronized fun holdExpired() { expired++; log("hold_expired") }

    fun stopping(): Long = clock()
    @Synchronized fun stopped(since: Long) = record("playback_stop_call_ms", since)

    @Synchronized fun summary() {
        log("summary turns=${endToAudio.size} replies=$replies merged=$merged expired=$expired underruns=$underruns " +
            "end_to_audio_p50=${percentile(endToAudio, 50)} end_to_audio_p90=${percentile(endToAudio, 90)} " +
            "gap_count=${gaps.size} gap_p50=${percentile(gaps, 50)} gap_p90=${percentile(gaps, 90)}")
    }

    private fun record(name: String, since: Long) { log("$name=${clock() - since}") }

    companion object {
        /** Nearest-rank percentile; 0 for no samples. */
        fun percentile(values: List<Long>, percent: Int): Long {
            if (values.isEmpty()) return 0
            val sorted = values.sorted()
            val rank = Math.ceil(percent / 100.0 * sorted.size).toInt().coerceIn(1, sorted.size)
            return sorted[rank - 1]
        }
    }
}
