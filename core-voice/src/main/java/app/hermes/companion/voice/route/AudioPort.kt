package app.hermes.companion.voice.route

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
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
    /** Any Bluetooth audio device is connected, even if the app may not list it yet. */
    fun bluetoothPresent(): Boolean
    /** [onChange] runs on the main thread when devices come, go or the active communication device changes. */
    fun listen(onChange: () -> Unit): AutoCloseable
    /** The microphone that belongs to [route], for `AudioRecord.setPreferredDevice`; null leaves it to the platform. */
    fun inputDeviceFor(route: AudioRoute): AudioDeviceInfo?
}

class AndroidAudioPort(
    private val context: Context,
    private val handler: Handler = Handler(Looper.getMainLooper()),
) : AudioPort {
    private val manager: AudioManager? = context.getSystemService(AudioManager::class.java)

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

    override fun bluetoothPresent(): Boolean =
        safe(false) { manager?.getDevices(AudioManager.GET_DEVICES_ALL).orEmpty().any { it.type in BLUETOOTH_TYPES } }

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

    override fun inputDeviceFor(route: AudioRoute): AudioDeviceInfo? = safe(null) {
        val inputs = manager?.getDevices(AudioManager.GET_DEVICES_INPUTS).orEmpty().toList()
        fun first(vararg types: Int) = inputs.firstOrNull { it.type in types }
        val builtIn = first(AudioDeviceInfo.TYPE_BUILTIN_MIC)
        when (route.kind) {
            RouteKind.SPEAKER, RouteKind.EARPIECE, RouteKind.HEADPHONES -> builtIn
            RouteKind.WIRED -> if (route.hasMic) first(AudioDeviceInfo.TYPE_WIRED_HEADSET) ?: builtIn else builtIn
            RouteKind.USB -> first(AudioDeviceInfo.TYPE_USB_HEADSET) ?: builtIn
            RouteKind.HEARING_AID -> first(AudioDeviceInfo.TYPE_HEARING_AID) ?: builtIn
            RouteKind.BLUETOOTH -> inputs.firstOrNull {
                (it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET) &&
                    it.productName?.toString().equals(route.name, ignoreCase = true)
            } ?: first(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET) ?: builtIn
        }
    }

    private companion object {
        val BLUETOOTH_TYPES = setOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_BLE_BROADCAST, AudioDeviceInfo.TYPE_HEARING_AID,
        )
    }
}
