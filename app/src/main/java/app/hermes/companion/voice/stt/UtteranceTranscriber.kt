package app.hermes.companion.voice.stt

import app.hermes.companion.model.TranscriptionSource
import app.hermes.companion.voice.SpeechTransport
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Turns one endpointed utterance (16 kHz mono PCM16 WAV, at most 30 s) into text. A blank result
 * means nothing intelligible. Failures throw; the call loop retries once and then says so.
 * Implementations are closed when the call ends.
 */
interface UtteranceTranscriber : AutoCloseable {
    /** What the caller sees when this transcriber fails twice in a row. */
    val failureNotice: String
    suspend fun transcribe(wav: ByteArray): String
    override fun close() {}
}

/** Picks how a call turns speech into text. Null means the chosen on-device model is not installed. */
fun interface TranscriberProvider {
    suspend fun open(source: TranscriptionSource, host: SpeechTransport): UtteranceTranscriber?
}

/** The connected Hermes host transcribes. Only used when the user chose "Hermes host", never as a fallback. */
class HostTranscriber(private val transport: SpeechTransport) : UtteranceTranscriber {
    override val failureNotice = "Couldn't reach the host's speech service. Say that again."
    override suspend fun transcribe(wav: ByteArray) = transport.transcribe(wav)
}

/** Strips a 44-byte PCM16 WAV header (as written by the call capture) and scales to -1..1. */
internal fun pcm16ToFloat(wav: ByteArray): FloatArray {
    val offset = if (wav.size >= 44 && String(wav, 0, 4) == "RIFF") 44 else 0
    val buffer = ByteBuffer.wrap(wav, offset, wav.size - offset).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
    return FloatArray(buffer.remaining()) { buffer.get(it) / 32768f }
}
