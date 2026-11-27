package app.hermes.companion.data.remote

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

/**
 * Hermes fences every session write (delete, rename, pin, archive) with the revision and runtime
 * generation the writer last saw. A write that carries none of it is refused with a 409
 * "client_upgrade_required"; one that carries only part of it with "mutation_identity_required".
 * Both values are integers on the host, and are sent as plain numbers on query and body alike.
 */
internal class SessionFence(val revision: Long, val generation: Long?) {
    /** Query parameters for a DELETE. */
    fun query(requestId: String): Map<String, String> = buildMap {
        put("request_id", requestId)
        put("expected_revision", revision.toString())
        generation?.let { put("expected_generation", it.toString()) }
    }

    /** JSON object members for a PATCH body. */
    fun bodyFields(requestId: String): String = buildString {
        append("\"request_id\":").append(JsonPrimitive(requestId))
        append(",\"expected_revision\":").append(revision)
        generation?.let { append(",\"expected_generation\":").append(it) }
    }

    fun sameAs(other: SessionFence) = revision == other.revision && generation == other.generation
}

/** What the host's mutation snapshot says about a session. */
internal sealed interface FenceRead {
    /** The host has no snapshot route (an older Hermes): write without a fence, as before. */
    object Unsupported : FenceRead

    /** The session is already gone on the host. */
    object Absent : FenceRead

    class Present(val fence: SessionFence) : FenceRead

    companion object {
        /** Null when the body is not a usable snapshot (HTML from a proxy, a 200 without a revision, ...). */
        fun parse(body: String): FenceRead? {
            val obj = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
            if ((obj["exists"] as? JsonPrimitive)?.booleanOrNull == false) return Absent
            val revision = (obj["runtime_revision"] as? JsonPrimitive)?.longOrNull ?: return null
            val generation = (obj["runtime_generation"] as? JsonPrimitive)?.let { it.longOrNull ?: it.contentOrNull?.toLongOrNull() }
            return Present(SessionFence(revision, generation))
        }

        /** Only the host's own route-missing answer means "older Hermes". Anything else is a failure, never a fallback. */
        fun routeMissing(e: DashboardException): Boolean {
            val text = e.message.orEmpty().trim()
            return (e.code == "http_404" && text.equals("Not Found", ignoreCase = true)) ||
                (e.code == "http_405" && text.equals("Method Not Allowed", ignoreCase = true))
        }
    }
}

/**
 * A write whose outcome is unknown (the connection dropped, the call was cancelled, the host answered 5xx).
 * The host keeps a receipt per request id, so replaying exactly the same request is safe. An entry is only
 * replayed while the session's live fence still equals the one it was sent under; once anything else has
 * changed the session, a stale id would be answered from an old receipt and silently apply nothing.
 * Entries live per session so any success can drop them all. The time limit runs from the first failure.
 */
internal class PendingWrites(
    private val now: () -> Long = System::currentTimeMillis,
    private val ttlMs: Long = 10 * 60_000L,
    private val max: Int = 32,
) {
    class Entry(val requestId: String, val fence: SessionFence, val firstFailureAt: Long)

    private val entries = LinkedHashMap<String, MutableMap<String, Entry>>()

    /** The request id to reuse for this operation, or null (then mint a new one). Always removes the entry. */
    @Synchronized
    fun take(session: String, operation: String, live: SessionFence): String? {
        val bucket = entries[session] ?: return null
        val entry = bucket.remove(operation)
        if (bucket.isEmpty()) entries.remove(session)
        return entry?.takeIf { now() - it.firstFailureAt <= ttlMs && it.fence.sameAs(live) }?.requestId
    }

    @Synchronized
    fun remember(session: String, operation: String, requestId: String, fence: SessionFence) {
        val bucket = entries.getOrPut(session) { LinkedHashMap() }
        val first = bucket[operation]?.takeIf { it.requestId == requestId }?.firstFailureAt ?: now()
        bucket[operation] = Entry(requestId, fence, first)
        while (entries.values.sumOf { it.size } > max) entries.remove(entries.keys.first())
    }

    /** Any successful write to the session makes every earlier uncertain request obsolete. */
    @Synchronized
    fun clear(session: String) {
        entries.remove(session)
    }

    @Synchronized
    fun size(): Int = entries.values.sumOf { it.size }
}

