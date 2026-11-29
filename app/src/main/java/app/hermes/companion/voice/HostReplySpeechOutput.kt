package app.hermes.companion.voice

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

/** Shown while the phone's voice reads a reply because Hermes' own voice failed. */
internal const val OFFLINE_REPLY_NOTICE = "Hermes' voice is down, using your phone's."

/** Reported when neither voice can speak; the controller appends that it is in the chat. */
internal const val NO_VOICE_PROBLEM = "No voice is available"

/**
 * Keeps recognition and routing on Hermes while giving a failed host voice a way out. The first time the host voice
 * fails before any audio, the reply moves to the phone's offline voice at once, sentence by sentence as text arrives,
 * and every later reply in this call goes straight there. A new call tries the host again, and so does the next reply
 * if the phone has no voice to use.
 */
internal class HostReplySpeechOutput(
    private val scope: CoroutineScope,
    private val host: (SpeechCallbacks) -> SpeechOutput,
    private val offline: (SpeechCallbacks) -> SpeechOutput,
    private val callbacks: SpeechCallbacks,
    /** The phone voice began speaking a reply; receives everything handed to it so far. */
    private val onOfflineStart: (String) -> Unit,
    /** More text was handed to the phone voice after [onOfflineStart]. */
    private val onOfflineText: (String) -> Unit = {},
    /** Why the host voice failed. Technical, for logs only. */
    private val onHostProblem: (String) -> Unit = {},
) : SpeechOutput {
    private var serial = 0L
    private var reply: Reply? = null
    private var closed = false
    private var ducked = false
    private var phoneVoice = false
    /** Replies in a row whose host voice failed after audio began; a second one moves the next reply to the phone. */
    private var cutOuts = 0

    private class Reply {
        val speech = StreamingSpeechText()
        val spoken = StringBuilder()
        var final = false
        var finished = false
        var hostStarted = false
        var offlineStarted = false
        var offlineFinished = false
        var host: SpeechOutput? = null
        var offline: SpeechOutput? = null
        var watchdog: Job? = null
        var epoch = 0L
    }

    private fun current(): Reply {
        reply?.let { return it }
        val turn = Reply()
        val epoch = ++serial
        turn.epoch = epoch
        reply = turn
        if (phoneVoice) { startOffline(turn, epoch); return turn }
        fun live() = epoch == serial && turn.host != null
        turn.host = host(SpeechCallbacks(
            { if (live()) { turn.hostStarted = true; callbacks.onStart() } },
            { if (live()) { cutOuts = 0; complete() } },
            { if (live()) { if (it != TOO_LONG) cutOut(); fail(it) } },
            { problem -> if (live()) {
                onHostProblem(problem)
                if (turn.hostStarted) { cutOut(); fail(VOICE_CUT_OUT) }
                else {
                    phoneVoice = true
                    turn.host?.shutdown(); turn.host = null
                    startOffline(turn, epoch)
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
        try { turn.speech.append(delta) } catch (_: IllegalArgumentException) { return fail(TOO_LONG) }
        turn.host?.feedToken(delta)
        pump(turn)
    }

    override fun reconcileFinal(text: String) {
        if (closed) return
        val turn = current()
        if (turn.finished) return
        if (text.isNotBlank()) {
            try { if (turn.speech.reconcile(text)) turn.final = true } catch (_: IllegalArgumentException) { return fail(TOO_LONG) }
        }
        turn.host?.reconcileFinal(text)
        pump(turn)
    }

    override fun finishFeed() {
        if (closed) return
        val turn = current()
        if (turn.finished) return
        turn.finished = true
        if (turn.host != null) turn.host?.finishFeed() else pump(turn)
    }

    private fun startOffline(turn: Reply, epoch: Long) {
        // Android TTS can dispatch callbacks from Binder or synchronously while holding its lock.
        fun post(action: () -> Unit) {
            scope.launch { yield(); if (epoch == serial) action() }
        }
        try {
            turn.offline = offline(SpeechCallbacks(
                { post {
                    turn.watchdog?.cancel(); turn.watchdog = null
                    if (!turn.offlineStarted) {
                        turn.offlineStarted = true
                        onOfflineStart(turn.spoken.toString())
                    }
                    callbacks.onStart()
                } },
                { post { complete() } },
                { post { phoneUnavailable() } },
            )).also { it.duck(ducked) }
            pump(turn)
        } catch (_: Exception) { phoneUnavailable() }
    }

    /** Hands the phone voice every sentence that has become stable, and closes its feed once the reply is whole. */
    private fun pump(turn: Reply) {
        val engine = turn.offline ?: return
        while (true) {
            val batch = turn.speech.next(turn.finished) ?: break
            turn.speech.commit(batch)
            if (batch.text.isBlank()) continue
            engine.feedToken(batch.text + " ")
            // The wait for the voice to begin counts from the latest hand-off, never from a tool wait with nothing to say.
            armWatchdog(turn)
            turn.spoken.append(batch.text).append(' ')
            if (turn.offlineStarted) onOfflineText(batch.text)
        }
        if (turn.finished && !turn.offlineFinished) {
            turn.offlineFinished = true
            if (turn.spoken.isEmpty()) complete() else engine.finishFeed()
        }
    }

    /** The host voice failed after audio may have played, so the reply is not replayed; a repeat moves the call to the phone. */
    private fun cutOut() { if (++cutOuts >= 2) phoneVoice = true }

    private fun armWatchdog(turn: Reply) {
        turn.watchdog?.cancel()
        val epoch = turn.epoch
        turn.watchdog = scope.launch { delay(15_000); if (epoch == serial) phoneUnavailable() }
    }

    /** The phone has no voice to use: say so, and let the next reply try the host again. */
    private fun phoneUnavailable() { phoneVoice = false; fail(NO_VOICE_PROBLEM) }

    private fun complete() { reset(); callbacks.onCompleted() }
    private fun fail(message: String) { reset(); callbacks.onError(message) }

    private fun reset() {
        serial++
        val turn = reply
        reply = null
        turn?.watchdog?.cancel()
        turn?.host?.shutdown()
        turn?.offline?.shutdown()
        turn?.speech?.clear()
        ducked = false
    }

    override fun stop() = reset()
    override fun shutdown() { closed = true; reset() }
    override fun duck(enabled: Boolean) {
        ducked = enabled
        reply?.host?.duck(enabled)
        reply?.offline?.duck(enabled)
    }

    private companion object { const val TOO_LONG = "Reply is too long to read aloud" }
}
