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

    const val WAKE_WORD_NOTE = "The wake-word listener (the \u201cKeep awake during voice\u201d switch on Device) uses Android's own recogniser, which may use a network service. It is separate from this setting."

    /**
     * Whether this process can run the speech libraries. Decided once, then cached: it needs a 64-bit ARM process
     * AND the native library actually loading. See [OnDeviceCheck].
     */
    val supported: Boolean by lazy { OnDeviceCheck(Build.SUPPORTED_ABIS) { System.loadLibrary("sherpa-onnx-jni"); true }.supported }

    /** Loading the model needs about a gigabyte of headroom on top of what the app already uses. */
    const val MIN_FREE_BYTES = 1_500_000_000L

    /** True when there is room to load the model right now. */
    fun enoughMemory(availableBytes: Long, lowMemory: Boolean) = !lowMemory && availableBytes >= MIN_FREE_BYTES
}

/**
 * Can this process run the on-device speech libraries? Two conditions, both required:
 *
 * 1. The PRIMARY ABI is arm64-v8a. `Build.SUPPORTED_ABIS` lists every ABI the phone can run, in order of
 *    preference, so an x86_64 phone or emulator that translates ARM apps lists arm64-v8a second. Such a process
 *    runs as x86_64 and cannot load the ARM libraries, so only the first entry counts.
 * 2. The native library loads. The probe runs inside runCatching, which catches Throwable, so a missing or
 *    unlinkable library (an Error, not an Exception) means "not supported" rather than a crash.
 *
 * The probe is not run when the ABI already rules the phone out, and the answer is computed once.
 */
internal class OnDeviceCheck(private val abis: Array<String>, private val probe: () -> Boolean) {
    val supported: Boolean by lazy { abis.firstOrNull() == "arm64-v8a" && runCatching(probe).getOrDefault(false) }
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
