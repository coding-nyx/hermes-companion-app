package app.hermes.companion.data.remote

import app.hermes.companion.domain.CallPolicy
import app.hermes.companion.domain.CallState
import app.hermes.companion.domain.CallTrigger
import app.hermes.companion.domain.HostCallConsent
import app.hermes.companion.domain.QuietHours
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallsApiTest {
    private val id = "inv_" + "a1".repeat(12)
    private fun invitation(extra: String = "") = """{"ok":true,"invitation":{"id":"$id","device_id":"dev_me","profile":"coder","agent":"coder",
        "session_id":"sess-1","reason":"Deploy is blocked","context":"ctx","urgency":"urgent","trigger":"chat","state":"pending",
        "created_at":1000,"expires_at":46000,"ring_seconds":45,"max_call_seconds":1200$extra}}"""

    private fun <T> withApi(block: suspend (CallsApi, MockWebServer, String) -> T): T = runBlocking {
        MockWebServer().use { host ->
            val origin = host.url("/").toString().trimEnd('/')
            val client = DashboardClient().apply { bindOrigin(origin); companionAuth = "dev_me:secret" }
            block(CallsApi(client), host, origin)
        }
    }

    @Test fun fetchesTheInvitationWithTheDeviceCredentialAndParsesIt() = withApi { api, host, origin ->
        host.enqueue(MockResponse().setBody(invitation()))
        val inv = api.fetch(origin, id)!!
        val request = host.takeRequest()
        assertEquals("/companion/calls/$id", request.path)
        assertEquals("Companion dev_me:secret", request.getHeader("Authorization"))
        assertEquals(origin, inv.origin)
        assertEquals("dev_me", inv.deviceId)
        assertEquals(CallTrigger.CHAT, inv.trigger)
        assertEquals(CallState.PENDING, inv.state)
        assertTrue(inv.urgent)
        assertEquals(46000, inv.expiresAtMs)
    }

    @Test fun hostDeadlinesAreShiftedIntoThePhoneClockAndNeverStretchARing() = withApi { _, host, origin ->
        val api = CallsApi(DashboardClient().apply { bindOrigin(origin); companionAuth = "dev_me:secret" }, clock = { 5_000_000L })
        // The host's clock is 20 minutes ahead; the invitation was created 3 s before "now" and rings for 45 s.
        val hostNow = 5_000_000L + 20 * 60_000
        host.enqueue(MockResponse().setBody(invitation().replace("\"created_at\":1000,\"expires_at\":46000",
            "\"created_at\":${hostNow - 3_000},\"expires_at\":${hostNow + 42_000}").replace("\"ok\":true,", "\"ok\":true,\"now\":$hostNow,")))
        val inv = api.fetch(origin, id)!!
        assertEquals(5_000_000L - 3_000, inv.createdAtMs)
        assertEquals(5_000_000L + 42_000, inv.expiresAtMs)
        // A host that claims a far-off deadline cannot make the phone ring past the ring window.
        val stretched = CallsApi.translateClock(inv.copy(expiresAtMs = 5_000_000L + 600_000), 0L, 5_000_000L)
        assertEquals(5_000_000L + 45_000, stretched.expiresAtMs)
    }

    @Test fun anUnknownInvitationIsNullNotAnError() = withApi { api, host, origin ->
        host.enqueue(MockResponse().setResponseCode(404).setBody("""{"ok":false,"error":"not_found"}"""))
        assertNull(api.fetch(origin, id))
    }

    @Test fun malformedOrForgedInvitationsAreRejected() {
        fun parse(text: String) = CallsApi.parseInvitation("http://h", Json.parseToJsonElement(text).jsonObject["invitation"] as? JsonObject)
        assertNull(parse("""{"invitation":null}"""))
        assertNull(parse(invitation().replace(id, "inv_../../x")))
        assertNull(parse(invitation().replace("\"trigger\":\"chat\"", "\"trigger\":\"room\"")))
        assertNull(parse(invitation().replace("\"state\":\"pending\"", "\"state\":\"bogus\"")))
        val clean = parse(invitation().replace("Deploy is blocked", "Hi\\u202e\\nthere ${"x".repeat(400)}"))!!
        assertTrue(clean.reason.length <= 140)
        assertFalse(clean.reason.contains('‮'))
        assertFalse(clean.reason.contains('\n'))
        // The ring window can never exceed what the owner decided, whatever the host says.
        val long = parse(invitation().replace("\"ring_seconds\":45", "\"ring_seconds\":900").replace("\"max_call_seconds\":1200", "\"max_call_seconds\":99999"))!!
        assertEquals(45, long.ringSeconds)
        assertEquals(1200, long.maxCallSeconds)
    }

    @Test fun reportsStateAndTreatsAConflictAsARefusal() = withApi { api, host, origin ->
        host.enqueue(MockResponse().setBody("""{"ok":true,"state":"ringing"}"""))
        assertTrue(api.report(origin, id, "ringing").accepted)
        val request = host.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/companion/calls/$id/state", request.path)
        assertEquals("ringing", Json.parseToJsonElement(request.body.readUtf8()).jsonObject["state"]!!.jsonPrimitive.content)
        host.enqueue(MockResponse().setBody("""{"ok":true,"state":"ringing","duplicate":true}"""))
        assertTrue(api.report(origin, id, "ringing").duplicate)
        host.enqueue(MockResponse().setResponseCode(409).setBody("""{"ok":false,"error":"state_conflict"}"""))
        val conflict = api.report(origin, id, "answered")
        assertFalse(conflict.accepted)
        assertEquals("state_conflict", conflict.conflictState)
    }

    @Test fun policySyncSendsOnlyThisHostsConsentAndTheMasterSwitch() = withApi { api, host, origin ->
        val policy = CallPolicy(
            enabled = true, quiet = QuietHours(true, 1320, 480),
            hosts = mapOf(
                origin to HostCallConsent(setOf("coder"), setOf("daily"), mapOf("coder" to 77L, "writer" to 88L)),
                "http://other:9120" to HostCallConsent(setOf("secret-agent")),
            ),
        )
        host.enqueue(MockResponse().setBody("""{"ok":true,"known_agents":[{"profile":"writer","agent":"Writer","attempts":2}],
            "known_schedules":[{"id":"nightly","profile":"coder","attempts":1,"name":"Nightly report\u202e"}],"paused":[{"profile":"coder","until_ms":9}],"host_enabled":false}"""))
        val view = api.syncPolicy(origin, policy, dndActive = true, utcOffsetMinutes = 330)
        val request = host.takeRequest()
        assertEquals("/companion/calls/policy", request.path)
        assertEquals("Companion dev_me:secret", request.getHeader("Authorization"))
        val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
        assertTrue(body["enabled"]!!.jsonPrimitive.boolean)
        assertEquals(setOf("coder", "writer"), body["agents"]!!.jsonObject.keys)
        assertTrue(body["agents"]!!.jsonObject["coder"]!!.jsonObject["enabled"]!!.jsonPrimitive.boolean)
        assertFalse(body["agents"]!!.jsonObject["writer"]!!.jsonObject["enabled"]!!.jsonPrimitive.boolean)
        assertEquals(88, body["agents"]!!.jsonObject["writer"]!!.jsonObject["pause_cleared_at_ms"]!!.jsonPrimitive.int)
        assertEquals(setOf("daily"), body["schedules"]!!.jsonObject.keys)
        assertEquals("22:00", body["quiet_hours"]!!.jsonObject["start"]!!.jsonPrimitive.content)
        assertEquals(330, body["quiet_hours"]!!.jsonObject["utc_offset_minutes"]!!.jsonPrimitive.int)
        assertTrue(body["dnd_active"]!!.jsonPrimitive.boolean)
        assertFalse(body.toString().contains("secret-agent"))
        assertEquals(listOf("writer"), view.knownAgents.map { it.profile })
        assertEquals("nightly", view.knownSchedules.single().id)
        assertEquals("Nightly report", view.knownSchedules.single().name)
        assertEquals(9L, view.pausedAgents["coder"])
        assertFalse(view.hostEnabled)
    }

    @Test fun testCallAndPushRegistration() = withApi { api, host, origin ->
        host.enqueue(MockResponse().setBody(invitation()))
        assertEquals(id, api.requestTest(origin))
        assertEquals("/companion/calls/test", host.takeRequest().path)
        host.enqueue(MockResponse().setBody("""{"ok":true}"""))
        api.registerPush(origin, "https://ntfy.example/upabc")
        val registered = Json.parseToJsonElement(host.takeRequest().body.readUtf8()).jsonObject
        assertEquals("unifiedpush", registered["kind"]!!.jsonPrimitive.content)
        host.enqueue(MockResponse().setBody("""{"ok":true}"""))
        api.registerPush(origin, null)
        assertEquals("""{"kind":"none"}""", host.takeRequest().body.readUtf8())
    }

    @Test fun laneNoticesCarryOnlyAnIdAndAreValidated() {
        val socket = DeviceSocket(OkHttpClient())
        fun frame(json: String) = socket.javaClass.getDeclaredMethod("handle", String::class.java).apply { isAccessible = true }.invoke(socket, json)
        frame("""{"type":"mobile.controller.hello","device_id":"d","server_features":["incoming_calls_v1"]}""")
        assertTrue(socket.incomingCalls)
        val seen = mutableListOf<CallLaneEvent>()
        val job = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch { socket.callEvents.collect { seen += it } }
        frame("""{"type":"companion.call.invite","invitation_id":"$id","device_id":"d","expires_at":46000}""")
        frame("""{"type":"companion.call.cancel","invitation_id":"$id"}""")
        frame("""{"type":"companion.call.invite","invitation_id":"../etc/passwd"}""")
        job.cancel()
        assertEquals(listOf(false, true), seen.map { it.cancel })
        assertEquals(46000, seen.first().expiresAtMs)
    }

    @Test fun anOldHostDoesNotAdvertiseCalls() {
        val socket = DeviceSocket(OkHttpClient())
        socket.javaClass.getDeclaredMethod("handle", String::class.java).apply { isAccessible = true }
            .invoke(socket, """{"type":"mobile.controller.hello","device_id":"d","server_features":["passive_notification_stream_v1"]}""")
        assertFalse(socket.incomingCalls)
    }
}
