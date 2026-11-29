package app.hermes.companion.calls

import android.content.Context
import android.content.SharedPreferences
import app.hermes.companion.data.remote.HostCallView
import app.hermes.companion.domain.CallPolicy
import app.hermes.companion.domain.CallInvitation
import app.hermes.companion.domain.CallRecord
import app.hermes.companion.domain.CallState
import app.hermes.companion.domain.CallTrigger
import app.hermes.companion.domain.HostCallConsent
import app.hermes.companion.domain.IncomingCallLimits
import app.hermes.companion.domain.QuietHours
import org.json.JSONArray
import org.json.JSONObject

/**
 * Everything the phone decides about incoming calls: consent (off by default), quiet hours, the history that
 * feeds the limits, and the push settings. It lives only here. No host response, push or invitation writes it.
 */
class CallsStore(private val prefs: SharedPreferences) {
    constructor(context: Context) : this(context.getSharedPreferences("companion.calls", Context.MODE_PRIVATE))

    private val lock = Any()

    fun policy(): CallPolicy = synchronized(lock) {
        val hosts = prefs.getString(HOSTS, null)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()
        CallPolicy(
            enabled = prefs.getBoolean(ENABLED, false),
            quiet = QuietHours(
                enabled = prefs.getBoolean(QUIET_ON, true),
                startMinute = prefs.getInt(QUIET_START, IncomingCallLimits.DEFAULT_QUIET_START),
                endMinute = prefs.getInt(QUIET_END, IncomingCallLimits.DEFAULT_QUIET_END),
            ),
            hosts = hosts.keys().asSequence().associateWith { origin ->
                val row = hosts.optJSONObject(origin) ?: JSONObject()
                HostCallConsent(
                    agents = row.optJSONArray("agents").strings(),
                    schedules = row.optJSONArray("schedules").strings(),
                    pauseClearedAtMs = row.optJSONObject("cleared")?.let { cleared -> cleared.keys().asSequence().associateWith { cleared.optLong(it) } }.orEmpty(),
                )
            },
        )
    }

    fun setEnabled(on: Boolean) = synchronized(lock) { prefs.edit().putBoolean(ENABLED, on).apply() }

    fun setQuiet(quiet: QuietHours) = synchronized(lock) {
        prefs.edit().putBoolean(QUIET_ON, quiet.enabled).putInt(QUIET_START, quiet.startMinute).putInt(QUIET_END, quiet.endMinute).apply()
    }

    /** Per-agent switch. Turning an agent on also clears any pause on it: the user re-enabled it. */
    fun setAgent(origin: String, profile: String, on: Boolean, nowMs: Long) = editHost(origin) { consent ->
        consent.copy(
            agents = if (on) consent.agents + profile else consent.agents - profile,
            pauseClearedAtMs = if (on) consent.pauseClearedAtMs + (profile to nowMs) else consent.pauseClearedAtMs,
        )
    }

    fun clearPause(origin: String, profile: String, nowMs: Long) = editHost(origin) { it.copy(pauseClearedAtMs = it.pauseClearedAtMs + (profile to nowMs)) }

    fun setSchedule(origin: String, id: String, on: Boolean) = editHost(origin) { it.copy(schedules = if (on) it.schedules + id else it.schedules - id) }

    private fun editHost(origin: String, change: (HostCallConsent) -> HostCallConsent) = synchronized(lock) {
        val all = prefs.getString(HOSTS, null)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()
        val row = all.optJSONObject(origin) ?: JSONObject()
        val before = HostCallConsent(
            row.optJSONArray("agents").strings(), row.optJSONArray("schedules").strings(),
            row.optJSONObject("cleared")?.let { c -> c.keys().asSequence().associateWith { c.optLong(it) } }.orEmpty(),
        )
        val after = change(before)
        all.put(origin, JSONObject().put("agents", JSONArray(after.agents.sorted())).put("schedules", JSONArray(after.schedules.sorted()))
            .put("cleared", JSONObject(after.pauseClearedAtMs.mapValues { it.value })))
        prefs.edit().putString(HOSTS, all.toString()).apply()
    }

    // ---- history -----------------------------------------------------------------------------------

