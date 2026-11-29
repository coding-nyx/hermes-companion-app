package app.hermes.companion.voice

import android.app.Application
import android.media.AudioAttributes
import android.media.AudioManager
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Reading a message aloud is playback: it must not put the phone into a call or open a Bluetooth call link. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
class ReadAloudAudioSessionTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val manager get() = context.getSystemService(AudioManager::class.java)

    @Before fun grantFocus() { shadowOf(manager).setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_GRANTED) }

    @Test fun readAloudTakesFocusWithoutEnteringCommunicationMode() {
        val session = ReadAloudAudioSession(context)
        assertTrue(session.acquire {})
        assertEquals("no call mode, so no SCO and no forced speaker", AudioManager.MODE_NORMAL, manager.mode)
        assertTrue(session.autoRoute())
        assertEquals(AudioAttributes.USAGE_MEDIA, shadowOf(manager).lastAudioFocusRequest.audioFocusRequest.audioAttributes.usage)
        session.release()
        assertEquals(AudioManager.MODE_NORMAL, manager.mode)
        assertFalse("released", session.autoRoute())
    }

    @Test fun readAloudNeverAsksForACommunicationDevice() {
        val session = ReadAloudAudioSession(context)
        assertTrue(session.acquire {})
        assertNull("the platform's own route is left alone", manager.communicationDevice)
        assertTrue(session.routes.value.available.isEmpty())
        session.release()
    }

    @Test fun readAloudDoesNotCutInOnAnotherCall() {
        manager.mode = AudioManager.MODE_IN_COMMUNICATION
        assertFalse(ReadAloudAudioSession(context).acquire {})
        manager.mode = AudioManager.MODE_NORMAL
    }

    @Test fun readAloudAndCallsUseDifferentAttributes() {
        assertEquals(AudioAttributes.USAGE_MEDIA, VoiceAudioSession.mediaAttributes.usage)
        assertEquals(AudioAttributes.USAGE_VOICE_COMMUNICATION, VoiceAudioSession.attributes.usage)
    }

    @Test fun aMessageReadAloudNeverLeavesNormalMode() {
        val playing = mutableListOf<String?>()
        val reader = MessageReadAloud(ReadAloudAudioSession(context), { playing += it }, { fail(it) })
        reader.play("m1", "Hello") { object : SpeechOutput {
            override fun feedToken(delta: String) = assertEquals(AudioManager.MODE_NORMAL, manager.mode)
            override fun finishFeed() = Unit
            override fun stop() = Unit
            override fun shutdown() = Unit
        } }
        assertEquals(listOf<String?>(null, "m1"), playing)
        assertEquals(AudioManager.MODE_NORMAL, manager.mode)
        assertNull(manager.communicationDevice)
        reader.stop()
        assertEquals(listOf<String?>(null, "m1", null), playing)
    }
}
