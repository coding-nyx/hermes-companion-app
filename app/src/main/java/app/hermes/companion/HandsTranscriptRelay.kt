package app.hermes.companion

import app.hermes.companion.data.local.DeviceCredStore
import app.hermes.companion.data.local.QueuedTranscript
import app.hermes.companion.data.local.StickyStore
import app.hermes.companion.data.local.TranscriptOutboxStore
import app.hermes.companion.data.remote.HostClientPool
import app.hermes.hands.client.HandsClient
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * Polls Hands for completed passive transcript deliveries, persists them in an encrypted
 * outbox before forwarding over the device lane, acknowledges Hands only after gateway
 * acceptance/rejection, and never routes outside the explicitly pinned gateway+profile.
 */
class HandsTranscriptRelay internal constructor(
    private val status: suspend (controllerId: String) -> JSONObject?,
    private val pull: suspend (afterCursor: Long, limit: Int, controllerId: String) -> JSONObject?,
    private val ack: suspend (ids: List<String>, controllerId: String) -> Boolean,
    private val handsConnected: () -> Boolean,
    private val handsPrivacyActive: () -> Boolean,
    private val route: () -> Route?,
    private val outbox: Outbox,
    private val scope: CoroutineScope,
    private val onStatus: (TranscriptStreamStatus) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    private val pollDelayMs: suspend (Long) -> Unit = { delay(it) },
) {
    data class Route(
        val origin: String,
        val profile: String,
        val deviceId: String,
        val credDigest: String,
        val consentVersion: Long,
    ) {
        val controllerId: String get() = HandsClient.controllerId(deviceLaneKey(origin), profile)
    }

    data class TranscriptStreamStatus(
        val enabled: Boolean = false,
        val detail: String = "off",
        val includeCalls: Boolean = true,
        val retentionHours: Int = 24,
        val paused: Boolean = false,
        val message: String = "Off",
        val lastAgeMs: Long? = null,
    )

    interface Outbox {
        fun pending(): List<QueuedTranscript>
        fun enqueue(item: QueuedTranscript): Boolean
        fun remove(deliveryIds: Collection<String>): Int
        fun clear()
    }

    interface LaneSender {
        fun supported(origin: String): Boolean
        fun send(origin: String, deviceId: String, profile: String, tsMs: Long, transcriptJson: String): Boolean
        fun consumeAck(origin: String, deliveryId: String): Boolean
        fun consumeRejection(origin: String, deliveryId: String): String?
    }

    constructor(
        app: CompanionApp,
        handsClient: HandsClient,
        clients: HostClientPool,
        creds: DeviceCredStore,
        sticky: StickyStore,
        scope: CoroutineScope,
        onStatus: (TranscriptStreamStatus) -> Unit,
    ) : this(
        status = { controllerId ->
            val r = handsClient.command("device.recorder.status", "{}", controllerId)
            if (r.ok) try { JSONObject(r.resultJson) } catch (_: Throwable) { null } else null
        },
        pull = { afterCursor, limit, controllerId ->
            val args = JSONObject().put("after_cursor", afterCursor).put("limit", limit).toString()
            val r = handsClient.command("device.recorder.transcripts.list", args, controllerId)
            if (r.ok) try { JSONObject(r.resultJson) } catch (_: Throwable) { null } else null
        },
        ack = { ids, controllerId ->
            val args = JSONObject().put("delivery_ids", JSONArray(ids)).toString()
            handsClient.command("device.recorder.transcripts.ack", args, controllerId).ok
        },
        handsConnected = { handsClient.state.value.configured && handsClient.state.value.reachable },
        handsPrivacyActive = { handsClient.state.value.privacyActive },
        route = {
            val origin = sticky.transcriptStreamTargetOrigin()
            val profile = origin?.let(sticky::transcriptStreamProfileFor)
            val cred = origin?.let(creds::load)
            if (!sticky.transcriptStreamEnabled || origin.isNullOrBlank() || profile.isNullOrBlank() || cred == null) {
                null
            } else {
                Route(origin.trimEnd('/'), profile, cred.deviceId, sha256Hex(cred.credential), sticky.transcriptStreamConsentVersion)
            }
        },
        outbox = TranscriptOutboxStore(app).let { store ->
            object : Outbox {
                override fun pending() = store.pending()
                override fun enqueue(item: QueuedTranscript) = store.enqueue(item)
                override fun remove(deliveryIds: Collection<String>) = store.remove(deliveryIds)
                override fun clear() = store.clear()
            }
        },
        scope = scope,
        onStatus = onStatus,
    ) {
        this.lane = object : LaneSender {
            override fun supported(origin: String): Boolean =
                clients.forOrigin(origin).let { it.deviceLaneOpen() && it.passiveTranscriptStreamSupported() }

            override fun send(origin: String, deviceId: String, profile: String, tsMs: Long, transcriptJson: String): Boolean =
                clients.forOrigin(origin).sendTranscriptEvent(deviceId, profile, tsMs, transcriptJson)

            override fun consumeAck(origin: String, deliveryId: String): Boolean =
                clients.forOrigin(origin).consumeNotificationAcknowledgment(deliveryId)

            override fun consumeRejection(origin: String, deliveryId: String): String? =
                clients.forOrigin(origin).consumeNotificationRejection(deliveryId)
        }
    }

    @Volatile
    internal var lane: LaneSender? = null
    private var job: Job? = null
    @Volatile
    private var lastConsentVersion: Long = -1L
    @Volatile
    private var lastRouteSignature: String = ""
    @Volatile
    private var cursor: Long = 0L
    @Volatile
    private var pausedByHost: Boolean = false
    @Volatile
    private var lastSentAtMs: Long? = null

    fun start() {
        if (job?.isActive == true) return
        pausedByHost = false
        job = scope.launch {
            while (isActive) {
                try {
                    step()
                } catch (c: CancellationException) {
                    throw c
                } catch (_: Throwable) {
                }
                pollDelayMs(POLL_INTERVAL_MS)
            }
        }
    }

    fun pause() {
        pausedByHost = true
        invalidateRoute()
    }

    fun invalidateRoute() {
        outbox.clear()
        cursor = 0L
        lastRouteSignature = ""
        publishStatus(TranscriptStreamStatus(message = "Off"))
    }

    internal suspend fun step() {
        val current = route()
        if (current == null || pausedByHost) {
            if (lastRouteSignature.isNotEmpty()) invalidateRoute()
            publishStatus(TranscriptStreamStatus(message = "Off"))
            return
        }

        val signature = "${current.origin}|${current.profile}|${current.deviceId}|${current.credDigest}|${current.consentVersion}"
        if (signature != lastRouteSignature) {
            outbox.clear()
            cursor = 0L
            lastRouteSignature = signature
            lastConsentVersion = current.consentVersion
        }

        if (!handsConnected()) {
            publishStatus(TranscriptStreamStatus(enabled = true, message = "Waiting for Hands"))
            return
        }
        if (handsPrivacyActive()) {
            outbox.clear()
            publishStatus(TranscriptStreamStatus(enabled = true, paused = true, message = "Paused for phone privacy"))
            return
        }

        val statusJson = status(current.controllerId)
        if (statusJson == null || !statusJson.optBoolean("enabled", false) || statusJson.optString("detail", "off") == "off") {
            outbox.clear()
            publishStatus(
                TranscriptStreamStatus(
                    enabled = true,
                    detail = statusJson?.optString("detail", "off") ?: "off",
                    includeCalls = statusJson?.optBoolean("include_call_transcripts", true) ?: true,
                    retentionHours = statusJson?.optInt("retention_hours", 24) ?: 24,
                    paused = statusJson?.optBoolean("paused", false) ?: false,
                    message = "Waiting for Hands approval",
                    lastAgeMs = lastSentAtMs?.let { clock() - it },
                ),
            )
            return
        }
        if (statusJson.optBoolean("paused", false)) {
            outbox.clear()
            publishStatus(
                TranscriptStreamStatus(
                    enabled = true,
                    detail = statusJson.optString("detail", "off"),
                    includeCalls = statusJson.optBoolean("include_call_transcripts", true),
                    retentionHours = statusJson.optInt("retention_hours", 24),
                    paused = true,
                    message = "Paused in Hands",
                ),
            )
            return
        }

        val listJson = pull(cursor, 25, current.controllerId)
        val afterPullRoute = route()
        if (afterPullRoute == null || afterPullRoute.consentVersion != current.consentVersion) {
            outbox.clear()
            return
        }
        if (listJson != null) {
            val events = listJson.optJSONArray("events") ?: JSONArray()
            for (i in 0 until events.length()) {
                val ev = events.optJSONObject(i) ?: continue
                val deliveryId = ev.optString("delivery_id")
                val validUuid = runCatching { UUID.fromString(deliveryId).toString() == deliveryId }.getOrDefault(false)
                if (!validUuid) continue
                val transcriptObj = ev.optJSONObject("transcript") ?: continue
                transcriptObj.put("passive", true)
                outbox.enqueue(
                    QueuedTranscript(
                        deliveryId = deliveryId,
                        origin = current.origin,
                        profile = current.profile,
                        consentVersion = current.consentVersion,
                        tsMs = ev.optLong("captured_at_ms", clock()),
                        transcriptJson = transcriptObj.toString(),
                    ),
                )
            }
            val nextCursor = listJson.optLong("next_cursor", cursor)
            if (nextCursor > cursor) cursor = nextCursor
        }

        val sender = lane
        val pending = outbox.pending()
        val ackToHands = mutableListOf<String>()
        if (sender != null && sender.supported(current.origin)) {
            for (item in pending) {
                if (item.origin != current.origin || item.profile != current.profile || item.consentVersion != current.consentVersion) {
                    ackToHands.add(item.deliveryId)
                    outbox.remove(listOf(item.deliveryId))
                    continue
                }
                if (sender.consumeAck(current.origin, item.deliveryId) || sender.consumeRejection(current.origin, item.deliveryId) != null) {
                    ackToHands.add(item.deliveryId)
                    outbox.remove(listOf(item.deliveryId))
                    lastSentAtMs = clock()
                    continue
                }
                if (sender.send(current.origin, current.deviceId, current.profile, item.tsMs, item.transcriptJson)) {
                    delay(150)
                    if (sender.consumeAck(current.origin, item.deliveryId) || sender.consumeRejection(current.origin, item.deliveryId) != null) {
                        ackToHands.add(item.deliveryId)
                        outbox.remove(listOf(item.deliveryId))
                        lastSentAtMs = clock()
                    }
                }
            }
        }
        if (ackToHands.isNotEmpty()) {
            ack(ackToHands, current.controllerId)
        }

        val remaining = outbox.pending().size
        val msg = when {
            sender == null || !sender.supported(current.origin) -> "Host does not support passive transcripts"
            remaining > 0 -> "Queued ($remaining pending)"
            else -> "Live"
        }
        publishStatus(
            TranscriptStreamStatus(
                enabled = true,
                detail = statusJson.optString("detail", "off"),
                includeCalls = statusJson.optBoolean("include_call_transcripts", true),
                retentionHours = statusJson.optInt("retention_hours", 24),
                paused = false,
                message = msg,
                lastAgeMs = lastSentAtMs?.let { clock() - it },
            ),
        )
    }

    private fun publishStatus(status: TranscriptStreamStatus) {
        onStatus(status)
    }

    companion object {
        const val POLL_INTERVAL_MS = 30_000L
    }
}

private fun sha256Hex(value: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
