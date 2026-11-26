package app.hermes.companion.voice

import app.hermes.companion.domain.VoiceTextFilter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

/** Keeps recognition and routing on Hermes while giving each reply one offline playback attempt. */
internal const val OFFLINE_REPLY_NOTICE = "Using Android voice for this reply."

internal class HostReplySpeechOutput(
    private val scope: CoroutineScope,
    private val host: (SpeechCallbacks) -> SpeechOutput,
    private val offline: (SpeechCallbacks) -> SpeechOutput,
    private val callbacks: SpeechCallbacks,
    private val onOfflineStart: (String) -> Unit,
) : SpeechOutput {
    private var serial = 0L
    private var reply: Reply? = null
    private var closed = false
    private var ducked = false

    private class Reply {
        val text = StringBuilder()
        var final = false
        var finished = false
        var hostStarted = false
        var hostProblem: String? = null
        var host: SpeechOutput? = null
        var offline: SpeechOutput? = null
        var watchdog: Job? = null
    }

    private fun current(): Reply {
        reply?.let { return it }
        val turn = Reply()
        val epoch = ++serial
        reply = turn
        turn.host = host(SpeechCallbacks(
            { if (epoch == serial && turn.hostProblem == null) { turn.hostStarted = true; callbacks.onStart() } },
            { if (epoch == serial && turn.hostProblem == null) complete() },
            { if (epoch == serial && turn.hostProblem == null) fail(it) },
            { problem -> if (epoch == serial && turn.hostProblem == null) {
                if (turn.hostStarted) fail(problem)
                else {
                    turn.hostProblem = problem
                    turn.host?.shutdown(); turn.host = null
                    if (turn.finished) startOffline(turn, epoch, problem)
                }
            } },
        ))
        turn.host?.duck(ducked)
        return turn
    }

    override fun feedToken(delta: String) {
        if (closed) return
        val turn = current()
        if (turn.finished || turn.final) return
        if (delta.length > MAX_TEXT - turn.text.length) return fail("Reply is too long to read aloud")
        turn.text.append(delta)
        turn.host?.feedToken(delta)
    }

    override fun reconcileFinal(text: String) {
        if (closed) return
        val turn = current()
        if (turn.finished) return
        if (text.length > MAX_TEXT) return fail("Reply is too long to read aloud")
        if (text.isNotBlank()) {
            turn.text.clear(); turn.text.append(text); turn.final = true
        }
        turn.host?.reconcileFinal(text)
    }

    override fun finishFeed() {
        if (closed) return
        val turn = current()
        if (turn.finished) return
        turn.finished = true
        val problem = turn.hostProblem
        if (problem != null) startOffline(turn, serial, problem)
        else turn.host?.finishFeed()
    }

    private fun startOffline(turn: Reply, epoch: Long, problem: String) {
        val text = VoiceTextFilter.cleanForSpeech(turn.text.toString())
        if (text.isBlank()) return complete()
        val unavailable = "$problem. Android voice is unavailable"
        // Android TTS can dispatch callbacks from Binder or synchronously while holding its lock.
        fun post(action: () -> Unit) {
            scope.launch { yield(); if (epoch == serial) action() }
        }
        try {
            turn.watchdog = scope.launch { delay(15_000); if (epoch == serial) fail(unavailable) }
            turn.offline = offline(SpeechCallbacks(
                { post {
                    if (turn.watchdog != null) {
                        turn.watchdog?.cancel(); turn.watchdog = null
                        onOfflineStart(text)
                    }
                    callbacks.onStart()
                } },
                { post { complete() } },
                { post { fail(unavailable) } },
            )).also { engine ->
                engine.duck(ducked)
                engine.feedToken(text)
                engine.finishFeed()
            }
        } catch (_: Exception) { fail(unavailable) }
    }

    private fun complete() { reset(); callbacks.onCompleted() }
    private fun fail(message: String) { reset(); callbacks.onError(message) }

    private fun reset() {
        serial++
        val turn = reply
        reply = null
        turn?.watchdog?.cancel()
        turn?.host?.shutdown()
        turn?.offline?.shutdown()
        turn?.text?.clear()
        ducked = false
    }

    override fun stop() = reset()
    override fun shutdown() { closed = true; reset() }
    override fun duck(enabled: Boolean) {
        ducked = enabled
        reply?.host?.duck(enabled)
        reply?.offline?.duck(enabled)
    }

    private companion object { const val MAX_TEXT = 64_000 }
}
