package app.hermes.companion.data.remote

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

/**
 * Hermes fences every session write (delete, rename, pin, archive) with the revision and runtime
 * generation the writer last saw. A write that carries none of it is refused with a 409
 * "client_upgrade_required"; one that carries only part of it with "mutation_identity_required".
 * The values come from `GET /api/sessions/{id}/mutation-snapshot`.
 */
internal class SessionFence(val revision: Long, val generation: JsonPrimitive?) {
    /** Query parameters for a DELETE. */
    fun query(requestId: String): Map<String, String> = buildMap {
        put("request_id", requestId)
        put("expected_revision", revision.toString())
        generation?.let { put("expected_generation", it.content) }
    }

    /** JSON object members for a PATCH body, keeping the generation's own JSON type. */
    fun bodyFields(requestId: String): String = buildString {
        append("\"request_id\":").append(JsonPrimitive(requestId))
        append(",\"expected_revision\":").append(revision)
        generation?.let { append(",\"expected_generation\":").append(it) }
    }
}

/** What the host's mutation snapshot says about a session. */
internal sealed interface FenceRead {
    /** The host has no snapshot route (an older Hermes): write without a fence, as before. */
    object Unsupported : FenceRead

    /** The session is already gone on the host. */
    object Absent : FenceRead

    class Present(val fence: SessionFence) : FenceRead

    companion object {
        fun parse(body: String): FenceRead {
            val obj = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return Unsupported
            if ((obj["exists"] as? JsonPrimitive)?.booleanOrNull == false) return Absent
            val revision = (obj["runtime_revision"] as? JsonPrimitive)?.longOrNull ?: return Unsupported
            val generation = (obj["runtime_generation"] as? JsonPrimitive)?.takeUnless { it is JsonNull }
            return Present(SessionFence(revision, generation))
        }
    }
}

/**
 * A write whose outcome is unknown (the connection dropped, the call was cancelled, the host answered 5xx).
 * The host keeps a receipt per request id, so replaying exactly the same request is safe even if the first
 * one committed. It must be the same id, fence and payload; a changed payload under one id is refused.
 */
internal class PendingWrites(
    private val now: () -> Long = System::currentTimeMillis,
    private val ttlMs: Long = 10 * 60_000L,
    private val max: Int = 32,
) {
    class Entry(val requestId: String, val fence: SessionFence, val at: Long)

    private val entries = LinkedHashMap<String, Entry>()

    /** Removes and returns the entry; the caller either completes it or remembers it again. */
    @Synchronized
    fun take(key: String): Entry? = entries.remove(key)?.takeIf { now() - it.at <= ttlMs }

    @Synchronized
    fun remember(key: String, requestId: String, fence: SessionFence) {
        entries.remove(key)
        entries[key] = Entry(requestId, fence, now())
        while (entries.size > max) entries.remove(entries.keys.first())
    }
}

/**
 * The host's refusals in plain words. The raw detail stays on [DashboardException.rawDetail] for
 * diagnostics; the message is what the person reads.
 */
internal object SessionWriteErrors {
    const val OUT_OF_SYNC = "Companion and this Hermes host are on different versions. Update the app."
    const val BUSY = "This chat is busy right now. Try again in a moment."
    const val CHANGED = "This chat changed on the host. Pull down to refresh, then try again."
    const val FORBIDDEN = "You don't have permission to change this chat."
    const val GONE = "This chat no longer exists on the host. Pull down to refresh."
    const val REJECTED = "The host didn't accept that change. Pull down to refresh, then try again."
    const val UNAVAILABLE = "The host is busy. Try again in a moment."

    private fun detail(e: DashboardException) = e.message.orEmpty()
    private fun outOfSync(e: DashboardException) =
        "client_upgrade_required" in detail(e) || "mutation_identity_required" in detail(e)
    private fun busy(e: DashboardException) = "session_busy" in detail(e)

    /** A 409 that means "your fence is stale": worth one re-read and retry. Never an upgrade or busy refusal. */
    fun isConflict(e: DashboardException) = e.code == "http_409" && !outOfSync(e) && !busy(e)

    fun plain(e: DashboardException): DashboardException {
        if (e.rawDetail != null) return e
        val text = when (e.code) {
            "http_409" -> when {
                outOfSync(e) -> OUT_OF_SYNC
                busy(e) -> BUSY
                else -> CHANGED
            }
            "http_403" -> FORBIDDEN
            "http_404" -> GONE
            "http_400" -> REJECTED
            "http_502", "http_503", "http_504" -> UNAVAILABLE
            else -> return e
        }
        return DashboardException(e.code, text, rawDetail = e.message)
    }
}
