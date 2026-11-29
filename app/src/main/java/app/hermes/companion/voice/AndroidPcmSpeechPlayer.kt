package app.hermes.companion.voice

import android.media.AudioFormat
import android.media.AudioTrack
import app.hermes.companion.data.remote.SpeechPcmFormat
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

interface PcmSpeechPlayer {
    /** onStart runs on the playback worker when the first samples reach Android. */
    suspend fun begin(format: SpeechPcmFormat, onStart: () -> Unit = {})
    suspend fun enqueue(bytes: ByteArray)
    suspend fun finishAndDrain()
    fun stop()
    fun setVolume(volume: Float) = Unit
}

internal interface PcmAudioSink {
    fun play()
    fun write(bytes: ByteArray, offset: Int, length: Int): Int
    fun playedFrames(): Long
    fun release()
    fun setVolume(volume: Float) = Unit
    /** Times the hardware ran out of audio since playback began. */
    fun underruns(): Int = 0
}

/** What one reply's playback looked like, for the call log. Numbers only. */
internal data class PcmPlaybackReport(val underruns: Int, val prebufferMs: Long, val gapsMs: List<Long>)

/**
 * One writer, 100 × 20ms slots. Cancellation clears both queued PCM and the hardware buffer. Playback starts once about
 * 200 ms of audio is queued (or the reply ends, or 250 ms have passed) so a jittery link does not start and stall.
 */
