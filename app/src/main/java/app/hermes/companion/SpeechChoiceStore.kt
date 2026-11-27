package app.hermes.companion

import app.hermes.companion.data.local.StickyStore
import app.hermes.companion.model.SpeechBackend
import app.hermes.companion.model.SpeechChoice
import app.hermes.companion.model.TranscriptionSource

/** The speech choice as the phone remembers it: a backend, and who transcribes for Hermes voice. */
internal data class StoredSpeech(val backend: SpeechBackend, val source: TranscriptionSource) {
    val choice: SpeechChoice get() = SpeechChoice.of(backend, source)
}

/**
 * Reads the stored choice. A missing or unknown backend means Hermes voice, and a missing or unknown
 * source means the phone, so installs that predate on-device speech move to the phone without a stored value.
 */
internal fun StickyStore.storedSpeech() = StoredSpeech(
    backend = runCatching { SpeechBackend.valueOf(speechBackend.orEmpty()) }.getOrDefault(SpeechBackend.HOST),
    source = TranscriptionSource.parse(transcriptionSource),
)

/**
 * Remembers a Settings choice. Android voice recognises speech itself, so it leaves the stored source alone:
 * coming back to Hermes voice later restores whatever the user last chose there.
 */
internal fun StickyStore.saveSpeech(choice: SpeechChoice) {
    speechBackend = choice.backend.name
    if (choice != SpeechChoice.SYSTEM) transcriptionSource = choice.source.name
}
