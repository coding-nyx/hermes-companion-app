package app.hermes.companion.data.remote

import app.hermes.companion.model.DeviceCommand
import app.hermes.companion.model.DeviceResult
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

internal class DeviceSocket(private val http: OkHttpClient) {
    private val opened = AtomicBoolean(false)
    private val helloDone = CompletableDeferred<String>()
    private val gone = CompletableDeferred<Unit>()
    private val json = Json { ignoreUnknownKeys = true }
    private val _commands = MutableSharedFlow<DeviceCommand>(
        extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val commands: SharedFlow<DeviceCommand> = _commands.asSharedFlow()
    private val _calls = MutableSharedFlow<CallLaneEvent>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    /** Incoming-call notices from the host. They carry an invitation id only; the phone fetches the rest over HTTP. */
    val callEvents: SharedFlow<CallLaneEvent> = _calls.asSharedFlow()
    @Volatile var incomingCalls: Boolean = false
        private set
    private val rejected = java.util.concurrent.ConcurrentHashMap<String, String>()
    fun consumeRejection(id: String): String? = rejected.remove(id)
    private val acknowledged = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    fun consumeAcknowledgment(id: String): Boolean = acknowledged.remove(id)

    /** Called after the gateway accepts or rejects a notification, so its sender can retire the delivery without waiting for a poll. */
    @Volatile var onNotificationDisposition: (() -> Unit)? = null

    @Volatile
    var deviceId: String = ""
        private set

    @Volatile
    private var ws: WebSocket? = null

    @Volatile var passiveNotificationStream: Boolean = false
        private set

    @Volatile var passiveTranscriptStream: Boolean = false
        private set

    val isOpen: Boolean get() = opened.get() && ws != null

    suspend fun awaitDisconnect() {
        gone.await()
    }

    suspend fun connect(url: String, protocolHeader: String): String {
        val request = Request.Builder()
            .url(url)
            .header("Sec-WebSocket-Protocol", protocolHeader)
            .build()
        http.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    ws = webSocket
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    handle(text)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    fail(DashboardException("device_ws_failed", t.message ?: "device websocket failed"))
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                    fail(DashboardException("device_ws_$code", reason.ifBlank { "device websocket closing" }))
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    fail(DashboardException("device_ws_$code", reason.ifBlank { "device websocket closed" }))
                }
            },
        )
        return try {
            withTimeout(8_000) { helloDone.await() }
        } catch (t: Throwable) {
            close()
            throw if (t is DashboardException) t else DashboardException("device_hello", t.message ?: "no device hello")
        }
    }

    fun send(result: DeviceResult): Boolean {
        val socket = ws ?: return false
        val error = if (result.ok) "" else
            ""","error":{"code":${q(result.errorCode)},"message":${q(result.errorMessage.ifBlank { result.errorCode })}}"""
        val body = if (result.ok) result.resultJson.ifBlank { "{}" } else "{}"
        val payload =
            """{"type":"mobile.controller.result","command_id":${q(result.commandId)},"ok":${result.ok},"result":$body$error}"""
        return socket.send(payload)
    }

    /** Phone → host event / status frame (notification stream, live meta). */
    fun sendRaw(json: String): Boolean {
        val socket = ws ?: return false
        if (json.isBlank()) return false
        return socket.send(json)
    }

    fun sendEvent(
        event: String,
        deviceId: String,
        profile: String,
        tsMs: Long,
        notificationJson: String,
    ): Boolean {
        val payload =
            """{"type":"mobile.controller.event","event":${q(event)},"device_id":${q(deviceId)},"profile":${q(profile)},"ts_ms":$tsMs,"notification":$notificationJson}"""
        return sendRaw(payload)
    }

    fun sendTranscriptEvent(
        deviceId: String,
        profile: String,
        tsMs: Long,
        transcriptJson: String,
    ): Boolean {
        val payload =
            """{"type":"mobile.controller.event","event":"transcript","device_id":${q(deviceId)},"profile":${q(profile)},"ts_ms":$tsMs,"transcript":$transcriptJson}"""
        return sendRaw(payload)
    }

    fun sendStatus(deviceId: String, fieldsJson: String): Boolean {
        val payload = """{"type":"mobile.controller.status","device_id":${q(deviceId)}$fieldsJson}"""
        return sendRaw(payload)
    }

    fun close() {
        opened.set(false)
        val socket = ws
        ws = null
        fail(DashboardException("device_ws_closed", "device websocket closed"))
        socket?.cancel()
    }

    private fun handle(raw: String) {
        val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return
        val type = obj.str("type")
        when (type) {
            "mobile.controller.hello" -> {
                val features = (obj["server_features"] as? kotlinx.serialization.json.JsonArray)
                    ?.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull }
                    ?.toSet()
                    .orEmpty()
                passiveNotificationStream = "passive_notification_stream_v1" in features && "notification_delivery_ack_v1" in features
                passiveTranscriptStream = "passive_transcript_stream_v1" in features && "transcript_delivery_ack_v1" in features
                incomingCalls = "incoming_calls_v1" in features
                deviceId = obj.str("device_id")
                opened.set(true)
                if (!helloDone.isCompleted) helloDone.complete(deviceId)
            }
            "mobile.controller.event.ack" -> {
                if (opened.get() && obj["accepted"]?.toString() == "true") {
                    val id = obj.str("delivery_id")
                    if (id.length in 1..64) {
                        if (acknowledged.size >= 256) acknowledged.firstOrNull()?.let { acknowledged.remove(it) }
                        acknowledged.add(id)
                        onNotificationDisposition?.invoke()
                    }
                } else if (opened.get() && obj["accepted"]?.toString() == "false") {
                    val id = obj.str("delivery_id")
                    if (id.length in 1..64) {
                        if (rejected.size >= 256) rejected.keys.firstOrNull()?.let { rejected.remove(it) }
                        rejected[id] = obj.str("code").take(64)
                        onNotificationDisposition?.invoke()
                    }
                }
            }
            "companion.call.invite", "companion.call.cancel" -> {
                val id = obj.str("invitation_id")
                if (opened.get() && CallLaneEvent.validId(id)) {
                    _calls.tryEmit(CallLaneEvent(cancel = type == "companion.call.cancel", invitationId = id, expiresAtMs = obj.str("expires_at").toLongOrNull() ?: 0L))
                }
            }
            "mobile.controller.command" -> {
                if (!opened.get()) {
                    deviceId = obj.str("device_id")
                    opened.set(true)
                    if (!helloDone.isCompleted) helloDone.complete(deviceId)
                }
                val id = obj.str("command_id")
                val action = obj.str("action")
                if (id.isBlank() || action.isBlank()) return
                val args = obj["arguments"] as? JsonObject
                _commands.tryEmit(
                    DeviceCommand(
                        commandId = id,
                        action = action,
                        argumentsJson = args?.toString() ?: "{}",
                        toolCallId = obj.str("tool_call_id"),
                        profile = obj.str("profile"),
                        deviceId = obj.str("device_id").ifBlank { deviceId },
                    ),
                )
            }
            "mobile.controller.cancel", "mobile.controller.detach" -> Unit
        }
    }

    private fun fail(error: DashboardException) {
        opened.set(false)
        passiveNotificationStream = false
        passiveTranscriptStream = false
        if (!helloDone.isCompleted) helloDone.completeExceptionally(error)
        if (!gone.isCompleted) gone.complete(Unit)
    }

    private fun JsonObject.str(key: String): String =
        this[key]?.jsonPrimitive?.contentOrNull.orEmpty()

    private fun q(value: String): String = buildString {
        append('"')
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                else -> append(ch)
            }
        }
        append('"')
    }
}

/** A host notice about an invitation. Never carries text: [invitationId] is fetched over authenticated HTTP before anything rings. */
data class CallLaneEvent(val cancel: Boolean, val invitationId: String, val expiresAtMs: Long = 0L) {
    companion object {
        private val ID = Regex("^inv_[0-9a-f]{24}$")
        fun validId(id: String): Boolean = ID.matches(id)
    }
}
