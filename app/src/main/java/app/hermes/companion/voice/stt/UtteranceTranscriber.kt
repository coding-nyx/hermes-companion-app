package app.hermes.companion.voice.stt

import app.hermes.companion.model.TranscriptionSource
import app.hermes.companion.voice.SpeechTransport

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
