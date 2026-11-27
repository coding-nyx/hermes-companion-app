package app.hermes.companion

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.hermes.companion.data.local.StickyStore
import app.hermes.companion.model.SpeechBackend
import app.hermes.companion.model.SpeechChoice
import app.hermes.companion.model.TranscriptionSource
import app.hermes.companion.voice.stt.SpeechModelStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
class TranscriptionSettingsTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private fun prefs() = context.getSharedPreferences("companion.sticky", Context.MODE_PRIVATE)

    /** What CompanionViewModel reads at startup. */
    private fun startupState(): CompanionState {
        val stored = StickyStore(context).storedSpeech()
        return CompanionState(speechBackend = stored.backend, transcriptionSource = stored.source)
    }

    @Test fun anInstallThatOnlyStoredTheHostBackendNowListensOnThePhone() {
        // Exactly what installs before on-device speech have on disk: the backend, and no source.
        prefs().edit().clear().putString("speech_backend", "HOST").commit()
        val sticky = StickyStore(context)
        assertEquals("HOST", sticky.speechBackend)
        assertNull(sticky.transcriptionSource)
        val state = startupState()
        assertEquals(SpeechBackend.HOST, state.speechBackend)
        assertEquals(TranscriptionSource.PHONE, state.transcriptionSource)
        assertEquals(SpeechChoice.PHONE, state.speechChoice)
    }

    @Test fun aFreshInstallDefaultsToThePhone() {
        prefs().edit().clear().commit()
        assertEquals(SpeechChoice.PHONE, startupState().speechChoice)
    }

    @Test fun aStoredAndroidVoiceChoiceIsKept() {
        prefs().edit().clear().putString("speech_backend", "SYSTEM").commit()
        assertEquals(SpeechChoice.SYSTEM, startupState().speechChoice)
    }

    @Test fun everyChoiceIsRememberedAcrossRestarts() {
        for (choice in SpeechChoice.entries) {
            prefs().edit().clear().commit()
            StickyStore(context).saveSpeech(choice)
            assertEquals(choice, StickyStore(context).storedSpeech().choice)
            assertEquals(choice, startupState().speechChoice)
        }
    }

    @Test fun androidVoiceKeepsTheLastHermesVoiceSourceForWhenTheUserComesBack() {
        prefs().edit().clear().commit()
        val sticky = StickyStore(context)
        sticky.saveSpeech(SpeechChoice.HOST)
        sticky.saveSpeech(SpeechChoice.SYSTEM)
        val onAndroid = startupState()
        assertEquals(SpeechChoice.SYSTEM, onAndroid.speechChoice)
        assertEquals("the host choice is not forgotten", TranscriptionSource.HOST, onAndroid.transcriptionSource)
        // Back to Hermes voice via the phone: the stored source follows the new choice.
        sticky.saveSpeech(SpeechChoice.PHONE)
        assertEquals(SpeechChoice.PHONE, startupState().speechChoice)
    }

    @Test fun aGarbledStoredSourceFallsBackToThePhoneNotTheHost() {
        prefs().edit().clear().putString("transcription_source", "hostt").commit()
        assertEquals(TranscriptionSource.PHONE, startupState().transcriptionSource)
    }

    @Test fun voiceNeedsTheModelOnlyWhenThePhoneListensAndItCanRunTheModelAndItIsNotReady() {
        val phone = CompanionState(speechBackend = SpeechBackend.HOST, transcriptionSource = TranscriptionSource.PHONE)
        assertTrue(phone.copy(speechModel = SpeechModelStatus.NotInstalled).needsSpeechModel)
        assertTrue(phone.copy(speechModel = SpeechModelStatus.Downloading(10, 100)).needsSpeechModel)
        assertTrue(phone.copy(speechModel = SpeechModelStatus.ConfirmMobileData).needsSpeechModel)
        assertTrue(phone.copy(speechModel = SpeechModelStatus.Failed("x")).needsSpeechModel)
        assertFalse(phone.copy(speechModel = SpeechModelStatus.Ready).needsSpeechModel)
        // The host and Android voice never need the phone's model.
        assertFalse(phone.copy(transcriptionSource = TranscriptionSource.HOST).needsSpeechModel)
        assertFalse(phone.copy(speechBackend = SpeechBackend.SYSTEM).needsSpeechModel)
    }

    @Test fun aPhoneThatCannotRunTheModelNeverAsksForADownloadAndNeverSwitchesToTheHost() {
        val phone = CompanionState(speechBackend = SpeechBackend.HOST, transcriptionSource = TranscriptionSource.PHONE, onDeviceSpeechSupported = false)
        assertFalse("no 661 MB prompt on a phone that cannot use it", phone.needsSpeechModel)
        assertTrue(phone.speechUnsupported)
        assertEquals("the stored choice is not silently changed", SpeechChoice.PHONE, phone.speechChoice)
        assertFalse(phone.copy(transcriptionSource = TranscriptionSource.HOST).speechUnsupported)
        assertFalse(phone.copy(speechBackend = SpeechBackend.SYSTEM).speechUnsupported)
        assertFalse(CompanionState(onDeviceSpeechSupported = true).speechUnsupported)
    }

    @Test fun dictationAndCallsAreBlockedExactlyWhenThePhoneListensAndCannotYet() {
        val phone = CompanionState(speechBackend = SpeechBackend.HOST, transcriptionSource = TranscriptionSource.PHONE)
        assertEquals(SpeechBlocker.NEEDS_MODEL, phone.copy(speechModel = SpeechModelStatus.NotInstalled).speechBlocker())
        assertEquals(SpeechBlocker.NEEDS_MODEL, phone.copy(speechModel = SpeechModelStatus.Downloading(1, 2)).speechBlocker())
        assertNull(phone.copy(speechModel = SpeechModelStatus.Ready).speechBlocker())
        assertEquals(SpeechBlocker.UNSUPPORTED, phone.copy(onDeviceSpeechSupported = false).speechBlocker())
        // Choosing the host or Android voice is never blocked by the phone's model, supported or not.
        assertNull(phone.copy(transcriptionSource = TranscriptionSource.HOST, onDeviceSpeechSupported = false).speechBlocker())
        assertNull(phone.copy(speechBackend = SpeechBackend.SYSTEM, onDeviceSpeechSupported = false).speechBlocker())
    }

    @Test fun thePromptStaysThroughADownloadAndClosesItselfOnceTheModelIsReady() {
        var s = CompanionState(speechModelPrompt = true)
        for (status in listOf(SpeechModelStatus.ConfirmMobileData, SpeechModelStatus.Downloading(1, 2), SpeechModelStatus.Failed("x"), SpeechModelStatus.NotInstalled)) {
            s = s.withSpeechModelStatus(status)
            assertTrue("still asking while $status", s.speechModelPrompt)
        }
        s = s.withSpeechModelStatus(SpeechModelStatus.Ready)
        assertFalse(s.speechModelPrompt)
        assertEquals(SpeechModelStatus.Ready, s.speechModel)
        // A prompt that was not showing never starts showing because a download finished.
        assertFalse(CompanionState().withSpeechModelStatus(SpeechModelStatus.Downloading(1, 2)).speechModelPrompt)
    }

    @Test fun gettingSpeechReadyIsProgressNotAWarning() {
        // Loading takes seconds at the start of every call; it must not look like something went wrong.
        assertTrue(isProgressNotice(app.hermes.companion.voice.stt.SpeechSupport.GETTING_READY))
        assertTrue(isProgressNotice(app.hermes.companion.voice.OFFLINE_REPLY_NOTICE))
        listOf(app.hermes.companion.voice.stt.SpeechSupport.MISSING, app.hermes.companion.voice.stt.SpeechSupport.UNSUPPORTED,
            "Couldn't understand that. Say it again.", "").forEach { assertFalse(it, isProgressNotice(it)) }
    }

    @Test fun aWronglyTypedStoredValueFallsBackToTheDefaultInsteadOfCrashing() {
        // A bad restore or an older build can leave the key holding another type: getString then throws ClassCastException.
        prefs().edit().clear().putInt("transcription_source", 3).putBoolean("speech_backend", true).commit()
        val sticky = StickyStore(context)
        assertNull(sticky.transcriptionSource)
        assertNull(sticky.speechBackend)
        val stored = sticky.storedSpeech()
        assertEquals(TranscriptionSource.PHONE, stored.source)
        assertEquals(SpeechBackend.HOST, stored.backend)
        assertEquals(SpeechChoice.PHONE, stored.choice)
        // And a good value written afterwards replaces the bad one.
        sticky.saveSpeech(SpeechChoice.HOST)
        assertEquals(SpeechChoice.HOST, StickyStore(context).storedSpeech().choice)
    }

    @Test fun everyWrongTypeIsSurvived() {
        for (put in listOf<(android.content.SharedPreferences.Editor) -> Unit>(
            { it.putInt("transcription_source", 1) }, { it.putLong("transcription_source", 1L) },
            { it.putFloat("transcription_source", 1f) }, { it.putBoolean("transcription_source", false) },
            { it.putStringSet("transcription_source", setOf("PHONE")) })) {
            prefs().edit().clear().also(put).commit()
            assertEquals(TranscriptionSource.PHONE, StickyStore(context).storedSpeech().source)
        }
    }
}
