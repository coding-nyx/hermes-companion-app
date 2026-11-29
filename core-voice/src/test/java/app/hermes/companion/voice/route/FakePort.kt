package app.hermes.companion.voice.route

import android.media.AudioDeviceInfo
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A scriptable platform that behaves like Android: devices come and go, callbacks arrive later than the change,
 * unplugging the active device leaves Android re-picking its own default, calls can be refused or throw, and a
 * switch can be accepted yet never complete.
 */
internal class FakePort : AudioPort {
    val communication = CopyOnWriteArrayList<DeviceInfo>()
    val outputs = CopyOnWriteArrayList<DeviceInfo>()
    @Volatile var active: DeviceInfo? = null
    /** Ids the platform accepts but never completes (a stalled Bluetooth link). */
    val stallIds = CopyOnWriteArrayList<Int>()
    /** Ids that the platform refuses outright (`setCommunicationDevice` returns false). */
    val refused = CopyOnWriteArrayList<Int>()
    @Volatile var bluetoothPermission = true
    /** What `voiceOutputRoute()` reports; null means the platform can't say (API < 33). */
    @Volatile var outputRoute: DeviceInfo? = null
    /** Throws from each call, to prove a misbehaving platform never crashes a call. */
    @Volatile var throwOnSet: RuntimeException? = null
    @Volatile var throwOnClear: RuntimeException? = null
    @Volatile var throwOnGet: RuntimeException? = null
    /** Unplugging the active device makes Android pick its own default (the earpiece), as it does. */
    @Volatile var repicksOnUnplug = true
    /** Delivers a device-change callback; tests swap in a delayed one to model the handler hop. */
    @Volatile var deliver: (() -> Unit) -> Unit = { it() }
    @Volatile var listener: (() -> Unit)? = null
    /** The names of the threads the router called the platform from. */
    val threads = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private fun seen() { threads += Thread.currentThread().name.substringBefore(" @") }
    val requested = CopyOnWriteArrayList<Int>()
    @Volatile var clears = 0
    @Volatile var listenCalls = 0

    override fun communicationDevices(): List<DeviceInfo> { seen(); throwOnGet?.let { throw it }; return communication.toList() }
    override fun activeCommunicationDevice(): DeviceInfo? { seen(); throwOnGet?.let { throw it }; return active }
    override fun setCommunicationDevice(id: Int): Boolean {
        seen()
        throwOnSet?.let { throw it }
        requested += id
        if (id in refused) return false
        val device = communication.firstOrNull { it.id == id } ?: return false
        if (id !in stallIds) active = device
        return true
    }
    override fun clearCommunicationDevice() { seen(); throwOnClear?.let { throw it }; clears++; active = null }
    override fun outputDevices(): List<DeviceInfo> { throwOnGet?.let { throw it }; return outputs.toList() }
    override fun hasBluetoothPermission() = bluetoothPermission
    override fun voiceOutputRoute(): DeviceInfo? = outputRoute
    override fun listen(onChange: () -> Unit): AutoCloseable { seen(); listenCalls++; listener = onChange; return AutoCloseable { listener = null } }
    override fun inputDeviceFor(route: AudioRoute): AudioDeviceInfo? = null

    private fun notifyChange() { val l = listener ?: return; deliver { listener?.let { _ -> l() } } }

    fun plug(d: DeviceInfo) { communication += d; notifyChange() }
    fun unplug(id: Int) {
        communication.removeAll { it.id == id }
        if (active?.id == id) active = if (repicksOnUnplug) communication.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE } else null
        notifyChange()
    }
    /** The platform finally completes a stalled switch. */
    fun confirm(id: Int) { active = communication.first { it.id == id }; notifyChange() }
}

internal val SPEAKER = DeviceInfo(1, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, "Speaker")
internal val EARPIECE = DeviceInfo(2, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, "Earpiece")
internal val WIRED = DeviceInfo(3, AudioDeviceInfo.TYPE_WIRED_HEADSET, "Headset")
internal val BUDS = DeviceInfo(4, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, "Galaxy Buds2")
internal val HEARING = DeviceInfo(5, AudioDeviceInfo.TYPE_HEARING_AID, "Aid")
internal val A2DP = DeviceInfo(20, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, "Studio Buds")
