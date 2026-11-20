package app.hermes.companion.data.local

import android.content.Context

/**
 * Last origin, per-host last profile / ntfy topic, phone-wide toggles. Not secrets.
 * Per-host values are keyed by [HostKeys]; the pre-A8.5 global `profile_id` / `ntfy_topic`
 * remain as fallbacks so an upgrade keeps the current host's choices.
 */
class StickyStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("companion.sticky", Context.MODE_PRIVATE)

    /** Last origin the user *attempted*. Prefer [lastGoodOrigin] for auto-connect. */
    var origin: String?
        get() = prefs.getString(KEY_ORIGIN, null)
        set(value) { prefs.edit().putString(KEY_ORIGIN, value).apply() }

    /** Last origin that connected successfully (A18.5): a dead host never becomes the auto-connect target. */
    var lastGoodOrigin: String?
        get() = prefs.getString(KEY_LAST_GOOD, null)
        set(value) { prefs.edit().putString(KEY_LAST_GOOD, value).apply() }

    /** Global fallback profile (legacy). Use [profileFor] / [setProfile]. */
    var profileId: String?
        get() = prefs.getString(KEY_PROFILE, null)
        set(value) { prefs.edit().putString(KEY_PROFILE, value).apply() }

    fun profileFor(origin: String): String? =
        prefs.getString(KEY_PROFILE + "." + HostKeys.of(origin), null) ?: profileId

    fun setProfile(origin: String, id: String?) {
        prefs.edit()
            .putString(KEY_PROFILE + "." + HostKeys.of(origin), id)
            .putString(KEY_PROFILE, id)
            .apply()
    }

    /** Global fallback ntfy topic (legacy). Use [ntfyTopicFor] / [setNtfyTopic]. */
    var ntfyTopic: String?
        get() = prefs.getString(KEY_NTFY, null)
        set(value) { prefs.edit().putString(KEY_NTFY, value?.trim()?.ifBlank { null }).apply() }

    fun ntfyTopicFor(origin: String): String? =
        prefs.getString(KEY_NTFY + "." + HostKeys.of(origin), null) ?: ntfyTopic

    fun setNtfyTopic(origin: String, topic: String?) {
        val clean = topic?.trim()?.ifBlank { null }
        prefs.edit()
            .putString(KEY_NTFY + "." + HostKeys.of(origin), clean)
            .putString(KEY_NTFY, clean)
            .apply()
    }

    /** Every host that has a per-host ntfy topic (for background wake subscriptions). */
    fun ntfyHosts(): Map<String, String> =
        prefs.all.entries
            .filter { it.key.startsWith(KEY_NTFY + ".") && it.value is String && (it.value as String).isNotBlank() }
            .associate { it.key.removePrefix(KEY_NTFY + ".") to (it.value as String) }

    var stayConnected: Boolean
        get() = prefs.getBoolean(KEY_STAY, false)
        set(value) { prefs.edit().putBoolean(KEY_STAY, value).apply() }

    /** Explicit battery-impacting opt-in; default off. */
    var keepScreenOnWhileArmed: Boolean
        get() = prefs.getBoolean(KEY_KEEP_SCREEN_ARMED, false)
        set(value) { prefs.edit().putBoolean(KEY_KEEP_SCREEN_ARMED, value).apply() }

    /** Persist before changing SCREEN_OFF_TIMEOUT so a process death still owes an exact restore. */
    fun screenTimeoutOwed(): Pair<Int, Int>? {
        if (!prefs.contains(KEY_TIMEOUT_PREVIOUS) || !prefs.contains(KEY_TIMEOUT_APPLIED)) return null
        return prefs.getInt(KEY_TIMEOUT_PREVIOUS, 0) to prefs.getInt(KEY_TIMEOUT_APPLIED, 0)
    }

    fun setScreenTimeoutOwed(previousMs: Int, appliedMs: Int): Boolean =
        prefs.edit()
            .putInt(KEY_TIMEOUT_PREVIOUS, previousMs)
            .putInt(KEY_TIMEOUT_APPLIED, appliedMs)
            .commit()

    fun clearScreenTimeoutOwed(): Boolean =
        prefs.edit().remove(KEY_TIMEOUT_PREVIOUS).remove(KEY_TIMEOUT_APPLIED).commit()

    /** Phone-wide: lock the operator UI behind biometric / device PIN (A12.3). */
    var biometricLock: Boolean
        get() = prefs.getBoolean(KEY_BIOMETRIC, false)
        set(value) { prefs.edit().putBoolean(KEY_BIOMETRIC, value).apply() }

    /** Phone-wide: stream shade notifications to a chosen gateway+profile (A13.2). */
    var notifStreamEnabled: Boolean
        get() = prefs.getBoolean(KEY_NOTIF_STREAM, false)
        set(value) { prefs.edit().putBoolean(KEY_NOTIF_STREAM, value).apply() }

    /** Target origin for the stream; blank → fall back to [lastGoodOrigin] / [origin]. */
    var notifStreamOrigin: String?
        get() = prefs.getString(KEY_NOTIF_STREAM_ORIGIN, null)?.takeIf { it.isNotBlank() }
        set(value) { prefs.edit().putString(KEY_NOTIF_STREAM_ORIGIN, value?.trim()?.ifBlank { null }).apply() }

    fun notifStreamProfileFor(origin: String): String? =
        prefs.getString(KEY_NOTIF_STREAM_PROFILE + "." + HostKeys.of(origin), null) ?: profileFor(origin)

    fun setNotifStreamProfile(origin: String, id: String?) {
        prefs.edit()
            .putString(KEY_NOTIF_STREAM_PROFILE + "." + HostKeys.of(origin), id?.trim()?.ifBlank { null })
            .apply()
    }

    /** Resolved stream sink: configured origin or sticky last-good / origin. */
    fun notifStreamTargetOrigin(): String? =
        notifStreamOrigin ?: lastGoodOrigin ?: origin

    /** Thread rail order (A18.9): `CREATED` (default) / `ACTIVE` / `TITLE`. Phone-wide; parsed leniently by the domain. */
    var threadSort: String?
        get() = prefs.getString(KEY_THREAD_SORT, null)?.takeIf { it.isNotBlank() }
        set(value) { prefs.edit().putString(KEY_THREAD_SORT, value?.trim()?.ifBlank { null }).apply() }

    /** Rail shows archived threads too (A18.12). Phone-wide; changes the host fetch, so it is not screen-local. */
    var showArchived: Boolean
        get() = prefs.getBoolean(KEY_SHOW_ARCHIVED, false)
        set(value) { prefs.edit().putBoolean(KEY_SHOW_ARCHIVED, value).apply() }

    /** Last transcript seq the operator has seen per room (A22.2 unread), keyed `<hostKey>/<roomId>`. */
    fun roomSeen(origin: String, roomId: String): Int =
        prefs.getInt(KEY_ROOM_SEEN + "." + HostKeys.of(origin) + "/" + roomId, 0)

    fun setRoomSeen(origin: String, roomId: String, seq: Int) {
        prefs.edit().putInt(KEY_ROOM_SEEN + "." + HostKeys.of(origin) + "/" + roomId, seq).apply()
    }

    /** User-added protected packages (exact ids or `prefix.*`). Phone-wide safety denylist (built-in list is empty). */
    var protectedPackages: Set<String>
        get() = prefs.getStringSet(KEY_PROTECTED, emptySet()).orEmpty().toSet()
        set(value) { prefs.edit().putStringSet(KEY_PROTECTED, value.toSet()).apply() }

    companion object {
        private const val KEY_PROTECTED = "protected_packages"
        private const val KEY_THREAD_SORT = "thread_sort"
        private const val KEY_SHOW_ARCHIVED = "thread_show_archived"
        private const val KEY_ROOM_SEEN = "room_seen"
        private const val KEY_ORIGIN = "origin"
        private const val KEY_LAST_GOOD = "last_good_origin"
        private const val KEY_PROFILE = "profile_id"
        private const val KEY_NTFY = "ntfy_topic"
        private const val KEY_STAY = "stay_connected"
        private const val KEY_KEEP_SCREEN_ARMED = "keep_screen_on_while_armed"
        private const val KEY_TIMEOUT_PREVIOUS = "screen_timeout_previous_ms"
        private const val KEY_TIMEOUT_APPLIED = "screen_timeout_applied_ms"
        private const val KEY_BIOMETRIC = "biometric_lock"
        private const val KEY_NOTIF_STREAM = "notif_stream_enabled"
        private const val KEY_NOTIF_STREAM_ORIGIN = "notif_stream_origin"
        private const val KEY_NOTIF_STREAM_PROFILE = "notif_stream_profile"
    }
}
