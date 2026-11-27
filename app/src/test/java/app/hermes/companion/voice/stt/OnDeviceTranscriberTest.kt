package app.hermes.companion.voice.stt

import app.hermes.companion.voice.wavPcm16
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class OnDeviceTranscriberTest {
    /** Records what the decode thread does, in order, and can hold a decode open. */
    private class FakeRecognizer(var gate: CountDownLatch? = null, val text: String = "hello") : RecognizerPort {
        val events = CopyOnWriteArrayList<String>()
        val decodes = AtomicInteger()
        val threads = CopyOnWriteArrayList<String>()
        @Volatile var released = false
        @Volatile var decodeAfterRelease = false
        val started = CountDownLatch(1)
        override fun decode(samples: FloatArray): String {
            if (released) decodeAfterRelease = true
            threads += Thread.currentThread().name
            events += "decode-start"
            decodes.incrementAndGet()
            started.countDown()
            gate?.await(10, TimeUnit.SECONDS)
            events += "decode-end"
            return text
        }
        override fun release() { events += "release"; released = true }
    }

    /** Half a second of 16 kHz PCM16 silence: long enough to be decoded. */
    private fun clip(ms: Int = 500) = wavPcm16(ByteArray(ms * 32))
    private fun transcriber(r: FakeRecognizer) = OnDeviceTranscriber(r, Executors.newSingleThreadExecutor { x -> Thread(x, "stt") })

    @Test fun decodesRunOnTheDedicatedThreadNeverTheCallersOrTheIoPool() = runBlocking<Unit> {
        val r = FakeRecognizer()
        val t = transcriber(r)
        assertEquals("hello", t.transcribe(clip()))
        // Coroutine debugging appends " @coroutine#N" to the name in tests; the thread itself is the dedicated one.
        assertEquals(listOf("stt"), r.threads.map { it.substringBefore(" @coroutine") })
        t.close()
    }

    @Test fun closingDuringADecodeWaitsForItAndThenReleases() = runBlocking<Unit> {
        val gate = CountDownLatch(1)
        val r = FakeRecognizer(gate)
        val t = transcriber(r)
        val result = async(Dispatchers.Default) { t.transcribe(clip()) }
        assertTrue(r.started.await(5, TimeUnit.SECONDS))
        t.close() // the decode is still running on the native recogniser
        Thread.sleep(150)
        assertFalse("the recogniser must not be freed under a running decode", r.released)
        gate.countDown()
        assertEquals("hello", withTimeout(5000) { result.await() })
        withTimeout(5000) { while (!r.released) kotlinx.coroutines.delay(10) }
        assertEquals(listOf("decode-start", "decode-end", "release"), r.events.toList())
    }

    @Test fun transcribingAfterCloseFailsAndNeverTouchesTheRecogniser() = runBlocking<Unit> {
        val r = FakeRecognizer()
        val t = transcriber(r)
        t.close()
        try { t.transcribe(clip()); fail("expected a closed error") } catch (e: IllegalStateException) { /* expected */ }
        assertEquals(0, r.decodes.get())
        t.close() // closing twice is harmless
        // The release runs on the decode thread, so wait for it instead of asserting straight after close().
        val until = System.currentTimeMillis() + 5000
        while (!r.released && System.currentTimeMillis() < until) Thread.sleep(5)
        assertEquals(listOf("release"), r.events.filter { it == "release" })
    }

    @Test fun aCloseThatSlipsInBetweenTheCheckAndTheQueueNeverDecodesOnAFreedRecogniser() = runBlocking<Unit> {
        val r = FakeRecognizer()
        val t = transcriber(r)
        // The race the reviewer described: the closed check has passed, then close() runs and the release goes through.
        t.beforeDispatch = { t.close(); val until = System.currentTimeMillis() + 5000; while (!r.released && System.currentTimeMillis() < until) Thread.sleep(5) }
        try { t.transcribe(clip()); fail("a decode after the release must not succeed") }
        catch (e: IllegalStateException) { /* the guard on the decode thread */ }
        catch (e: CancellationException) { /* the executor was already shut down */ }
        assertFalse("decode ran after release", r.decodeAfterRelease)
        assertEquals(0, r.decodes.get())
    }

    @Test fun aClipUnderThreeHundredMillisecondsIsEmptyAndNeverDecoded() = runBlocking<Unit> {
        val r = FakeRecognizer()
        val t = transcriber(r)
        assertEquals("", t.transcribe(clip(ms = 200)))
        assertEquals("", t.transcribe(ByteArray(0)))
        assertEquals(0, r.decodes.get())
        assertEquals("hello", t.transcribe(clip(ms = 300)))
        assertEquals(1, r.decodes.get())
        t.close()
    }

    // ---- open: load, warm-up and cancellation ------------------------------------------------------------------

    private val spec get() = SpeechModels.parakeet

    @Test fun openWarmsTheRecogniserOnceAndHandsBackALiveTranscriber() = runBlocking<Unit> {
        val r = FakeRecognizer()
        val t = OnDeviceTranscriber.open(spec, File("."), factory = { _, _, _ -> r })
        assertEquals("the warm-up decode", 1, r.decodes.get())
        assertEquals("hello", t.transcribe(clip()))
        t.close()
        withTimeout(5000) { while (!r.released) kotlinx.coroutines.delay(10) }
    }

    @Test fun aWarmUpThatThrowsReleasesTheRecogniserAndPropagates() = runBlocking<Unit> {
        val r = object : RecognizerPort {
            @Volatile var released = false
            override fun decode(samples: FloatArray): String = throw IllegalStateException("warm-up failed")
            override fun release() { released = true }
        }
        try { OnDeviceTranscriber.open(spec, File("."), factory = { _, _, _ -> r }); fail("expected the warm-up failure") }
        catch (e: IllegalStateException) { assertEquals("warm-up failed", e.message) }
        assertTrue("a recogniser whose warm-up failed must be released", r.released)
    }

    @Test fun aLoadThatFailsOnAMissingNativeLibraryPropagatesAsALinkageError() = runBlocking<Unit> {
        try { OnDeviceTranscriber.open(spec, File("."), factory = { _, _, _ -> throw UnsatisfiedLinkError("libsherpa-onnx-jni.so") }); fail("expected a link error") }
        catch (e: LinkageError) { /* reaches the caller, which turns it into words */ }
    }

    @Test fun cancellingWhileTheModelLoadsReleasesWhatFinishesLoadingAfterwards() = runBlocking<Unit> {
        val loading = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val r = FakeRecognizer()
        val job = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            OnDeviceTranscriber.open(spec, File("."), factory = { _, _, _ -> loading.countDown(); finish.await(10, TimeUnit.SECONDS); r })
        }
        assertTrue(loading.await(5, TimeUnit.SECONDS))
        job.cancelAndJoin() // the caller gives up while the native load is still running
        finish.countDown()
        withTimeout(5000) { while (!r.released) kotlinx.coroutines.delay(10) }
        assertTrue("a model that finished loading after the caller left must be freed", r.released)
        assertEquals("not warmed or used", 0, r.decodes.get())
    }
}
