package app.hermes.companion.speechlab

import app.hermes.companion.voice.stt.wavDurationMs

import app.hermes.companion.voice.stt.pcm16ToFloat

import app.hermes.companion.voice.wavPcm16
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.ZipFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechLabDataTest {
    @Test fun wavWriterProducesA16kMonoPcm16Header() {
        val pcm = ByteArray(32_000) { (it % 7).toByte() } // one second
        val wav = wavPcm16(pcm)
        val header = ByteBuffer.wrap(wav, 0, 44).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(wav, 0, 4))
        assertEquals(36 + pcm.size, header.getInt(4))
        assertEquals("WAVEfmt ", String(wav, 8, 8))
        assertEquals(16, header.getInt(16))
        assertEquals(1.toShort(), header.getShort(20))      // PCM
        assertEquals(1.toShort(), header.getShort(22))      // mono
        assertEquals(16000, header.getInt(24))
        assertEquals(32000, header.getInt(28))              // byte rate
        assertEquals(2.toShort(), header.getShort(32))      // block align
        assertEquals(16.toShort(), header.getShort(34))     // bits
        assertEquals("data", String(wav, 36, 4))
        assertEquals(pcm.size, header.getInt(40))
        assertArrayEquals(pcm, wav.copyOfRange(44, wav.size))
        assertEquals(1000L, wavDurationMs(wav))
    }

    @Test fun pcmReaderSkipsTheHeaderAndScales() {
        val pcm = ByteBuffer.allocate(6).order(ByteOrder.LITTLE_ENDIAN).putShort(0).putShort(16384).putShort(-32768).array()
        val samples = pcm16ToFloat(wavPcm16(pcm))
        assertEquals(3, samples.size)
        assertEquals(0f, samples[0], 0f)
        assertEquals(0.5f, samples[1], 1e-6f)
        assertEquals(-1f, samples[2], 0f)
        assertEquals(3, pcm16ToFloat(pcm).size) // headerless input is read as raw PCM
    }

    @Test fun percentilesUseNearestRank() {
        val values = (1L..20L).toList()
        assertEquals(10L, LabSummary.percentile(values, 50.0))
        assertEquals(19L, LabSummary.percentile(values, 95.0))
        assertEquals(0L, LabSummary.percentile(emptyList(), 95.0))
        assertEquals(7L, LabSummary.percentile(listOf(7L), 95.0))
    }

    @Test fun summaryPoolsWordsAndSeparatesFailures() {
        val rows = listOf(
            result(1, errors = 1, words = 4, latency = 400, pass = 1),
            result(2, errors = 0, words = 6, latency = 600, pass = 1),
            result(1, errors = 0, words = 4, latency = 300, pass = 2),
            result(3, errors = 0, words = 0, latency = 0, pass = 1, error = "timeout"),
        )
        val summary = LabSummary.of(rows).single()
        assertEquals(2, summary.utterances)
        assertEquals(1, summary.failures)
        assertEquals(WordErrorRate.Score(0, 10), summary.score) // the latest pass of each prompt counts
        assertEquals(2, summary.passes)
        assertEquals(600L, summary.firstPassP95)
        assertEquals(300L, summary.lastPassP95)
    }

    @Test fun storeRoundTripsRecordingsResultsAndExport() {
        val dir = Files.createTempDirectory("speechlab").toFile()
        try {
            val store = SpeechLabStore(dir)
            val prompt = SpeechLabPrompts.all.first()
            assertNull(store.recording(prompt))
            store.save(prompt, wavPcm16(ByteArray(16_000)), extraNs = false, note = "")
            assertEquals(500L, store.recording(prompt)!!.durationMs)
            assertEquals(false, store.recording(prompt)!!.extraNoiseSuppression)
            store.append(result(prompt.id, errors = 0, words = 1, latency = 120, pass = 1, text = "Yes, \"quoted\""))
            assertEquals(1, SpeechLabStore(dir).results().size) // survives a new instance (app restart)
            val zip = store.export(java.io.File(dir, "out"), "summary")
            ZipFile(zip).use { z ->
                val names = z.entries().toList().map { it.name }
                assertTrue(names.containsAll(listOf("recordings/p01.wav", "recordings/p01.json", "results.csv", "summary.txt")))
                val csv = z.getInputStream(z.getEntry("results.csv")).reader().readText()
                assertTrue(csv.lines()[1].startsWith("p01,parakeet,run-1,1,0,1,0.0000,120,"))
                assertTrue(csv.contains("\"Yes, \"\"quoted\"\"\""))
            }
            store.delete(prompt)
            assertNull(store.recording(prompt))
        } finally { dir.deleteRecursively() }
    }

    @Test fun promptKeysAreStableAndUnique() {
        val prompts = SpeechLabPrompts.all
        assertEquals(40, prompts.size)
        assertEquals("p01", prompts.first().key)
        assertEquals(prompts.size, prompts.map { it.key }.toSet().size)
    }

    private fun result(prompt: Int, errors: Int, words: Int, latency: Long, pass: Int, error: String = "", text: String = "x") =
        LabResult(prompt, "parakeet", "run-1", pass, text, errors, words, latency, 2_000, 10.0, 20.0, 30.0, 0, error)
}
