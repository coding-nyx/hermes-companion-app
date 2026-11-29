package app.hermes.companion.data.remote

import app.hermes.companion.domain.CallGuard
import app.hermes.companion.domain.CallInvitation
import app.hermes.companion.domain.CallPolicy
import app.hermes.companion.domain.CallState
import app.hermes.companion.domain.CallTrigger
import app.hermes.companion.domain.IncomingCallLimits
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** What the host answered to a state report. */
data class CallReport(val accepted: Boolean, val duplicate: Boolean = false, val conflictState: String = "")

/** What the host knows that the phone can offer a switch for. */
data class HostCallView(
    val knownAgents: List<KnownAgent> = emptyList(),
    val knownSchedules: List<KnownSchedule> = emptyList(),
    val pausedAgents: Map<String, Long> = emptyMap(),
    val hostEnabled: Boolean = true,
)

data class KnownAgent(val profile: String, val agent: String, val attempts: Int)
data class KnownSchedule(val id: String, val profile: String, val attempts: Int, val name: String = "")

/** Incoming-call routes of the host relay (docs/protocol/calls.md). Every call is device-authenticated by [DashboardClient]. */
class CallsApi(private val client: DashboardClient, private val clock: () -> Long = System::currentTimeMillis) {
    private val json = Json { ignoreUnknownKeys = true }

    /** The invitation as the host confirms it, or null when the host does not know it for this phone. */
    suspend fun fetch(origin: String, id: String): CallInvitation? {
        val body = try { client.callsGet(origin, "/$id") } catch (e: DashboardException) {
            if (e.code == "http_404" || e.code == "http_403") return null
            throw e
        }
        val root = json.parseToJsonElement(body).jsonObject
        val parsed = parseInvitation(origin, root["invitation"] as? JsonObject) ?: return null
        return translateClock(parsed, root.long("now"), clock())
    }

    suspend fun report(origin: String, id: String, state: String, reason: String = "", endedAtMs: Long? = null, durationS: Int? = null): CallReport {
        val payload = buildJsonObject {
            put("state", state)
            if (reason.isNotBlank()) put("reason", reason.take(40))
            if (endedAtMs != null) put("ended_at_ms", endedAtMs)
            if (durationS != null) put("duration_s", durationS)
        }.toString()
        return try {
            val obj = json.parseToJsonElement(client.callsPost(origin, "/$id/state", payload)).jsonObject
            CallReport(true, duplicate = (obj["duplicate"] as? JsonPrimitive)?.booleanOrNull == true)
        } catch (e: DashboardException) {
            if (e.code == "http_409") CallReport(false, conflictState = e.message.orEmpty()) else throw e
        }
    }

    /** Writes the phone's consent. Only this device-authenticated route can; the host never changes it. */
    suspend fun syncPolicy(origin: String, policy: CallPolicy, dndActive: Boolean, utcOffsetMinutes: Int): HostCallView {
        val consent = policy.consentFor(origin)
        val payload = buildJsonObject {
            put("version", 1)
            put("enabled", policy.enabled)
            putJsonObject("agents") {
                for (name in consent.agents) putJsonObject(name) {
                    put("enabled", true)
                    consent.pauseClearedAtMs[name]?.let { put("pause_cleared_at_ms", it) }
                }
                // A cleared pause must reach the host even when the agent switch is off.
                for ((name, at) in consent.pauseClearedAtMs) if (name !in consent.agents) putJsonObject(name) {
                    put("enabled", false)
                    put("pause_cleared_at_ms", at)
                }
            }
            putJsonObject("schedules") { for (id in consent.schedules) putJsonObject(id) { put("enabled", true) } }
            putJsonObject("quiet_hours") {
                put("enabled", policy.quiet.enabled)
                put("start", policy.quiet.startText())
                put("end", policy.quiet.endText())
                put("utc_offset_minutes", utcOffsetMinutes)
            }
            put("dnd_active", dndActive)
        }.toString()
        return parseHostView(client.callsPost(origin, "/policy", payload))
    }

    suspend fun hostView(origin: String): HostCallView = parseHostView(client.callsGet(origin, "/policy"))

