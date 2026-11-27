package app.hermes.companion.voice.stt

import app.hermes.companion.model.SynthesizedSpeech
import app.hermes.companion.voice.SpeechTransport
import app.hermes.companion.voice.wavPcm16
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UtteranceTranscriberTest {
    @Test fun theHostTranscriberHandsTheWavStraightToTheHostAndSaysSoWhenItFails() = runBlocking<Unit> {
        var received: ByteArray? = null
        val transport = object : SpeechTransport {
            override suspend fun transcribe(wav: ByteArray): String { received = wav; return "from host" }
            override suspend fun synthesize(text: String): SynthesizedSpeech = error("not used")
        }
        val t = HostTranscriber(transport)
        val wav = byteArrayOf(1, 2, 3)
        assertEquals("from host", t.transcribe(wav))
        assertTrue(received!!.contentEquals(wav))
        assertEquals("Couldn't reach the host's speech service. Say that again.", t.failureNotice)
    }

    @Test fun captureWavIsScaledToMinusOneToOneWithItsHeaderRemoved() {
        val pcm = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putShort(0).putShort(16384).putShort(-32768).putShort(32767).array()
        val samples = pcm16ToFloat(wavPcm16(pcm))
        assertEquals(4, samples.size)
        assertEquals(0f, samples[0], 0f)
        assertEquals(0.5f, samples[1], 0f)
        assertEquals(-1f, samples[2], 0f)
        assertEquals(32767 / 32768f, samples[3], 0f)
    }

    @Test fun headerlessPcmIsReadAsRawSamples() {
        assertEquals(3, pcm16ToFloat(ByteArray(6)).size)
    }
}
