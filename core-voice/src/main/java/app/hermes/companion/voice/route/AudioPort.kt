package app.hermes.companion.voice.route

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat

/**
 * The slice of [AudioManager] that routing needs. The router talks to this, so its rules run on a plain JVM;
 * [AndroidAudioPort] is the only implementation that touches the platform. Every call is main-thread and
 * must never throw: a platform that refuses or returns nothing reads as "no devices" or `false`.
 */
interface AudioPort {
    fun communicationDevices(): List<DeviceInfo>
    fun activeCommunicationDevice(): DeviceInfo?
    fun setCommunicationDevice(id: Int): Boolean
    fun clearCommunicationDevice()
    /** Output devices, to find Bluetooth headphones that are not communication devices. */
    fun outputDevices(): List<DeviceInfo>
    fun hasBluetoothPermission(): Boolean
    /**
     * Where voice-communication playback is routed right now (API 33+), or null when the platform can't say.
     * Used to check that a route Android only reaches through its default output really went where we said.
     */
    fun voiceOutputRoute(): DeviceInfo?
    /** [onChange] runs on the main thread when devices come, go or the active communication device changes. */
    fun listen(onChange: () -> Unit): AutoCloseable
    /**
     * The headset microphone that belongs to [route], for `AudioRecord.setPreferredDevice`. Null (the platform's
     * default microphone and its echo cancellation) for the speaker, earpiece, headphones and any route without a mic.
     */
    fun inputDeviceFor(route: AudioRoute): AudioDeviceInfo?
}

class AndroidAudioPort(
    private val context: Context,
    private val handler: Handler = Handler(Looper.getMainLooper()),
) : AudioPort {
    private val manager: AudioManager? = try { context.getSystemService(AudioManager::class.java) } catch (e: RuntimeException) { null }

    private fun AudioDeviceInfo.info() = DeviceInfo(id, type, runCatching { productName?.toString().orEmpty() }.getOrDefault(""))

    private fun <T> safe(default: T, block: () -> T): T = try { block() } catch (e: RuntimeException) { default }

    private fun available(): List<AudioDeviceInfo> = safe(emptyList()) { manager?.availableCommunicationDevices.orEmpty() }

    override fun communicationDevices(): List<DeviceInfo> = available().map { it.info() }

    override fun activeCommunicationDevice(): DeviceInfo? = safe(null) { manager?.communicationDevice?.info() }

    override fun setCommunicationDevice(id: Int): Boolean = safe(false) {
        val device = available().firstOrNull { it.id == id } ?: return@safe false
        manager?.setCommunicationDevice(device) == true
    }

    override fun clearCommunicationDevice() { safe(Unit) { manager?.clearCommunicationDevice(); Unit } }

    override fun outputDevices(): List<DeviceInfo> =
        safe(emptyList()) { manager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS).orEmpty().map { it.info() } }

    override fun hasBluetoothPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    override fun voiceOutputRoute(): DeviceInfo? {
        if (Build.VERSION.SDK_INT < 33) return null
        return safe(null) { manager?.getAudioDevicesForAttributes(VoiceRouteAttributes)?.firstOrNull()?.info() }
    }

    override fun listen(onChange: () -> Unit): AutoCloseable {
        val audio = manager ?: return AutoCloseable { }
        val devices = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>?) = onChange()
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>?) = onChange()
        }
        val changed = AudioManager.OnCommunicationDeviceChangedListener { onChange() }
        safe(Unit) {
            audio.registerAudioDeviceCallback(devices, handler)
            audio.addOnCommunicationDeviceChangedListener({ handler.post(it) }, changed)
        }
        return AutoCloseable {
            safe(Unit) { audio.unregisterAudioDeviceCallback(devices) }
            safe(Unit) { audio.removeOnCommunicationDeviceChangedListener(changed) }
        }
    }

    override fun inputDeviceFor(route: AudioRoute): AudioDeviceInfo? {
        val types = when (route.kind) {
            RouteKind.WIRED -> if (route.hasMic) intArrayOf(AudioDeviceInfo.TYPE_WIRED_HEADSET) else return null
            RouteKind.USB -> intArrayOf(AudioDeviceInfo.TYPE_USB_HEADSET)
            RouteKind.HEARING_AID -> intArrayOf(AudioDeviceInfo.TYPE_HEARING_AID)
            RouteKind.BLUETOOTH -> intArrayOf(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET)
            RouteKind.SPEAKER, RouteKind.EARPIECE, RouteKind.HEADPHONES -> return null
        }
        return safe(null) {
            val inputs = manager?.getDevices(AudioManager.GET_DEVICES_INPUTS).orEmpty().filter { it.type in types }
            // Prefer the microphone named like the route, else the first of that type.
            inputs.firstOrNull { it.productName?.toString().equals(route.name, ignoreCase = true) } ?: inputs.firstOrNull()
        }
    }

    private companion object {
        val VoiceRouteAttributes: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    }
}
