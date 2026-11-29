package app.hermes.companion.voice

import app.hermes.companion.data.remote.SpeechPcmFormat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AndroidPcmSpeechPlayerTest {
    @Test fun drainWaitsForThePlaybackHeadAndHandlesPartialWrites() = runTest {
        val sink = Sink()
        val player = AndroidPcmSpeechPlayer(this, StandardTestDispatcher(testScheduler)) { sink }
        var starts = 0
        try {
            player.begin(SpeechPcmFormat(24_000)) { starts++ }
            player.enqueue(ByteArray(960) { 1 }); runCurrent()
            assertEquals(960, sink.written)
            assertEquals("still prebuffering", 0, starts)
            advanceTimeBy(260); runCurrent()
            assertEquals(1, starts)
            val done = async { player.finishAndDrain() }; runCurrent()
            assertFalse(done.isCompleted)
            sink.head = 480; advanceTimeBy(20); runCurrent()
            done.await(); assertEquals(1, sink.releases)
        } finally { player.stop() }
    }

    @Test fun aStalledPlaybackHeadTimesOutAndReleasesTheSink() = runTest {
        val sink = Sink()
        val player = AndroidPcmSpeechPlayer(this, StandardTestDispatcher(testScheduler)) { sink }
        player.begin(SpeechPcmFormat(24_000)); player.enqueue(ByteArray(960)); runCurrent()
        val done = async { runCatching { player.finishAndDrain() }.exceptionOrNull() }
        advanceTimeBy(10_100); runCurrent()
        assertTrue(done.await() is TimeoutCancellationException)
        assertEquals(1, sink.releases); player.stop()
    }

    @Test fun aFailedWriteSurfacesAnErrorAndWipesTheWrittenChunk() = runTest {
        val sink = Sink().apply { fail = true }
        val player = AndroidPcmSpeechPlayer(this, StandardTestDispatcher(testScheduler)) { sink }
        player.begin(SpeechPcmFormat(24_000)); player.enqueue(ByteArray(960) { 7 }); runCurrent()
        val error = runCatching { player.finishAndDrain() }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        assertTrue(sink.buffers.single().all { it == 0.toByte() })
        assertEquals(1, sink.releases); player.stop()
    }

    @Test fun cancellingTheOwnerBeforeTheWorkerStartsStillReleasesAllocatedAudio() = runTest {
        val owner = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val sink = Sink()
        val player = AndroidPcmSpeechPlayer(owner, StandardTestDispatcher(testScheduler)) { sink }
        player.begin(SpeechPcmFormat(24_000)); owner.cancel(); runCurrent()
        assertEquals(1, sink.releases)
        player.stop(); assertEquals(1, sink.releases)
    }

    @Test fun queueBackpressureBoundsAFastProducerAndStopUnblocksTheWriter() = runBlocking {
        val writeStarted = CountDownLatch(1)
        val unblocked = CountDownLatch(1)
        val releases = AtomicInteger()
        val sink = object : PcmAudioSink {
            override fun play() = Unit
            override fun write(bytes: ByteArray, offset: Int, length: Int): Int {
                writeStarted.countDown()
                check(unblocked.await(5, TimeUnit.SECONDS))
                return length
            }
            override fun playedFrames() = 0L
            override fun release() { releases.incrementAndGet(); unblocked.countDown() }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val player = AndroidPcmSpeechPlayer(scope, sinkFactory = { sink })
        try {
            player.begin(SpeechPcmFormat(24_000))
            val producer = async(Dispatchers.Default) { runCatching { player.enqueue(ByteArray(24_000 * 2 * 4)) } }
            assertTrue(writeStarted.await(2, TimeUnit.SECONDS))
            delay(50)
            assertFalse("Four seconds must not fit in a two-second queue", producer.isCompleted)
            player.stop()
            withTimeout(2_000) { producer.await() }
            assertEquals(1, releases.get())
        } finally { player.stop(); scope.cancel(); unblocked.countDown() }
    }

    @Test fun playbackStartsOnceAboutTwoHundredMillisecondsAreQueued() = runTest {
        val sink = Sink()
        val player = AndroidPcmSpeechPlayer(this, StandardTestDispatcher(testScheduler)) { sink }
        var starts = 0
        try {
            player.begin(SpeechPcmFormat(24_000)) { starts++ }
            player.enqueue(ByteArray(9_600)); runCurrent() // 200 ms at 24 kHz
            assertEquals(1, sink.plays); assertEquals(1, starts)
        } finally { player.stop() }
    }

    @Test fun aSlowFirstChunkStartsPlaybackAfterTheShortPrebufferWaitInsteadOfStalling() = runTest {
        val sink = Sink()
        val player = AndroidPcmSpeechPlayer(this, StandardTestDispatcher(testScheduler)) { sink }
        try {
            player.begin(SpeechPcmFormat(24_000))
            player.enqueue(ByteArray(960)); runCurrent()
            assertEquals(0, sink.plays)
            advanceTimeBy(AndroidPcmSpeechPlayer.PREBUFFER_MAX_WAIT_MS + 10); runCurrent()
            assertEquals(1, sink.plays)
        } finally { player.stop() }
    }

    @Test fun aReplyShorterThanThePrebufferStartsWhenTheStreamEnds() = runTest {
        val sink = Sink()
        val player = AndroidPcmSpeechPlayer(this, StandardTestDispatcher(testScheduler)) { sink }
        try {
            player.begin(SpeechPcmFormat(24_000))
            player.enqueue(ByteArray(960)); runCurrent()
            val done = async { player.finishAndDrain() }; runCurrent()
            advanceTimeBy(10); runCurrent() // the worker notices the closed queue on its next 5 ms poll
            assertEquals(1, sink.plays)
            sink.head = 480; advanceTimeBy(20); runCurrent(); done.await()
        } finally { player.stop() }
    }

    @Test fun reportsUnderrunsAndOnlyTheSilenceThatBufferedAudioDidNotCover() = runTest {
        val sink = Sink().apply { underrunCount = 3 }
        var now = 0L
        var report: PcmPlaybackReport? = null
        val player = AndroidPcmSpeechPlayer(this, StandardTestDispatcher(testScheduler), clockMs = { now }, onReport = { report = it }) { sink }
        try {
            player.begin(SpeechPcmFormat(24_000))
            player.enqueue(ByteArray(9_600)); runCurrent() // 200 ms buffered, playback started at t=0
            now = 500 // the next sentence arrives 500 ms later: 200 ms were covered by buffered audio
            player.enqueue(ByteArray(960)); runCurrent()
            val done = async { player.finishAndDrain() }; runCurrent()
            sink.head = 5_280; advanceTimeBy(20); runCurrent(); done.await()
            assertEquals(listOf(300L), report!!.gapsMs)
            assertEquals(3, report!!.underruns)
            assertEquals(0L, report!!.prebufferMs)
        } finally { player.stop() }
    }

    @Test fun aGapFullyCoveredByBufferedAudioIsNotReported() = runTest {
        val sink = Sink()
        var now = 0L
        var report: PcmPlaybackReport? = null
        val player = AndroidPcmSpeechPlayer(this, StandardTestDispatcher(testScheduler), clockMs = { now }, onReport = { report = it }) { sink }
        try {
            player.begin(SpeechPcmFormat(24_000))
            player.enqueue(ByteArray(9_600)); runCurrent()
            now = 150 // less than the 200 ms already buffered
            player.enqueue(ByteArray(960)); runCurrent()
            val done = async { player.finishAndDrain() }; runCurrent()
            sink.head = 5_280; advanceTimeBy(20); runCurrent(); done.await()
            assertTrue(report!!.gapsMs.isEmpty())
        } finally { player.stop() }
    }

    private class Sink : PcmAudioSink {
        var written = 0; var head = 0L; var releases = 0; var fail = false; var plays = 0; var underrunCount = 0
        val buffers = mutableSetOf<ByteArray>()
        override fun underruns() = underrunCount
        override fun play() { plays++ }
        override fun write(bytes: ByteArray, offset: Int, length: Int): Int {
            buffers += bytes
            if (fail) return -1
            val count = minOf(length, 240); written += count; return count
        }
        override fun playedFrames() = head
        override fun release() { releases++ }
    }
}
