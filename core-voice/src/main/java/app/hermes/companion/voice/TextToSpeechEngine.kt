package app.hermes.companion.voice

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import app.hermes.companion.domain.VoiceTextFilter
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Real-time streaming Text-to-Speech engine.
 *
 * Buffers streaming LLM response tokens and synthesizes speech clause-by-clause
 * on punctuation boundaries ([.!?\n:]), so the user hears speech in real-time
 * without waiting for the full response to finish generating.
 * Stops queued playback on explicit interruption.
 */
class TextToSpeechEngine(
    private val context: Context,
    private val onStart: () -> Unit = {},
    private val onAllCompleted: () -> Unit = {},
    private val onError: (String) -> Unit = {},
    private val audioAttributes: android.media.AudioAttributes? = null,
    private val offlineOnly: Boolean = false,
) : SpeechOutput {
    private var tts: TextToSpeech? = null
    private var isReady = false
    private var initializationFailed = false
    private var isShutdown = false
    private var pendingInitializationStatus: Int? = null
    private val utteranceSeq = AtomicInteger(0)
    private var pendingBuffer = StringBuilder()
    private var endOfFeedReached = false
    private val queuedUtterances = mutableSetOf<String>()
    private val lock = Any()

    init {
        initTts()
    }

    private fun initTts() {
        synchronized(lock) {
            try {
                // Some implementations can invoke init before the constructor returns.
                tts = TextToSpeech(context) { status ->
                    synchronized(lock) {
                        if (!isShutdown) {
                            if (tts == null) pendingInitializationStatus = status
                            else completeInitialization(status)
                        }
                    }
                }
                pendingInitializationStatus?.let {
                    pendingInitializationStatus = null
                    completeInitialization(it)
                }
            } catch (exception: Exception) {
                failInitialization("TextToSpeech initialization failed: ${exception.message}")
            }
        }
    }

    // All engine state, including asynchronous callbacks, is protected by lock.
    private fun completeInitialization(status: Int) {
        if (isShutdown || isReady || initializationFailed) return
        if (status != TextToSpeech.SUCCESS) {
            failInitialization("TextToSpeech initialization failed: $status")
            return
        }
        val engine = tts ?: return
        try {
            val locale = Locale.getDefault()
            if (offlineOnly) {
                // Never setLanguage here: an engine may choose a network voice or
                // offer a data download. Only explicitly installed local voices qualify.
                val voice = engine.voices.orEmpty()
                    .filter {
                        !it.isNetworkConnectionRequired &&
                            it.locale.language == locale.language &&
                            TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features.orEmpty()
                    }
                    .sortedWith(
                        compareByDescending<android.speech.tts.Voice> { it.locale == locale }
                            .thenByDescending { it.locale.country == locale.country }
                            .thenByDescending { it.quality }
                            .thenBy { it.name }
                    )
                    .firstOrNull()
                if (voice == null || engine.setVoice(voice) != TextToSpeech.SUCCESS) {
                    failInitialization("No installed offline voice is available for ${locale.displayLanguage}")
                    return
                }
            } else {
                val result = engine.setLanguage(locale)
                if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
                    engine.language = Locale.US
                }
            }
            engine.setSpeechRate(1.05f)
            engine.setPitch(1.0f)
            audioAttributes?.let { engine.setAudioAttributes(it) }
            val listenerResult = engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    synchronized(lock) {
                        if (!isShutdown && utteranceId in queuedUtterances) onStart()
                    }
                }

                override fun onDone(utteranceId: String?) {
                    synchronized(lock) {
                        if (isShutdown || utteranceId == null || !queuedUtterances.remove(utteranceId)) return
                        notifyCompletedIfIdle()
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    playbackError(utteranceId, "Speech playback failed")
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    playbackError(utteranceId, "TTS error code: $errorCode")
                }
            })
            if (listenerResult != TextToSpeech.SUCCESS) {
                failInitialization("Unable to monitor speech playback")
                return
            }
            isReady = true
            if (pendingBuffer.isNotEmpty()) processBuffer(flushAll = endOfFeedReached)
            notifyCompletedIfIdle()
        } catch (exception: Exception) {
            failInitialization("TextToSpeech initialization failed: ${exception.message}")
        }
    }

    private fun failInitialization(message: String) {
        if (isShutdown || initializationFailed) return
        initializationFailed = true
        isReady = false
        pendingBuffer.clear()
        onError(message)
    }

    private fun playbackError(utteranceId: String?, message: String) {
        synchronized(lock) {
            if (isShutdown || utteranceId == null || !queuedUtterances.remove(utteranceId)) return
            onError(message)
            notifyCompletedIfIdle()
        }
    }

    private fun notifyCompletedIfIdle() {
        if (!isShutdown && isReady && endOfFeedReached && queuedUtterances.isEmpty()) {
            // Set before invoking client code, which may stop/shutdown/re-enter.
            endOfFeedReached = false
            onAllCompleted()
        }
    }

    /**
     * Feed an incremental text delta from the streaming LLM turn.
     * Extracts completed clauses on punctuation boundaries and queues them to speak.
     */
    override fun feedToken(delta: String) {
        if (delta.isEmpty()) return
        synchronized(lock) {
            if (isShutdown) return
            if (initializationFailed) { onError("Speech playback is unavailable"); return }
            pendingBuffer.append(delta)
            if (isReady) {
                processBuffer(flushAll = false)
            }
        }
    }

    /**
     * Signals that the assistant has finished generating the full turn.
     * Flushes any remaining text in the buffer and marks completion.
     */
    override fun finishFeed() {
        synchronized(lock) {
            if (isShutdown) return
            if (initializationFailed) { onError("Speech playback is unavailable"); return }
            endOfFeedReached = true
            if (isReady) {
                processBuffer(flushAll = true)
                notifyCompletedIfIdle()
            }
        }
    }

    private fun processBuffer(flushAll: Boolean) {
        val text = pendingBuffer.toString()
        if (text.isBlank()) {
            pendingBuffer.clear()
            return
        }

        if (flushAll) {
            speakClause(text.trim())
            pendingBuffer.clear()
            return
        }

        while (true) {
            val current = pendingBuffer.toString()
            val extracted = VoiceTextFilter.extractNextClause(current) ?: break
            val (clause, remaining) = extracted
            pendingBuffer.clear()
            pendingBuffer.append(remaining)
            if (clause.isNotBlank()) {
                speakClause(clause)
            }
        }
    }

    private fun speakClause(clause: String) {
        val cleaned = VoiceTextFilter.cleanForSpeech(clause)
        if (cleaned.isBlank() || isShutdown || !isReady) return
        val engine = tts ?: return
        val maximum = TextToSpeech.getMaxSpeechInputLength()
        var offset = 0
        while (offset < cleaned.length && !isShutdown && isReady) {
            var end = minOf(offset + maximum, cleaned.length)
            // Android's limit counts UTF-16 chars. Keep surrogate pairs together.
            if (end < cleaned.length && cleaned[end - 1].isHighSurrogate() && cleaned[end].isLowSurrogate()) end--
            val id = "u_${utteranceSeq.incrementAndGet()}"
            queuedUtterances.add(id)
            val params = Bundle().apply {
                putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, id)
            }
            val result = try {
                engine.speak(cleaned.substring(offset, end), TextToSpeech.QUEUE_ADD, params, id)
            } catch (_: Exception) {
                TextToSpeech.ERROR
            }
            if (result == TextToSpeech.ERROR) {
                queuedUtterances.remove(id)
                onError("Speech playback failed")
                return
            }
            offset = end
        }
    }

    /**
     * Instantly halt any playing or queued speech.
     * Used for barge-in when the user speaks or interrupts.
     */
    override fun stop() {
        synchronized(lock) {
            pendingBuffer.clear()
            endOfFeedReached = false
            queuedUtterances.clear()
            tts?.stop()
        }
    }

    override fun shutdown() {
        synchronized(lock) {
            if (isShutdown) return
            isShutdown = true
            isReady = false
            pendingInitializationStatus = null
            stop()
            tts?.shutdown()
            tts = null
        }
    }
}
