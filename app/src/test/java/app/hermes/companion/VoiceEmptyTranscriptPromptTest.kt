package app.hermes.companion

import org.junit.Assert.*
import org.junit.Test

class VoiceEmptyTranscriptPromptTest {
    @Test fun mutedMicrophoneTakesPriorityOverMicrophonePreparation() {
        val state = CompanionState(voiceMicrophoneMuted = true,
            voiceStreamState = VoiceStreamState.LISTENING, voiceMicrophoneReady = false)

        assertEquals("Your mic is muted.", voiceEmptyTranscriptPrompt(state))
    }

    @Test fun listeningWaitsForTheMicrophoneToBeReady() {
        val state = CompanionState(voiceStreamState = VoiceStreamState.LISTENING,
            voiceMicrophoneReady = false)

        assertEquals("Getting the mic ready…", voiceEmptyTranscriptPrompt(state))
    }

    @Test fun otherStatesKeepTheOriginalPrompt() {
        val listening = CompanionState(voiceStreamState = VoiceStreamState.LISTENING,
            voiceMicrophoneReady = true)

        assertEquals("Speak when you are ready.", voiceEmptyTranscriptPrompt(listening))
        assertEquals("Speak when you are ready.", voiceEmptyTranscriptPrompt(CompanionState()))
    }
}
