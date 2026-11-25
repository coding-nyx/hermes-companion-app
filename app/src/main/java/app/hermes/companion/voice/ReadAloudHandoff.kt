package app.hermes.companion.voice

/** Keep the call and message playback exclusive, and explain the disappearing call controls. */
internal fun endVoiceForReadAloud(
    voiceActive: Boolean,
    stopVoice: () -> Unit,
    showNotice: (String) -> Unit,
) {
    stopVoice()
    if (voiceActive) showNotice("Voice ended so this message can be read aloud.")
}
