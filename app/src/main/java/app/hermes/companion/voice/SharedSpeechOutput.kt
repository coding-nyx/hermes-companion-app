package app.hermes.companion.voice

/**
 * One long-lived speech output lent to each reply in turn. Android's text-to-speech engine takes a moment to start, so
 * in a call that has moved to the phone's voice it is created once and reused, not once per reply. A reply that is
 * finished with its lease only stops what is queued; [close] at the end of the call releases the engine.
 */
internal class SharedSpeechOutput(
    private val build: (onStart: () -> Unit, onCompleted: () -> Unit, onError: (String) -> Unit) -> SpeechOutput,
) {
    private var engine: SpeechOutput? = null
    private var current: SpeechCallbacks? = null
    private var lease: Lease? = null

    /** Hands the engine to the next reply; the reply before it, if still holding it, loses it. */
    fun lend(events: SpeechCallbacks): SpeechOutput {
        lease?.release(stop = true)
        current = events
        val shared = engine ?: build({ current?.onStart?.invoke() }, { current?.onCompleted?.invoke() },
            { current?.onError?.invoke(it) }).also { engine = it }
        return Lease(shared, events).also { lease = it }
    }

    fun close() {
        lease?.release(stop = false); lease = null
        current = null
        engine?.shutdown(); engine = null
    }

    private inner class Lease(private val delegate: SpeechOutput, private val events: SpeechCallbacks) : SpeechOutput {
        private var live = true
        override fun feedToken(delta: String) { if (live) delegate.feedToken(delta) }
        override fun reconcileFinal(text: String) { if (live) delegate.reconcileFinal(text) }
        override fun finishFeed() { if (live) delegate.finishFeed() }
        override fun duck(enabled: Boolean) { if (live) delegate.duck(enabled) }
        override fun stop() { if (live) delegate.stop() }
        override fun shutdown() = release(stop = true)
        fun release(stop: Boolean) {
            if (!live) return
            live = false
            if (stop) delegate.stop()
            if (current === events) current = null
            if (lease === this) lease = null
        }
    }
}
