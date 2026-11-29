package app.hermes.companion.voice.route

import android.media.AudioDeviceInfo

/** Where call audio can go. [HEADPHONES] is a Bluetooth output with no microphone (A2DP only). */
enum class RouteKind { SPEAKER, EARPIECE, WIRED, USB, BLUETOOTH, HEARING_AID, HEADPHONES }

/**
 * One place call audio can go. [id] is the platform's `AudioDeviceInfo.getId()`, stable while the device
 * stays connected. [viaCommunicationDevice] is false for headphones that Android does not offer as a
 * communication device: they can only be reached by letting the platform pick its default output.
 */
data class AudioRoute(
    val id: Int,
    val kind: RouteKind,
    val name: String = "",
    val hasMic: Boolean = true,
    val viaCommunicationDevice: Boolean = true,
) {
    /** A headset or headphones: echo from the loudspeaker into the microphone is not a concern. */
    val isHeadset: Boolean get() = kind != RouteKind.SPEAKER && kind != RouteKind.EARPIECE

    /** What a person reads: "Speaker", "Phone", "Galaxy Buds2", "Wired headset, phone mic". */
    val label: String get() {
        val base = when (kind) {
            RouteKind.SPEAKER -> "Speaker"
            RouteKind.EARPIECE -> "Phone"
            RouteKind.WIRED -> "Wired headset"
            RouteKind.USB -> name.ifBlank { "USB headset" }
            RouteKind.BLUETOOTH -> name.ifBlank { "Bluetooth headset" }
            RouteKind.HEARING_AID -> name.ifBlank { "Hearing aid" }
            RouteKind.HEADPHONES -> name.ifBlank { "Headphones" }
        }
        return if (!hasMic && isHeadset) "$base, phone mic" else base
    }
}

/** Something the route layer wants the caller to know once. */
enum class RouteNotice {
    /** The headset in use was unplugged or went out of range; the call carries on from the speaker. */
    HEADSET_REMOVED,
    /** A headset appeared and the call moved to it. */
    HEADSET_CONNECTED,
}

enum class RouteProblem {
    /** The platform refused the route, or never switched to it in time. The previous route stays. */
    SWITCH_FAILED,
}

data class RouteState(
    val available: List<AudioRoute> = emptyList(),
    /** Where audio is going now. Null until the first route is applied. */
    val active: AudioRoute? = null,
    /** A route asked for but not yet confirmed by the platform. */
    val pending: AudioRoute? = null,
    /** True until the caller picks a route; a connected headset is then used automatically. */
    val automatic: Boolean = true,
    val problem: RouteProblem? = null,
    val notice: RouteNotice? = null,
    /** The "Nearby devices" permission isn't granted, so Android may hide Bluetooth devices from the list. */
    val needsBluetoothPermission: Boolean = false,
    /** A headset just vanished and the call is waiting to see whether it returns: where audio goes is uncertain. */
    val settling: Boolean = false,
)

/** A platform audio device reduced to what routing needs, so the rules run without Android objects. */
data class DeviceInfo(val id: Int, val type: Int, val name: String = "")

/** Pure routing rules. */
object RouteRules {
    /**
     * Routes for the platform's communication devices, plus Bluetooth headphones that only appear as
     * outputs (no microphone). Unknown device types are left out.
     */
    fun routes(communication: List<DeviceInfo>, outputs: List<DeviceInfo>): List<AudioRoute> {
        val routes = ArrayList<AudioRoute>()
        for (d in communication) {
            val route = when (d.type) {
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> AudioRoute(d.id, RouteKind.SPEAKER)
                AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> AudioRoute(d.id, RouteKind.EARPIECE)
                AudioDeviceInfo.TYPE_WIRED_HEADSET -> AudioRoute(d.id, RouteKind.WIRED, d.name)
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> AudioRoute(d.id, RouteKind.WIRED, d.name, hasMic = false)
                AudioDeviceInfo.TYPE_USB_HEADSET -> AudioRoute(d.id, RouteKind.USB, d.name)
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET -> AudioRoute(d.id, RouteKind.BLUETOOTH, d.name)
                AudioDeviceInfo.TYPE_HEARING_AID -> AudioRoute(d.id, RouteKind.HEARING_AID, d.name)
                else -> null
            }
            if (route != null && routes.none { it.id == route.id }) routes += route
        }
        val bluetooth = routes.filter { it.kind == RouteKind.BLUETOOTH }
        for (d in outputs) {
            if (d.type != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) continue
            // The same buds also show up as a headset when their microphone profile is connected.
            val sameBuds = bluetooth.any { it.name.equals(d.name, ignoreCase = true) } ||
                (d.name.isBlank() && bluetooth.isNotEmpty())
            if (sameBuds || routes.any { it.id == d.id }) continue
            routes += AudioRoute(d.id, RouteKind.HEADPHONES, d.name, hasMic = false, viaCommunicationDevice = false)
        }
        return routes
    }

    /**
     * What the call uses when the caller hasn't chosen: a Bluetooth or wired headset with a microphone, then
     * a hearing aid, then wired headphones without one, then the loudspeaker. The earpiece is never chosen
     * automatically (this is an assistant, not a phone call), and neither are Bluetooth headphones that
     * Android doesn't offer as a communication device: they are listed for a manual pick.
     */
    fun automatic(available: List<AudioRoute>, skip: Set<Int> = emptySet()): AudioRoute? {
        // [skip] holds routes the platform refused or never switched to: the next candidate is tried, ending at the speaker.
        val usable = available.filter { it.id !in skip }
        return usable.firstOrNull { it.kind == RouteKind.BLUETOOTH && it.hasMic }
            ?: usable.firstOrNull { (it.kind == RouteKind.WIRED || it.kind == RouteKind.USB) && it.hasMic }
            ?: usable.firstOrNull { it.kind == RouteKind.HEARING_AID }
            ?: usable.firstOrNull { it.isHeadset && it.viaCommunicationDevice }
            ?: usable.firstOrNull { it.kind == RouteKind.SPEAKER }
            ?: usable.firstOrNull { it.kind == RouteKind.EARPIECE }
            ?: usable.firstOrNull { it.viaCommunicationDevice }
    }

    /**
     * Whether Hermes' own voice can leak back into the microphone on this route. Bluetooth headphones without a
     * microphone count as a risk: the phone's microphone listens, and until this is verified on a device the
     * guards stay on rather than risk Hermes answering itself.
     */
    fun echoRisk(active: AudioRoute?): Boolean = active == null || !active.isHeadset || active.kind == RouteKind.HEADPHONES

    /**
     * [echoRisk] for the whole state: while a switch is pending or a vanished headset is being waited out, Android may
     * already be playing through the speaker or earpiece, so the guards stay on until the route is known.
     */
    fun echoRisk(state: RouteState): Boolean = state.settling || state.pending != null || echoRisk(state.active)

    /** An output device that is Bluetooth: where "Headphones" audio is really going when the route is honest. */
    fun isBluetoothOutput(type: Int): Boolean = type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
        type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLE_SPEAKER || type == AudioDeviceInfo.TYPE_BLE_BROADCAST

    /** The same physical device after it reconnected with a new id. */
    fun sameDevice(a: AudioRoute, b: AudioRoute): Boolean =
        a.kind == b.kind && a.name.isNotBlank() && a.name.equals(b.name, ignoreCase = true)
}
