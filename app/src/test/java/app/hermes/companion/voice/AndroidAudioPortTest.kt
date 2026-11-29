package app.hermes.companion.voice

import android.app.Application
import android.media.AudioDeviceInfo
import android.media.AudioManager
import app.hermes.companion.voice.route.AndroidAudioPort
import app.hermes.companion.voice.route.AudioRoute
import app.hermes.companion.voice.route.RouteKind
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.AudioDeviceInfoBuilder
import org.robolectric.annotation.Config

/** The one class that touches [AudioManager]: its mapping and its refusal to throw. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AndroidAudioPortTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val manager get() = context.getSystemService(AudioManager::class.java)

    private fun device(type: Int) = AudioDeviceInfoBuilder.newBuilder().setType(type).build()

    private fun inputs(vararg devices: AudioDeviceInfo) = shadowOf(manager).setInputDevices(devices.toList())

    @Test fun communicationDevicesAreMappedAndTheActiveOneIsReadBack() {
        val speaker = device(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        val buds = device(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        shadowOf(manager).setAvailableCommunicationDevices(listOf(speaker, buds))
        val port = AndroidAudioPort(context)
        val listed = port.communicationDevices()
        assertEquals(listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BLUETOOTH_SCO), listed.map { it.type })
        assertTrue(port.setCommunicationDevice(listed[1].id))
        assertEquals(listed[1].id, port.activeCommunicationDevice()?.id)
        assertFalse("an id the platform doesn't list is refused, not thrown", port.setCommunicationDevice(-12345))
        port.clearCommunicationDevice()
        assertNull(port.activeCommunicationDevice())
    }

    @Test fun noMicrophoneRouteGetsThePlatformDefaultInput() {
        inputs(device(AudioDeviceInfo.TYPE_BUILTIN_MIC), device(AudioDeviceInfo.TYPE_BLUETOOTH_SCO), device(AudioDeviceInfo.TYPE_WIRED_HEADSET))
        val port = AndroidAudioPort(context)
        assertNull("speaker: default mic and its echo cancellation", port.inputDeviceFor(AudioRoute(1, RouteKind.SPEAKER)))
        assertNull(port.inputDeviceFor(AudioRoute(2, RouteKind.EARPIECE)))
        assertNull("headphones listen with the phone", port.inputDeviceFor(AudioRoute(3, RouteKind.HEADPHONES, "Studio Buds", hasMic = false)))
        assertNull("wired headphones have no mic", port.inputDeviceFor(AudioRoute(4, RouteKind.WIRED, "Cans", hasMic = false)))
    }

    @Test fun aHeadsetMicrophoneIsChosenOnlyForARouteThatHasOne() {
        inputs(device(AudioDeviceInfo.TYPE_BUILTIN_MIC), device(AudioDeviceInfo.TYPE_BLUETOOTH_SCO), device(AudioDeviceInfo.TYPE_WIRED_HEADSET),
            device(AudioDeviceInfo.TYPE_HEARING_AID))
        val port = AndroidAudioPort(context)
        assertEquals(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, port.inputDeviceFor(AudioRoute(5, RouteKind.BLUETOOTH, "Galaxy Buds2"))?.type)
        assertEquals(AudioDeviceInfo.TYPE_WIRED_HEADSET, port.inputDeviceFor(AudioRoute(6, RouteKind.WIRED, "Headset"))?.type)
        assertEquals(AudioDeviceInfo.TYPE_HEARING_AID, port.inputDeviceFor(AudioRoute(8, RouteKind.HEARING_AID, "Aid"))?.type)
        assertNull("no USB microphone is connected, so none is guessed at", port.inputDeviceFor(AudioRoute(7, RouteKind.USB, "Desk")))
    }

    @Test fun aPlatformThatThrowsReadsAsNothingNeverACrash() {
        val hostile = object : android.content.ContextWrapper(context) {
            override fun getSystemService(name: String): Any? = throw SecurityException("denied")
        }
        val port = AndroidAudioPort(hostile)
        assertTrue(port.communicationDevices().isEmpty())
        assertTrue(port.outputDevices().isEmpty())
        assertNull(port.activeCommunicationDevice())
        assertNull(port.voiceOutputRoute())
        assertFalse(port.setCommunicationDevice(1))
        port.clearCommunicationDevice()
        assertNull(port.inputDeviceFor(AudioRoute(5, RouteKind.BLUETOOTH, "Galaxy Buds2")))
        port.listen {}.close()
    }

    @Test fun voiceOutputRouteIsReadBackOnApi33AndAbsentBefore() {
        val a2dp = device(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
        val attributes = android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build()
        shadowOf(manager).setAudioDevicesForAttributes(attributes, com.google.common.collect.ImmutableList.of(a2dp))
        assertEquals(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AndroidAudioPort(context).voiceOutputRoute()?.type)
    }

    @Test @Config(sdk = [31]) fun beforeApi33TheVoiceOutputRouteCannotBeReadBack() {
        assertNull(AndroidAudioPort(context).voiceOutputRoute())
    }

    @Test fun theNearbyDevicesPermissionIsReadFromTheApp() {
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(android.Manifest.permission.BLUETOOTH_CONNECT)
        assertFalse(AndroidAudioPort(context).hasBluetoothPermission())
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT)
        assertTrue(AndroidAudioPort(context).hasBluetoothPermission())
    }
}