/**
 * The host's refusals in plain words. The raw detail stays on [DashboardException.rawDetail] for
 * diagnostics; the message is what the person reads. Nothing here ever shows an address, request id,
 * revision or status code.
 */
internal object SessionWriteErrors {
    const val OUT_OF_SYNC = "Companion and this Hermes host are on different versions. Update the app."
    const val BUSY = "This chat is busy right now. Try again in a moment."
    const val STILL_WORKING = "Hermes is still working on this chat. Try again in a moment."
    const val ADMISSION = "This change was already sent with different details. Try again."
    const val CHANGED = "This chat changed on the host. Pull down to refresh, then try again."
    const val FORBIDDEN = "You don't have permission to change this chat."
    const val SIGN_IN = "Sign in to this host again, then try again."
    const val GONE = "This chat no longer exists on the host. Pull down to refresh."
    const val COULDNT = "The host couldn't change this chat. Pull down to refresh, then try again."
    const val REJECTED = "The host didn't accept that change. Pull down to refresh, then try again."
    const val UNAVAILABLE = "The host is busy. Try again in a moment."
    const val UNREACHABLE = "Couldn't reach Hermes. Try again."
    const val GENERIC = "Hermes couldn't make that change. Try again."

    /** The host's own stale-fence reasons: the only 409s worth one re-read and retry. */
    private val STALE = listOf("revision_conflict", "stale_generation", "stale_epoch")

    private fun detail(e: DashboardException) = e.message.orEmpty()
    private fun outOfSync(e: DashboardException) =
        "client_upgrade_required" in detail(e) || "mutation_identity_required" in detail(e)
    private fun busy(e: DashboardException) = "session_busy" in detail(e)

    /** True for the host's busy refusal, before or after it was put in plain words. */
    fun isBusy(e: DashboardException) = e.code == "http_409" && (busy(e) || "session_busy" in e.rawDetail.orEmpty())

    fun isConflict(e: DashboardException) = e.code == "http_409" && STALE.any { it in detail(e) }

    fun unreachable(cause: String) = DashboardException("host_unreachable", UNREACHABLE, rawDetail = cause)

    /** Host text that is safe to show: no control characters, no addresses, bounded length. Null when nothing is left. */
    fun sanitized(text: String): String? {
        val cleaned = text.map { if (it.isISOControl()) ' ' else it }.joinToString("").replace(Regex("""\s+"""), " ").trim().take(160)
        if (cleaned.isBlank() || "://" in cleaned || "/api/" in cleaned || cleaned.startsWith("http ")) return null
        return cleaned
    }

    fun plain(e: DashboardException): DashboardException {
        if (e.rawDetail != null) return e
        val text = when (e.code) {
            "http_409" -> when {
                outOfSync(e) -> OUT_OF_SYNC
                busy(e) -> BUSY
                "unknown_execution" in detail(e) || "runtime_coordination_required" in detail(e) -> STILL_WORKING
                "admission_conflict" in detail(e) -> ADMISSION
                else -> CHANGED
            }
            "http_401" -> SIGN_IN
            "http_403" -> FORBIDDEN
            "http_404" -> COULDNT
            // A 400 other than the generic invalid_params carries the host's own sentence (a title that is too long).
            "http_400" -> if (detail(e).trim() == "invalid_params") REJECTED else sanitized(detail(e)) ?: REJECTED
            "http_502", "http_503", "http_504" -> UNAVAILABLE
            else -> if (e.code.startsWith("http_")) GENERIC else return e
        }
        return DashboardException(e.code, text, rawDetail = e.message)
    }
}
