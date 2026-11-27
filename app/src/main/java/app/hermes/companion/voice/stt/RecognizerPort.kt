package app.hermes.companion.voice.stt

import com.k2fsa.sherpa.onnx.OfflineRecognizer
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * What the transcriber needs from a loaded recogniser. A seam over sherpa-onnx so the threading and
 * lifetime rules can be tested without native code. Both calls are only made on the decode thread.
 */
internal interface RecognizerPort {
    fun decode(samples: FloatArray): String
    fun release()
}

internal class SherpaRecognizer(private val inner: OfflineRecognizer) : RecognizerPort {
    override fun decode(samples: FloatArray): String {
        val stream = inner.createStream()
        try {
            stream.acceptWaveform(samples, 16000)
            inner.decode(stream)
            return inner.getResult(stream).text.trim()
        } finally { stream.release() }
    }
    override fun release() = inner.release()
}

/** Shortest clip worth decoding. A shorter one is a tap or a click, and decoding it only invents words. */
internal const val MIN_CLIP_MS = 300L

/** Duration of a 16 kHz mono PCM16 WAV with a 44-byte header, in milliseconds. */
internal fun wavDurationMs(wav: ByteArray): Long = ((wav.size - 44).coerceAtLeast(0) / 2) * 1000L / 16000

/** Strips a 44-byte PCM16 WAV header (as written by the call capture) and scales to -1..1. */
internal fun pcm16ToFloat(wav: ByteArray): FloatArray {
    val offset = if (wav.size >= 44 && String(wav, 0, 4) == "RIFF") 44 else 0
    val buffer = ByteBuffer.wrap(wav, offset, wav.size - offset).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
    return FloatArray(buffer.remaining()) { buffer.get(it) / 32768f }
}
