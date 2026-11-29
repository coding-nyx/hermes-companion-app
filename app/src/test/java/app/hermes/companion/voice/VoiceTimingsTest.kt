package app.hermes.companion.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceTimingsTest {
    private var now = 1_000L
    private val lines = mutableListOf<String>()
    private val timings = VoiceTimings(clock = { now }, log = lines::add)

    @Test fun nearestRankPercentiles() {
        val values = listOf(100L, 200L, 300L, 400L, 500L, 600L, 700L, 800L, 900L, 1_000L)
        assertEquals(500, VoiceTimings.percentile(values, 50))
        assertEquals(900, VoiceTimings.percentile(values, 90))
        assertEquals(0, VoiceTimings.percentile(emptyList(), 50))
        assertEquals(7, VoiceTimings.percentile(listOf(7L), 90))
    }

    @Test fun endOfSpeechToFirstAudioIncludesTheEndpointWait() {
        timings.start()
        now += 100
        timings.utterance(waitedMs = 900); timings.turnSubmitted()
        now += 400; timings.transcribed()
        now += 1_200; timings.text()
        now += 800; timings.audio()
        now += 50; timings.audio() // only the first audio of a turn counts
        assertTrue(lines.contains("stt_ms=400"))
        assertTrue(lines.contains("first_hermes_text_ms=1600"))
        assertTrue(lines.contains("first_playback_callback_ms=2400"))
        assertEquals(1, lines.count { it.startsWith("end_of_speech_to_first_audio_ms=") })
        assertTrue(lines.contains("end_of_speech_to_first_audio_ms=3300"))
    }

    @Test fun summaryReportsPercentilesGapsAndUnderrunsForTheCall() {
        timings.start()
        for (audioMs in listOf(1_000L, 2_000L, 3_000L)) {
            timings.utterance(waitedMs = 500); timings.turnSubmitted(); now += audioMs; timings.audio()
        }
        timings.playback(PcmPlaybackReport(underruns = 1, prebufferMs = 200, gapsMs = listOf(100L, 400L)))
        timings.playback(PcmPlaybackReport(underruns = 0, prebufferMs = 180, gapsMs = listOf(300L)))
        timings.heldAndMerged(2)
        timings.summary()
        val summary = lines.last()
        assertTrue(summary, summary.startsWith("summary turns=3 replies=2 merged=1 expired=0 underruns=1 "))
        assertTrue(summary, "end_to_audio_p50=2500" in summary && "end_to_audio_p90=3500" in summary)
        assertTrue(summary, "gap_count=3 gap_p50=300 gap_p90=400" in summary)
        assertTrue(lines.contains("inter_chunk_gap_ms=400"))
        assertTrue(lines.contains("held_merged_parts=2"))
    }

    @Test fun aNewCallStartsFromZero() {
        timings.start(); timings.utterance(100); timings.turnSubmitted(); now += 10; timings.audio()
        timings.start(); timings.summary()
        assertTrue(lines.last().startsWith("summary turns=0 replies=0 merged=0 expired=0 underruns=0 "))
    }

    @Test fun aBlankOrEchoUtteranceDuringATurnDoesNotStartItOver() {
        timings.start()
        timings.utterance(waitedMs = 100); timings.turnSubmitted()
        now += 500; timings.audio()
        assertEquals(1, lines.count { it.startsWith("end_of_speech_to_first_audio_ms=") })
        // A cough or the speaker's own echo is transcribed to nothing while Hermes is still talking.
        timings.utterance(waitedMs = 50); now += 30; timings.transcribed()
        now += 200; timings.audio()
        assertEquals("the turn's first audio is not counted twice", 1, lines.count { it.startsWith("end_of_speech_to_first_audio_ms=") })
        timings.utterance(waitedMs = 100); timings.turnSubmitted(); now += 700; timings.audio()
        assertEquals("the next real turn is measured", 2, lines.count { it.startsWith("end_of_speech_to_first_audio_ms=") })
        assertTrue(lines.contains("end_of_speech_to_first_audio_ms=800"))
    }

    @Test fun playbackReportsFromTheAudioThreadAndTheMainThreadDoNotLoseCounts() {
        val sync = VoiceTimings(clock = { 0L }, log = {})
        val out = java.util.concurrent.CopyOnWriteArrayList<String>()
        val counting = VoiceTimings(clock = { 0L }, log = { out += it })
        val threads = (1..4).map {
            Thread { repeat(1_000) { counting.playback(PcmPlaybackReport(1, 0, listOf(10L, 20L))) } }.also(Thread::start)
        }
        val reader = Thread { repeat(200) { counting.summary() } }.also(Thread::start)
        (threads + reader).forEach { it.join(20_000); assertFalse("a worker hung", it.isAlive) }
        counting.summary()
        val summary = out.last { it.startsWith("summary ") }
        assertTrue(summary, "replies=4000 " in summary && "underruns=4000 " in summary && "gap_count=8000 " in summary)
        sync.summary()
    }
}
