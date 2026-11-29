package app.hermes.companion.voice

import android.app.Application
import android.media.AudioDeviceInfo
import android.media.AudioManager
import app.hermes.companion.voice.route.AudioPort
import app.hermes.companion.voice.route.AudioRoute
import app.hermes.companion.voice.route.DeviceInfo
import app.hermes.companion.voice.route.RouteKind
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The real session over a scripted platform: what a call does to audio routing, start to finish. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
class VoiceAudioSessionRoutingTest {
    private class Port : AudioPort {
        val devices = mutableListOf(DeviceInfo(1, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE), DeviceInfo(2, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER))
        var active: DeviceInfo? = null
        val requested = mutableListOf<Int>()
        var clears = 0
        var listener: (() -> Unit)? = null
        override fun communicationDevices() = devices.toList()
        override fun activeCommunicationDevice() = active
        override fun setCommunicationDevice(id: Int): Boolean { requested += id; active = devices.firstOrNull { it.id == id }; return active != null }
        override fun clearCommunicationDevice() { clears++; active = null }
        override fun outputDevices() = emptyList<DeviceInfo>()
        override fun hasBluetoothPermission() = true
        override fun voiceOutputRoute(): DeviceInfo? = null
        override fun listen(onChange: () -> Unit): AutoCloseable { listener = onChange; return AutoCloseable { listener = null } }
        override fun inputDeviceFor(route: AudioRoute): AudioDeviceInfo? = null
        fun plug(device: DeviceInfo) { devices += device; listener?.invoke() }
        fun unplug(id: Int) { devices.removeAll { it.id == id }; if (active?.id == id) active = null; listener?.invoke() }
    }

    private val context get() = RuntimeEnvironment.getApplication()
    private val manager get() = context.getSystemService(AudioManager::class.java)

    @org.junit.Before fun grantFocus() {
        org.robolectric.Shadows.shadowOf(manager).setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
    }

    @Test fun aCallRoutesToTheSpeakerWithNoHeadsetAndGivesTheRouteBackAtTheEnd() {
        val port = Port(); val session = VoiceAudioSession(context, port)
        assertTrue(session.acquire {})
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, manager.mode)
        assertEquals(RouteKind.SPEAKER, session.routes.value.active?.kind)
        assertEquals(listOf(2), port.requested)
        session.release()
        assertEquals(1, port.clears)
        assertEquals(AudioManager.MODE_NORMAL, manager.mode)
        assertNull(session.routes.value.active)
        assertNull("releasing stops listening for devices", port.listener)
    }

    @Test fun aHeadsetPluggedInMidCallTakesTheCallAndUnpluggingItFallsBackWithoutEndingIt() {
        val port = Port(); val session = VoiceAudioSession(context, port)
        var lost = 0
        assertTrue(session.acquire { lost++ })
        port.plug(DeviceInfo(3, AudioDeviceInfo.TYPE_WIRED_HEADSET, "Headset"))
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(RouteKind.WIRED, session.routes.value.active?.kind)
        port.unplug(3)
        // The fall-back waits out a short grace period in case the headset comes straight back.
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(3))
        assertEquals(RouteKind.SPEAKER, session.routes.value.active?.kind)
        assertEquals(0, lost)
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, manager.mode)
        session.release()
    }

    @Test fun pickingAndAutomaticGoThroughTheRouterOnlyDuringACall() {
        val port = Port(); val session = VoiceAudioSession(context, port)
        assertFalse("nothing to route before the call owns audio", session.selectRoute(1))
        assertFalse(session.autoRoute())
        assertTrue(session.acquire {})
        assertTrue(session.selectRoute(1))
        assertEquals(RouteKind.EARPIECE, session.routes.value.active?.kind)
        assertFalse(session.selectRoute(99))
        assertTrue(session.autoRoute())
        assertEquals(RouteKind.SPEAKER, session.routes.value.active?.kind)
        session.release()
        assertFalse(session.selectRoute(1))
    }

    @Test fun acquiringAndReleasingFromAnotherThreadStillRoutesOnMain() {
        // The realtime peer acquires and releases audio from its own worker thread.
        val port = Port(); val session = VoiceAudioSession(context, port)
        val looper = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
        var acquired = false
        val worker = Thread { acquired = session.acquire {} }
        looper.pause()
        worker.start()
        // The worker waits for main to run its request; let the main looper do so.
        val deadline = System.currentTimeMillis() + 5_000
        while (worker.isAlive && System.currentTimeMillis() < deadline) { looper.idle(); Thread.sleep(5) }
        worker.join(1_000)
        assertTrue(acquired)
        assertEquals(RouteKind.SPEAKER, session.routes.value.active?.kind)
        val releaser = Thread { session.release() }
        releaser.start()
        while (releaser.isAlive && System.currentTimeMillis() < deadline) { looper.idle(); Thread.sleep(5) }
        releaser.join(1_000)
        assertNull(session.routes.value.active)
        assertEquals(1, port.clears)
    }

    @Test fun anotherCallOwningAudioLeavesRoutingAlone() {
        val port = Port(); manager.mode = AudioManager.MODE_IN_CALL
        val session = VoiceAudioSession(context, port)
        assertFalse(session.acquire {})
        assertTrue(port.requested.isEmpty())
        assertEquals(0, port.clears)
        assertNull(port.listener)
        manager.mode = AudioManager.MODE_NORMAL
    }
}
