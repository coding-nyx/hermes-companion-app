package app.hermes.companion.voice.stt

import android.os.Build

/** On-device speech ships its native libraries for 64-bit ARM phones only. The rest of the app runs anywhere. */
object SpeechSupport {
    const val UNSUPPORTED = "On-device speech needs a 64-bit ARM phone. Choose Hermes host or Android voice in Settings."
    /** Where the person is already looking at Settings, so it does not say "in Settings" again. */
    const val UNSUPPORTED_HERE = "On-device speech needs a 64-bit ARM phone. Choose Hermes host or Android voice."
    const val LOW_MEMORY = "There isn't enough free memory to load speech. Close some apps, then try again."
    /** Shown while the model loads at the start of a call. Progress, not a problem, so never in the warning colour. */
    const val GETTING_READY = "Getting speech ready…"
    const val MISSING = "Speech isn't set up on this phone yet. Download the speech model in Settings, then start voice again."
    const val BROKEN = "Couldn't load the speech model. Remove it in Settings › Speech, download it again, then start voice again."
    const val DAMAGED = "The speech model was damaged, so it was removed. Download it again, then start voice again."

    fun arm64(abis: Array<String> = Build.SUPPORTED_ABIS) = abis.any { it == "arm64-v8a" }

    /** Loading the model needs about a gigabyte of headroom on top of what the app already uses. */
    const val MIN_FREE_BYTES = 1_500_000_000L

    /** True when there is room to load the model right now. */
    fun enoughMemory(availableBytes: Long, lowMemory: Boolean) = !lowMemory && availableBytes >= MIN_FREE_BYTES
}

/**
 * Speech cannot be used right now, for a reason the caller can act on. [userMessage] is plain words,
 * safe to show as it is. Never carries a raw exception message.
 */
class SpeechUnavailableException(val userMessage: String, cause: Throwable? = null) : Exception(userMessage, cause)

/** Maps anything that goes wrong while opening the on-device model onto words for the caller. */
internal fun Throwable.speechProblem(): String = when {
    this is SpeechUnavailableException -> userMessage
    // The native libraries are missing for this CPU, or failed to link.
    this is LinkageError -> SpeechSupport.UNSUPPORTED
    else -> SpeechSupport.BROKEN
}
