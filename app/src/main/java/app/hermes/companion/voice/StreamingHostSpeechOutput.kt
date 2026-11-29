package app.hermes.companion.voice

import app.hermes.companion.data.remote.DashboardException
import app.hermes.companion.data.remote.NativeSpeechStream
import app.hermes.companion.data.remote.SpeechStreamEvent
import app.hermes.companion.model.SynthesizedSpeech
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

/** Host backend only. Fallback needs an explicit compatibility signal before any received PCM. */
class StreamingHostSpeechOutput(
    private val scope: CoroutineScope,
    private val transport: StreamingSpeechTransport,
    private val pcm: PcmSpeechPlayer,
    private val fallbackPlayer: SpeechPlayer,
    private val callbacks: SpeechCallbacks,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val openTimeoutMs: Long = 15_000,
    private val firstAudioTimeoutMs: Long = 60_000,
    private val finishIdleTimeoutMs: Long = 20_000,
    private val onFailureCode: (String) -> Unit = {},
) : SpeechOutput {
    private val generation = AtomicLong()
    private val text = StreamingSpeechText()
    private val updates = Channel<Unit>(Channel.CONFLATED)
    private var finishedText = CompletableDeferred<Unit>()
    private var finishing = false
    private var closed = false
    private var job: Job? = null
    private var stream: NativeSpeechStream? = null

    override fun feedToken(delta: String) {
        if (closed || finishing) return
        try { text.append(delta) } catch (_: IllegalArgumentException) {
            stop(); callbacks.onError("Reply is too long to read aloud"); return
        }
        ensureJob()
        updates.trySend(Unit)
    }

    override fun reconcileFinal(text: String) {
        if (closed) return
        try {
            // A final that revises already-sent speech (tool segments, stripped markup) keeps the
            // streamed text. Cutting off audio that is still playing loses the end of the answer.
            if (!this.text.reconcile(text)) return
        } catch (_: IllegalArgumentException) { stop(); callbacks.onError("Reply is too long to read aloud"); return }
        updates.trySend(Unit)
    }

    override fun finishFeed() {
        if (closed || finishing) return
        finishing = true
        finishedText.complete(Unit)
        ensureJob()
        updates.trySend(Unit)
    }

    private fun ensureJob() {
        if (job != null) return
        val epoch = generation.get()
        val next = scope.launch(dispatcher, start = CoroutineStart.LAZY) {
            var opened: NativeSpeechStream? = null
            var audioCommitted = false
            try {
                if (finishing && text.allText().isBlank()) {
                    if (generation.get() == epoch) { job = null; callbacks.onCompleted() }
                    return@launch
                }
                opened = withTimeout(openTimeoutMs) { transport.openSpeechStream() }
                if (generation.get() != epoch) return@launch
                stream = opened
                converse(opened, epoch) { audioCommitted = true }
                if (generation.get() == epoch) { job = null; callbacks.onCompleted() }
            } catch (error: CancellationException) {
                if (error is TimeoutCancellationException && generation.get() == epoch) {
                    job = null; pcm.stop()
                    if (audioCommitted) callbacks.onError(VOICE_CUT_OUT)
                    else callbacks.onHostUnavailable(hostSpeechProblem(error))
                } else throw error
            } catch (error: Exception) {
                if (generation.get() == epoch) {
                    val location = error.stackTrace.firstOrNull { it.className.startsWith("app.hermes.companion.voice.") }
                    val code = (error as? DashboardException)?.code ?: error.javaClass.simpleName +
                        (location?.let { "@${it.fileName}:${it.lineNumber}" } ?: "")
                    runCatching { onFailureCode(code) }
                    job = null; pcm.stop()
                    when {
                        audioCommitted -> callbacks.onError(VOICE_CUT_OUT)
                        error is HostUnavailable -> callbacks.onHostUnavailable(error.problem)
                        error is DashboardException || error is java.io.IOException ->
                            callbacks.onHostUnavailable(hostSpeechProblem(error))
                        else -> callbacks.onError(VOICE_FAILED)
                    }
                }
            } finally {
                opened?.stop()
                if (generation.get() == epoch) { stream = null; pcm.stop()}
            }
        }
        job = next
        next.start()
    }

    private class HostUnavailable(val problem: String) : RuntimeException(problem)

    private suspend fun converse(socket: NativeSpeechStream, epoch: Long,
        commitAudio: () -> Unit) = coroutineScope {
        var receivedPcm = false
        var formatStarted = false
        var finishSent = false
        var ended = false
        var fallback = false
        var handlingFrame = false
        val ready = CompletableDeferred<Unit>()
        var firstAudio: Job? = null
        var idleTimer: Job? = null
        fun resetIdleTimer() {
            if (!finishSent || handlingFrame) return
            idleTimer?.cancel()
            idleTimer = launch { delay(finishIdleTimeoutMs); throw DashboardException("speech_stream_idle", "Host speech stream timed out") }
        }
        val sender = launch {
            try { withTimeout(openTimeoutMs) { ready.await() } }
            catch (_: TimeoutCancellationException) {
                throw DashboardException("speech_stream_handshake", "Host speech stream did not open")
            }
            for (signal in updates) {
                if (generation.get() != epoch || fallback) break
                val batch = text.next(finishing)
                if (batch != null) {
                    if (batch.text.isNotBlank()) {
                        if (!socket.sendText(batch.text + " ")) return@launch // Events carry the authoritative terminal outcome.
                        if (firstAudio == null && !receivedPcm) firstAudio = launch {
                            delay(firstAudioTimeoutMs)
                            throw DashboardException("speech_stream_first_audio", "Host speech did not start")
                        }
                    }
                    text.commit(batch)
                }
                if (finishing) {
                    if (!socket.finish()) return@launch
                    finishSent = true
                    resetIdleTimer()
                    break
                }
            }
        }
        try {
            socket.events.collect { event ->
                currentCoroutineContext().ensureActive()
                if (generation.get() != epoch) throw CancellationException("Speech changed")
                handlingFrame = true
                idleTimer?.cancel()
                when (event) {
                    SpeechStreamEvent.Ready -> {
                        check(!ready.isCompleted); ready.complete(Unit)
                    }
                    is SpeechStreamEvent.Start -> {
                        check(ready.isCompleted && !formatStarted)
                        pcm.begin(event.format) {
                            scope.launch(dispatcher) { if (generation.get() == epoch) callbacks.onStart() }
                        }
                        formatStarted = true
                    }
                    is SpeechStreamEvent.Pcm -> {
                        try {
                            check(formatStarted && !ended && !fallback)
                            receivedPcm = true
                            commitAudio() // Receiving, rather than playing, commits the no-replay boundary.
                            firstAudio?.cancel()
                            pcm.enqueue(event.bytes)
                        } finally { event.bytes.fill(0) }
                    }
                    SpeechStreamEvent.End -> {
                        check(finishSent && formatStarted && !ended && !fallback)
                        ended = true; sender.cancel(); firstAudio?.cancel(); idleTimer?.cancel()
                        pcm.finishAndDrain()
                    }
                    SpeechStreamEvent.Fallback, SpeechStreamEvent.Unsupported -> {
                        check(!receivedPcm && !ended && !fallback)
                        fallback = true; sender.cancel(); firstAudio?.cancel(); idleTimer?.cancel()
                        pcm.stop()
                        playFallback(epoch, commitAudio)
                        ended = true
                    }
                    is SpeechStreamEvent.Failed -> throw event.error
                }
                handlingFrame = false
                if (!ended && !fallback) resetIdleTimer()
            }
            if (!ended) throw DashboardException("speech_stream_closed", "Host speech stream ended without a terminal response")
        } finally { sender.cancel(); firstAudio?.cancel(); idleTimer?.cancel() }
    }

    /**
     * The stream said it cannot speak, so the same text goes through one-shot synthesis a sentence at a time. The first
     * sentence doubles as the probe: if the host cannot synthesize it the reply moves to the phone voice at once instead
     * of waiting for the whole answer. The next sentence is synthesized while the current one plays; a prefetch that fails is only reported once the
     * sentence being played has finished (a supervisor scope keeps the failure from cancelling playback).
     */
    private suspend fun playFallback(epoch: Long, commitAudio: () -> Unit) = supervisorScope {
        text.rewind()
        val queue = ArrayDeque<String>()
        var started = false
        suspend fun fill(wait: Boolean): Boolean {
            while (queue.isEmpty()) {
                if (generation.get() != epoch) throw CancellationException("Speech changed")
                val batch = text.next(finishing)
                if (batch != null) {
                    text.commit(batch)
                    if (batch.text.isNotBlank()) queue += speechChunks(batch.text)
                } else if (finishing || !wait) return false
                else updates.receive()
            }
            return true
        }
        var inflight: Deferred<SynthesizedSpeech>? = null
        fun synthesizeNext() {
            val chunk = queue.removeFirstOrNull() ?: return
            inflight = async { withTimeout(60_000) { transport.synthesize(chunk) } }
        }
        try {
            if (!fill(wait = true)) return@supervisorScope
            synthesizeNext()
            while (true) {
                val audio = try { inflight!!.await() } catch (e: CancellationException) { throw e } catch (e: Exception) {
                    throw if (started) e else HostUnavailable(hostSpeechProblem(e))
                }
                inflight = null
                fill(wait = false)
                synthesizeNext()
                try {
                    if (generation.get() != epoch) return@supervisorScope
                    commitAudio()
                    withTimeout(180_000) { suspendCancellableCoroutine<Unit> { continuation ->
                        fallbackPlayer.play(audio, {
                            if (!started && generation.get() == epoch) { started = true; callbacks.onStart() }
                        }, { if (continuation.isActive) continuation.resumeWith(Result.success(Unit)) },
                            { if (continuation.isActive) continuation.resumeWith(Result.failure(IllegalStateException("playback failed"))) })
                    } }
                } finally { audio.bytes.fill(0) }
                if (inflight == null && !fill(wait = true)) break
                if (inflight == null) synthesizeNext()
            }
        } finally { inflight?.cancel(); fallbackPlayer.stop() }
    }

    override fun stop() {
        generation.incrementAndGet()
        job?.cancel(); job = null
        stream?.stop(); stream = null
        pcm.stop(); pcm.setVolume(1f)
        finishing = false
        finishedText.cancel(); finishedText = CompletableDeferred()
        text.clear()
    }

    override fun shutdown() { closed = true; stop(); updates.close() }

    override fun duck(enabled: Boolean) { pcm.setVolume(if (enabled) DUCKED_VOLUME else 1f) }

    private companion object { const val DUCKED_VOLUME = 0.2f }
}
