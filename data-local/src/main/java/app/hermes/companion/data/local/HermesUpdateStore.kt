package app.hermes.companion.data.local

import android.content.Context

/** The last answer of the daily/manual update check for one host. Not secret. */
data class UpdateCheckRecord(
    val atMs: Long,
    val updateAvailable: Boolean,
    val behind: Int,
    val version: String,
    val summary: String,
)

/** An update the phone started and has not yet seen finish. Lets Companion resume following after the app is killed. */
data class PendingUpdate(val actionId: String, val startedAtMs: Long, val fromVersion: String)

/** Per-host (keyed by the canonical host key) update bookkeeping. Nothing here is a credential. */
interface HermesUpdateStore {
    fun lastCheck(hostKey: String): UpdateCheckRecord?
    fun saveCheck(hostKey: String, record: UpdateCheckRecord)
    /** Forget the last check, e.g. after an update, so the next open asks the host instead of trusting an old answer. */
    fun clearCheck(hostKey: String)
    fun pending(hostKey: String): PendingUpdate?
    fun savePending(hostKey: String, pending: PendingUpdate)
    fun clearPending(hostKey: String)
}

class PrefsHermesUpdateStore(context: Context) : HermesUpdateStore {
    private val prefs = context.applicationContext.getSharedPreferences("companion.update.v1", Context.MODE_PRIVATE)

    private fun str(key: String): String? = try { prefs.getString(key, null) } catch (_: ClassCastException) { null }
    private fun lng(key: String): Long? = try { if (prefs.contains(key)) prefs.getLong(key, 0L) else null } catch (_: ClassCastException) { null }
    private fun int(key: String): Int? = try { if (prefs.contains(key)) prefs.getInt(key, 0) else null } catch (_: ClassCastException) { null }
    private fun bool(key: String): Boolean? = try { if (prefs.contains(key)) prefs.getBoolean(key, false) else null } catch (_: ClassCastException) { null }

    override fun lastCheck(hostKey: String): UpdateCheckRecord? {
        val at = lng("$hostKey.check.at") ?: return null
        return UpdateCheckRecord(
            atMs = at,
            updateAvailable = bool("$hostKey.check.available") ?: false,
            behind = int("$hostKey.check.behind") ?: 0,
            version = str("$hostKey.check.version").orEmpty(),
            summary = str("$hostKey.check.summary").orEmpty(),
        )
    }

    override fun saveCheck(hostKey: String, record: UpdateCheckRecord) {
        prefs.edit()
            .putLong("$hostKey.check.at", record.atMs).putBoolean("$hostKey.check.available", record.updateAvailable)
            .putInt("$hostKey.check.behind", record.behind).putString("$hostKey.check.version", record.version)
            .putString("$hostKey.check.summary", record.summary).apply()
    }

    override fun clearCheck(hostKey: String) {
        prefs.edit().remove("$hostKey.check.at").remove("$hostKey.check.available").remove("$hostKey.check.behind")
            .remove("$hostKey.check.version").remove("$hostKey.check.summary").apply()
    }

    override fun pending(hostKey: String): PendingUpdate? {
        val started = lng("$hostKey.pending.at") ?: return null
        return PendingUpdate(str("$hostKey.pending.id").orEmpty(), started, str("$hostKey.pending.from").orEmpty())
    }

    override fun savePending(hostKey: String, pending: PendingUpdate) {
        prefs.edit().putString("$hostKey.pending.id", pending.actionId).putLong("$hostKey.pending.at", pending.startedAtMs)
            .putString("$hostKey.pending.from", pending.fromVersion).apply()
    }

    override fun clearPending(hostKey: String) {
        prefs.edit().remove("$hostKey.pending.id").remove("$hostKey.pending.at").remove("$hostKey.pending.from").apply()
    }
}