    fun history(): List<CallRecord> = synchronized(lock) {
        val rows = prefs.getString(HISTORY, null)?.let { runCatching { JSONArray(it) }.getOrNull() } ?: return emptyList()
        (0 until rows.length()).mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: return@mapNotNull null
            CallRecord(
                id = row.optString("id"), origin = row.optString("origin"), profile = row.optString("profile"),
                agent = row.optString("agent"), reason = row.optString("reason"),
                trigger = CallTrigger.parse(row.optString("trigger")) ?: CallTrigger.CHAT,
                atMs = row.optLong("at"), outcome = row.optString("outcome"), detail = row.optString("detail"),
                rang = row.optBoolean("rang", true),
            )
        }
    }

    /** Adds or updates one record (by id) and keeps the newest [IncomingCallLimits.HISTORY_KEEP]. */
    fun record(record: CallRecord) = synchronized(lock) {
        val all = (history().filter { it.id != record.id } + record).sortedByDescending { it.atMs }.take(IncomingCallLimits.HISTORY_KEEP)
        val rows = JSONArray()
        for (r in all) rows.put(JSONObject().put("id", r.id).put("origin", r.origin).put("profile", r.profile).put("agent", r.agent)
            .put("reason", r.reason).put("trigger", r.trigger.wire).put("at", r.atMs).put("outcome", r.outcome)
            .put("detail", r.detail).put("rang", r.rang))
        prefs.edit().putString(HISTORY, rows.toString()).apply()
    }

    fun clearHistory() = synchronized(lock) { prefs.edit().remove(HISTORY).apply() }

    // ---- what the hosts told us (agents and schedules we may offer a switch for) ---------------------

    fun hostView(origin: String): HostCallView? = synchronized(lock) { views[origin] }
    fun setHostView(origin: String, view: HostCallView) = synchronized(lock) { views[origin] = view }
    private val views = HashMap<String, HostCallView>()

    // ---- push -----------------------------------------------------------------------------------------

    /** The self-hosted ntfy server the push endpoint must live on. Empty (the default) means no call push. */
    var pushServer: String
        get() = prefs.getString(PUSH_SERVER, "").orEmpty()
        set(value) { prefs.edit().putString(PUSH_SERVER, value.trim().trimEnd('/')).apply() }

    var pushEndpoint: String
        get() = prefs.getString(PUSH_ENDPOINT, "").orEmpty()
        set(value) { prefs.edit().putString(PUSH_ENDPOINT, value).apply() }

    // ---- per-invitation nonces ------------------------------------------------------------------------
    // The Answer and Decline buttons of a ring carry a nonce stored here with the invitation, not one tied to the process:
    // they keep working after Android restarts the app, and still can't be forged by another app or replayed once the call is over.

    /** A fresh random nonce for [invitationId]; only the newest [NONCES_KEPT] are kept. */
    fun issueNonce(invitationId: String): String = synchronized(lock) {
        val bytes = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
        val nonce = bytes.joinToString("") { "%02x".format(it) }
        val all = nonces().also { it.remove(invitationId); it.put(invitationId, nonce) }
        while (all.length() > NONCES_KEPT) all.remove(all.keys().next())
        prefs.edit().putString(NONCES, all.toString()).apply()
        nonce
    }

    fun nonceValid(invitationId: String, given: String?): Boolean = synchronized(lock) {
        val stored = nonces().optString(invitationId, "")
        stored.isNotEmpty() && !given.isNullOrEmpty() && java.security.MessageDigest.isEqual(stored.toByteArray(), given.toByteArray())
    }

    /** The call is over (answered, declined, missed, cancelled): its buttons stop working and its saved snapshot goes. */
    fun revokeNonce(invitationId: String) = synchronized(lock) {
        val all = nonces()
        if (all.has(invitationId)) { all.remove(invitationId); prefs.edit().putString(NONCES, all.toString()).apply() }
        val rings = rings()
        if (rings.has(invitationId)) { rings.remove(invitationId); prefs.edit().putString(RINGS, rings.toString()).apply() }
    }

    // ---- what was ringing, kept so a cold Decline, miss or Answer after a restart is still counted ----------------------

    /** Remembers the ringing invitation (its own fields only) until the call is over. */
    fun rememberRing(invitation: CallInvitation) = synchronized(lock) {
        val rings = rings().also { it.put(invitation.id, invitationJson(invitation)) }
        while (rings.length() > NONCES_KEPT) rings.remove(rings.keys().next())
        prefs.edit().putString(RINGS, rings.toString()).apply()
    }

    fun ringSnapshot(id: String): CallInvitation? = synchronized(lock) { rings().optJSONObject(id)?.let(::invitationFrom) }

    /** Rings that never reached an outcome (the process died while they rang). */
    fun unfinishedRings(): List<CallInvitation> = synchronized(lock) {
        val rings = rings(); rings.keys().asSequence().mapNotNull { rings.optJSONObject(it)?.let(::invitationFrom) }.toList()
    }

    /** The call that was answered and may still be running; cleared when it ends. */
    fun setAnswered(invitation: CallInvitation?, startedAtMs: Long = 0L) = synchronized(lock) {
        if (invitation == null) prefs.edit().remove(ANSWERED).apply()
        else prefs.edit().putString(ANSWERED, invitationJson(invitation).put("started_at", startedAtMs).toString()).apply()
    }

    fun answeredSnapshot(): Pair<CallInvitation, Long>? = synchronized(lock) {
        prefs.getString(ANSWERED, null)?.let { runCatching { JSONObject(it) }.getOrNull() }?.let { row -> invitationFrom(row)?.let { it to row.optLong("started_at") } }
    }

    private fun rings(): JSONObject = prefs.getString(RINGS, null)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()

    private fun invitationJson(i: CallInvitation) = JSONObject().put("id", i.id).put("origin", i.origin).put("device_id", i.deviceId).put("profile", i.profile)
        .put("agent", i.agent).put("session_id", i.sessionId).put("reason", i.reason).put("context", i.context).put("urgent", i.urgent)
        .put("trigger", i.trigger.wire).put("schedule_id", i.scheduleId).put("created_at", i.createdAtMs).put("expires_at", i.expiresAtMs)
        .put("ring_seconds", i.ringSeconds).put("max_call_seconds", i.maxCallSeconds)

    private fun invitationFrom(row: JSONObject): CallInvitation? {
        val trigger = CallTrigger.parse(row.optString("trigger")) ?: return null
        val id = row.optString("id").takeIf { it.startsWith("inv_") } ?: return null
        return CallInvitation(id, row.optString("origin"), row.optString("device_id"), row.optString("profile"), row.optString("agent"),
            row.optString("session_id"), row.optString("reason"), row.optString("context"), row.optBoolean("urgent"), trigger,
            row.optString("schedule_id"), CallState.PENDING, row.optLong("created_at"), row.optLong("expires_at"),
            row.optInt("ring_seconds", IncomingCallLimits.RING_SECONDS), row.optInt("max_call_seconds", IncomingCallLimits.MAX_CALL_SECONDS))
    }

    private fun nonces(): JSONObject = prefs.getString(NONCES, null)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()

    /** Invitation ids already handled, so the same ring from the lane and from push shows once. */
    fun markHandled(id: String): Boolean = synchronized(lock) {
        val seen = prefs.getString(HANDLED, "").orEmpty().split(',').filter { it.isNotBlank() }
        if (id in seen) return false
        prefs.edit().putString(HANDLED, (seen + id).takeLast(64).joinToString(",")).apply()
        true
    }

    private fun JSONArray?.strings(): Set<String> = this?.let { a -> (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() }.toSet() }.orEmpty()

    private companion object {
        const val ENABLED = "enabled"
        const val QUIET_ON = "quiet_on"
        const val QUIET_START = "quiet_start"
        const val QUIET_END = "quiet_end"
        const val HOSTS = "hosts"
        const val HISTORY = "history"
        const val PUSH_SERVER = "push_server"
        const val PUSH_ENDPOINT = "push_endpoint"
        const val HANDLED = "handled"
        const val NONCES = "nonces"
        const val RINGS = "rings"
        const val ANSWERED = "answered"
        const val NONCES_KEPT = 8
    }
}
