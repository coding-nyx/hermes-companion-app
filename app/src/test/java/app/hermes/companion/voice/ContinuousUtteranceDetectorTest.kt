package app.hermes.companion.voice

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class ContinuousUtteranceDetectorTest {
    @Test fun aMinuteOfSilenceNeverEndsListeningOrCreatesAnUtterance() {
        val detector = ContinuousUtteranceDetector()
        repeat(3000) {
            val frame = detector.feed(ShortArray(320))
            assertFalse(frame.started); assertNull(frame.pcm)
        }
        var starts = 0
        repeat(20) { if (detector.feed(ShortArray(320) { 3000 }).started) starts++ }
        var pcm: ByteArray? = null
        repeat(60) { detector.feed(ShortArray(320)).pcm?.let { pcm = it } }
        assertEquals(1, starts)
        val result = requireNotNull(pcm)
        val voiced = result.asList().chunked(2).count { it[0] != 0.toByte() || it[1] != 0.toByte() }
        assertEquals(20 * 320, voiced) // The onset is retained while speech is being confirmed.
        assertTrue(result.size < 16000 * 2 * 2)
        result.fill(0)
    }

    @Test fun resetDiscardsAnInterruptedCaptureAndPacingControlsOnlyUtteranceBoundaries() {
        val detector = ContinuousUtteranceDetector(1400)
        repeat(20) { detector.feed(ShortArray(320) { 3000 }) }
        detector.reset()
        repeat(100) { assertNull(detector.feed(ShortArray(320)).pcm) }
        repeat(15) { detector.feed(ShortArray(320) { 5000 }) }
        repeat(69) { assertNull(detector.feed(ShortArray(320)).pcm) }
        assertNotNull(detector.feed(ShortArray(320)).pcm)
    }

    @Test fun aShortFragmentWaitsLongerThanALongSentenceBeforeItEnds() {
        fun silenceFramesUntilEnd(speechFrames: Int): Int {
            val detector = ContinuousUtteranceDetector(900)
            repeat(100) { detector.feed(noise(60)) }
            repeat(speechFrames) { i -> detector.feed(if (i % 5 == 4) noise(80) else tone(6000)) } // speech always dips
            var frames = 0
            while (frames < 200) { frames++; if (detector.feed(ShortArray(320)).pcm != null) break }
            return frames
        }
        val fragment = silenceFramesUntilEnd(speechFrames = 20) // 0.4 s of speech
        val sentence = silenceFramesUntilEnd(speechFrames = 150) // 3 s
        val monologue = silenceFramesUntilEnd(speechFrames = 300) // 6 s
        // The last speech frame can itself be a dip, so allow one frame (20 ms) either way.
        assertTrue("fragment waits 1,200 ms, was ${fragment * 20}", fragment in 59..61)
        assertTrue("a sentence waits the setting, 900 ms, was ${sentence * 20}", sentence in 44..46)
        assertTrue("a long monologue waits 700 ms, was ${monologue * 20}", monologue in 34..36)
    }

    @Test fun syllableDipsDoNotPreventOnset() {
        val detector = ContinuousUtteranceDetector()
        repeat(100) { detector.feed(noise(60)) }
        // Real speech alternates loud and soft frames; strictly consecutive counting never started.
        var started = false
        repeat(20) { i -> if (detector.feed(if (i % 3 == 2) noise(80) else tone(1500)).started) started = true }
        assertTrue(started)
    }

    @Test fun softSpeechInAQuietRoomStillStartsAndTheFloorDoesNotLearnIt() {
        val detector = ContinuousUtteranceDetector()
        repeat(150) { detector.feed(noise(40)) }
        var started = false
        // Below the old fixed 600 RMS gate.
        repeat(30) { i -> if (detector.feed(if (i % 4 == 3) noise(40) else tone(420)).started) started = true }
        assertTrue(started)
    }

    @Test fun steadyFanNoiseAboveTheOldGateIsLearnedAsTheRoomFloor() {
        val detector = ContinuousUtteranceDetector()
        var starts = 0
        var utterances = 0
        // 30 s of a constant 900 RMS fan: at most one false start, which then ends.
        repeat(1500) { val f = detector.feed(noise(900)); if (f.started) starts++; if (f.pcm != null || f.discarded) utterances++ }
        assertTrue("starts=$starts", starts <= 1)
        assertEquals(starts, utterances)
        // Speech over the fan is still heard.
        var started = false
        repeat(25) { if (detector.feed(tone(6000)).started) started = true }
        assertTrue(started)
    }

    @Test fun aSoftPassageMidSentenceDoesNotSplitTheUtterance() {
        val detector = ContinuousUtteranceDetector(600)
        repeat(100) { detector.feed(noise(50)) }
        repeat(20) { detector.feed(tone(3000)) }
        // 800 ms of soft continuation (about 15 dB down): kept, though below the start threshold.
        repeat(40) { assertNull(detector.feed(tone(500)).pcm) }
        repeat(20) { assertNull(detector.feed(tone(3000)).pcm) }
        var pcm: ByteArray? = null
        repeat(40) { detector.feed(noise(50)).pcm?.let { pcm = it } }
        assertNotNull(pcm)
    }

    @Test fun aShortClickIsDiscardedInsteadOfTranscribed() {
        val detector = ContinuousUtteranceDetector(600)
        repeat(100) { detector.feed(noise(50)) }
        var started = false
        repeat(7) { if (detector.feed(tone(5000)).started) started = true }
        assertTrue(started)
        var discarded = false
        var pcm: ByteArray? = null
        // A fragment this short waits the setting plus 300 ms (900 ms) before it ends.
        repeat(50) { val f = detector.feed(noise(50)); if (f.discarded) discarded = true; f.pcm?.let { pcm = it } }
        assertTrue(discarded)
        assertNull(pcm)
    }

    @Test fun playbackRaisesTheOnsetBarSoEchoResidualDoesNotBargeIn() {
        val detector = ContinuousUtteranceDetector()
        repeat(100) { detector.feed(noise(50)) }
        detector.outputAudible = true
        repeat(50) { assertFalse(detector.feed(tone(500)).started) }
        var started = false
        repeat(20) { if (detector.feed(tone(4000)).started) started = true }
        assertTrue(started)
    }

    @Test fun onAHeadsetPlaybackDoesNotRaiseTheOnsetBar() {
        val detector = ContinuousUtteranceDetector()
        repeat(100) { detector.feed(noise(50)) }
        detector.outputAudible = true
        detector.echoRisk = false
        // The same soft speech that the loudspeaker guard rejects is the caller's own voice here.
        var started = false
        repeat(20) { if (detector.feed(tone(500)).started) started = true }
        assertTrue(started)
    }

    @Test fun theLoudspeakerGuardStillRejectsTheSameSoftSound() {
        val detector = ContinuousUtteranceDetector()
        repeat(100) { detector.feed(noise(50)) }
        detector.outputAudible = true
        detector.echoRisk = true
        repeat(50) { assertFalse(detector.feed(tone(500)).started) }
    }

    @Test fun forgettingTheRoomRelearnsTheFloorForANewMicrophone() {
        val detector = ContinuousUtteranceDetector()
        // The loudspeaker microphone sat in a noisy room: floor near 900, so soft speech is under the bar.
        repeat(150) { detector.feed(noise(900)) }
        repeat(30) { assertFalse(detector.feed(tone(1500)).started) }
        detector.reset(); detector.forgetRoom()
        // A headset microphone in the same room hears it far quieter; its own floor is learned from scratch.
        repeat(150) { detector.feed(noise(50)) }
        var started = false
        repeat(20) { if (detector.feed(tone(1500)).started) started = true }
        assertTrue(started)
    }

    @Test fun levelIsNormalisedAgainstTheStartThreshold() {
        val detector = ContinuousUtteranceDetector()
        repeat(100) { detector.feed(noise(50)) }
        assertTrue(detector.feed(noise(50)).level < 0.3f)
        assertTrue(detector.feed(tone(5000)).level > 0.9f)
    }

    @Test fun aReverbTailAfterLoudSpeechCountsAsTheEndOfTheTurn() {
        val detector = ContinuousUtteranceDetector(600)
        repeat(100) { detector.feed(noise(50)) }
        repeat(50) { detector.feed(tone(4000)) }
        // A tail 25 dB under the speech is not more speech, even though it is above the room floor.
        var pcm: ByteArray? = null
        repeat(40) { detector.feed(tone(220)).pcm?.let { pcm = it } }
        assertNotNull(pcm)
    }

    @Test fun babbleThatHoversAboveTheFloorStillEndsTheTurn() {
        val detector = ContinuousUtteranceDetector(600)
        // Café noise: dips to about 300, averages about 700.
        repeat(150) { i -> detector.feed(if (i % 5 == 0) noise(300) else noise(700)) }
        var started = false
        repeat(40) { if (detector.feed(tone(5000)).started) started = true }
        assertTrue(started)
        var pcm: ByteArray? = null
        repeat(60) { i -> detector.feed(if (i % 5 == 0) noise(300) else noise(700)).pcm?.let { pcm = it } }
        assertNotNull(pcm)
    }

    @Test fun aMonologueIsSplitAtThirtySeconds() {
        val detector = ContinuousUtteranceDetector()
        repeat(100) { detector.feed(noise(50)) }
        var pcm: ByteArray? = null
        var frames = 0
        while (pcm == null && frames < 2000) { frames++; detector.feed(if (frames % 10 == 0) noise(50) else tone(3000)).pcm?.let { pcm = it } }
        assertNotNull(pcm)
        assertTrue("frames=$frames", frames in 1400..1600)
    }

    private fun tone(rms: Int): ShortArray {
        val amplitude = rms * 1.4142
        return ShortArray(320) { (amplitude * sin(2 * PI * 200 * it / 16000)).toInt().toShort() }
    }
    private val random = java.util.Random(7)
    private fun noise(rms: Int): ShortArray = ShortArray(320) { (random.nextGaussian() * rms).toInt().coerceIn(-32768, 32767).toShort() }
}