internal class AndroidPcmSpeechPlayer(
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val onReport: (PcmPlaybackReport) -> Unit = {},
    private val sinkFactory: (SpeechPcmFormat) -> PcmAudioSink = { AudioTrackSink(it) },
) : PcmSpeechPlayer {
    companion object {
        const val PREBUFFER_MS = 200
        const val PREBUFFER_MAX_WAIT_MS = 250L
        const val BUFFER_MS = 300

        /** Read-aloud plays as media, not as a call, so it never asks Android for a call route. */
        fun forReadAloud(scope: CoroutineScope) = AndroidPcmSpeechPlayer(scope,
            sinkFactory = { AudioTrackSink(it, VoiceAudioSession.mediaAttributes) })
    }
    private val generation = AtomicLong()
    private val current = AtomicReference<Playback?>()
    @Volatile private var volume = 1f

    override fun setVolume(volume: Float) {
        this.volume = volume
        current.get()?.let { runCatching { it.sink.setVolume(volume) } }
    }

    override suspend fun begin(format: SpeechPcmFormat, onStart: () -> Unit) {
        stop()
        val epoch = generation.get()
        var created: PcmAudioSink? = null
        val sink = try {
            withContext(dispatcher) { sinkFactory(format).also { created = it } }
        } catch (error: Throwable) { created?.release(); throw error }
        if (generation.get() != epoch) { sink.release(); throw CancellationException("Playback canceled") }
        val playback = Playback(format, sink)
        current.set(playback)
        val worker = scope.launch(dispatcher, start = CoroutineStart.LAZY) {
            try {
                runCatching { sink.setVolume(volume) }
                val prebufferFrames = format.sampleRate.toLong() * PREBUFFER_MS / 1000
                var written = 0L // frames handed to the sink
                var playing = false
                var lastHead = 0L
                var played = 0L
                val gaps = mutableListOf<Long>()
                var firstChunkAt = 0L
                var prebufferMs = 0L
                fun advancePlayed() {
                    val head = sink.playedFrames()
                    played += (head - lastHead) and 0xffff_ffffL
                    lastHead = head
                }
                fun startPlayback() {
                    if (playing) return
                    sink.play(); playing = true
                    prebufferMs = if (firstChunkAt == 0L) 0 else clockMs() - firstChunkAt
                    onStart()
                }
                var waitedMs = 0L
                while (true) {
                    var result = playback.queue.tryReceive()
                    if (result.isFailure && !result.isClosed) {
                        if (!playing && written > 0) {
                            if (waitedMs < PREBUFFER_MAX_WAIT_MS) { delay(5); waitedMs += 5; continue }
                            startPlayback()
                        }
                        // The queue ran dry. Audio already buffered keeps playing, so only the rest of the wait is silence.
                        advancePlayed()
                        val bufferedMs = (written - played).coerceAtLeast(0) * 1000 / format.sampleRate
                        val waitStart = clockMs()
                        result = playback.queue.receiveCatching()
                        val silence = clockMs() - waitStart - bufferedMs
                        if (playing && silence > 0 && result.isSuccess) gaps += silence
                    }
                    val chunk = result.getOrNull() ?: break
                    try {
                        var offset = 0
                        while (offset < chunk.size) {
                            ensureActive()
                            val count = sink.write(chunk, offset, chunk.size - offset)
                            check(count > 0 && count <= chunk.size - offset && count % 2 == 0) { "PCM playback write failed" }
                            offset += count
                            if (written == 0L) firstChunkAt = clockMs()
                            written += count / 2
                        }
                        if (!playing && written >= prebufferFrames) startPlayback()
                    } finally { chunk.fill(0) }
                }
                startPlayback() // a reply shorter than the prebuffer
                // end-of-network is not end-of-speech: wait for Android's playback head.
                advancePlayed()
                val budget = ((written - played).coerceAtLeast(0) * 1000 / format.sampleRate) + 10_000
                withTimeout(budget) {
                    while (played < written) {
                        delay(10)
                        advancePlayed()
                    }
                }
                runCatching { onReport(PcmPlaybackReport(sink.underruns(), prebufferMs, gaps)) }
                playback.release()
                playback.done.complete(Unit)
            } catch (error: Throwable) {
                playback.release()
                playback.done.completeExceptionally(error)
            } finally { playback.queue.cancel(); playback.release() }
        }
        playback.worker = worker
        worker.invokeOnCompletion { error ->
            if (!playback.done.isCompleted) {
                playback.queue.cancel(); playback.release()
                playback.done.completeExceptionally(error ?: CancellationException("Playback ended"))
            }
        }
        if (generation.get() != epoch || current.get() !== playback) {
            current.compareAndSet(playback, null)
            playback.cancel()
            throw CancellationException("Playback canceled")
        }
        worker.start()
    }

    override suspend fun enqueue(bytes: ByteArray) {
        require(bytes.isNotEmpty() && bytes.size % 2 == 0)
        val playback = current.get() ?: error("PCM playback has not started")
        val slice = playback.format.sampleRate / 50 * 2
        var offset = 0
        while (offset < bytes.size) {
            currentCoroutineContext().ensureActive()
            check(current.get() === playback) { "PCM playback changed" }
            val end = minOf(bytes.size, offset + slice)
            val chunk = bytes.copyOfRange(offset, end)
            try { playback.queue.send(chunk) } catch (error: Throwable) {
                chunk.fill(0)
                currentCoroutineContext().ensureActive()
                playback.done.await() // Surface an audio-worker failure rather than mistaking it for user cancellation.
                throw error
            }
            offset = end
        }
    }

    override suspend fun finishAndDrain() {
        val playback = current.get() ?: error("PCM playback has not started")
        playback.queue.close()
        playback.done.await()
        current.compareAndSet(playback, null)
    }

    override fun stop() {
        generation.incrementAndGet()
        current.getAndSet(null)?.cancel()
    }

    private class Playback(val format: SpeechPcmFormat, val sink: PcmAudioSink) {
        val queue = Channel<ByteArray>(100, onUndeliveredElement = { it.fill(0) })
        val done = CompletableDeferred<Unit>()
        private val released = AtomicBoolean()
        var worker: Job? = null
        fun release() { if (released.compareAndSet(false, true)) sink.release() }
        fun cancel() {
            queue.cancel(); worker?.cancel(); release()
            done.cancel()
        }
    }

    private class AudioTrackSink(format: SpeechPcmFormat, attributes: android.media.AudioAttributes = VoiceAudioSession.attributes) : PcmAudioSink {
        private val track: AudioTrack
        init {
            val minimum = AudioTrack.getMinBufferSize(format.sampleRate, AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT)
            check(minimum > 0) { "PCM format unavailable on this device" }
            track = AudioTrack.Builder().setAudioAttributes(attributes)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(format.sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(maxOf(minimum, (format.bytesPerSecond.toLong() * BUFFER_MS / 1000).toInt())).build()
            if (track.state != AudioTrack.STATE_INITIALIZED) { track.release(); error("PCM playback initialization failed") }
            // The worker decides when to start (after the prebuffer), and a reply shorter than Android's default
            // buffer-fill threshold still has to drain: API 31+ lets a single frame start playback.
            track.setStartThresholdInFrames(1)
        }
        override fun play() = track.play()
        override fun write(bytes: ByteArray, offset: Int, length: Int) =
            track.write(bytes, offset, length, AudioTrack.WRITE_BLOCKING)
        override fun playedFrames() = track.playbackHeadPosition.toLong() and 0xffff_ffffL
        override fun setVolume(volume: Float) { track.setVolume(volume) }
        override fun underruns() = track.underrunCount
        override fun release() {
            runCatching { track.pause() }; runCatching { track.flush() }; track.release()
        }
    }
}