    /** Asks the host to ring this phone once, to see what a call looks like. Returns the invitation id. */
    suspend fun requestTest(origin: String): String {
        val obj = json.parseToJsonElement(client.callsPost(origin, "/test", "{}")).jsonObject
        return ((obj["invitation"] as? JsonObject)?.get("id") as? JsonPrimitive)?.contentOrNull.orEmpty()
    }

    /** Registers (or with null clears) the UnifiedPush endpoint the host may post invitation ids to. */
    suspend fun registerPush(origin: String, endpoint: String?) {
        val payload = if (endpoint == null) """{"kind":"none"}""" else buildJsonObject { put("kind", "unifiedpush"); put("endpoint", endpoint) }.toString()
        client.callsPost(origin, "/push", payload)
    }

    private fun parseHostView(body: String): HostCallView {
        val obj = json.parseToJsonElement(body).jsonObject
        return HostCallView(
            knownAgents = (obj["known_agents"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.mapNotNull { row ->
                val profile = row.str("profile").ifBlank { return@mapNotNull null }
                KnownAgent(profile, row.str("agent").ifBlank { profile }, row.long("attempts").toInt())
            },
            knownSchedules = (obj["known_schedules"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.mapNotNull { row ->
                val id = row.str("id").ifBlank { return@mapNotNull null }
                KnownSchedule(id, row.str("profile"), row.long("attempts").toInt(), CallGuard.clean(row.str("name"), 60))
            },
            pausedAgents = (obj["paused"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.mapNotNull { row ->
                row.str("profile").ifBlank { null }?.let { it to row.long("until_ms") }
            }.toMap(),
            hostEnabled = (obj["host_enabled"] as? JsonPrimitive)?.booleanOrNull != false,
        )
    }

    companion object {
        /**
         * The host's deadlines are on its clock. Shift them by the difference between the clocks when it told us its time,
         * and never let a ring outlast [CallInvitation.ringSeconds] from now, so a skewed clock cannot stretch it.
         */
        fun translateClock(invitation: CallInvitation, hostNowMs: Long, phoneNowMs: Long): CallInvitation {
            val skew = if (hostNowMs > 0) hostNowMs - phoneNowMs else 0L
            val expires = minOf(invitation.expiresAtMs - skew, phoneNowMs + invitation.ringSeconds * 1000L)
            return invitation.copy(createdAtMs = invitation.createdAtMs - skew, expiresAtMs = expires)
        }

        /** Validates and bounds everything the host sent. Display text is cleaned: it is untrusted. */
        fun parseInvitation(origin: String, obj: JsonObject?): CallInvitation? {
            obj ?: return null
            val id = obj.str("id")
            if (!CallLaneEvent.validId(id)) return null
            val trigger = CallTrigger.parse(obj.str("trigger")) ?: return null
            val state = CallState.parse(obj.str("state")) ?: return null
            val profile = CallGuard.clean(obj.str("profile"), 64)
            return CallInvitation(
                id = id,
                origin = origin,
                deviceId = obj.str("device_id"),
                profile = profile,
                agent = CallGuard.clean(obj.str("agent"), 40).ifBlank { profile },
                sessionId = CallGuard.clean(obj.str("session_id"), 128),
                reason = CallGuard.clean(obj.str("reason"), IncomingCallLimits.REASON_MAX),
                context = CallGuard.clean(obj.str("context"), 1000),
                urgent = obj.str("urgency") == "urgent",
                trigger = trigger,
                scheduleId = CallGuard.clean(obj.str("schedule_id"), 128),
                state = state,
                createdAtMs = obj.long("created_at"),
                expiresAtMs = obj.long("expires_at"),
                ringSeconds = obj.long("ring_seconds").toInt().coerceIn(15, IncomingCallLimits.RING_SECONDS),
                maxCallSeconds = obj.long("max_call_seconds").toInt().coerceIn(60, IncomingCallLimits.MAX_CALL_SECONDS),
            )
        }

        private fun JsonObject.str(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
        private fun JsonObject.long(key: String): Long = (this[key] as? JsonPrimitive)?.longOrNull ?: 0L
        private fun JsonElement?.orEmpty(): List<JsonElement> = (this as? JsonArray)?.toList().orEmpty()
    }
}
