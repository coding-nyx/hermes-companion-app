package app.hermes.hands

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Push event bus + webhook dispatcher + SSE stream producer for proactive phone events
 * (notifications, battery, network transitions, screen unlock, scheduled runs, arm state).
 */
internal class HandsEventEngine(
    private val context: Context,
) {
    data class Webhook(
        val id: String,
        val url: String,
        val secret: String,
        val events: Set<String>,
        val targetType: String, // "generic" | "hermes" | "openclaw"
        val hookName: String,
    )

    private val lock = Any()
    private val seq = AtomicLong(0L)
    private val ring = ArrayDeque<JSONObject>(MAX_EVENTS)
    private val subscriptions = linkedMapOf<String, MutableSet<String>>() // clientId -> event types
    private val streamListeners = CopyOnWriteArrayList<(JSONObject) -> Unit>()
    private val webhookExecutor = Executors.newSingleThreadExecutor()
    private val webhookPrefs = context.getSharedPreferences(PREFS_WEBHOOKS, Context.MODE_PRIVATE)
    @Volatile private var monitoring = false
    @Volatile private var lastBatteryBucket: Int = -1
    @Volatile private var lastCharging: Boolean? = null
    @Volatile private var lastNetworkState: String? = null

    private val systemReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            when (action) {
                Intent.ACTION_BATTERY_CHANGED -> {
                    val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
                    val pct = (level * 100) / scale
                    val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                    val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
                    val bucket = when {
                        pct <= 15 -> 15
                        pct <= 30 -> 30
                        pct == 100 -> 100
                        else -> (pct / 25) * 25
                    }
                    if (lastCharging != null && lastCharging != charging) {
                        emit("battery", JSONObject().put("level_pct", pct).put("charging", charging).put("reason", "power_state"))
                    } else if (lastBatteryBucket != -1 && bucket != lastBatteryBucket && pct <= 15) {
                        emit("battery", JSONObject().put("level_pct", pct).put("charging", charging).put("reason", "low_battery"))
                    }
                    lastCharging = charging
                    lastBatteryBucket = bucket
                }
                Intent.ACTION_SCREEN_ON -> emit("screen", JSONObject().put("state", "screen_on"))
                Intent.ACTION_SCREEN_OFF -> emit("screen", JSONObject().put("state", "screen_off"))
                Intent.ACTION_USER_PRESENT -> emit("screen", JSONObject().put("state", "unlocked"))
            }
        }
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            val transports = buildList {
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) add("wifi")
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) add("cellular")
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) add("vpn")
            }.joinToString("+")
            if (transports != lastNetworkState) {
                lastNetworkState = transports
                emit("network", JSONObject().put("connected", true).put("transports", transports))
            }
        }

        override fun onLost(network: Network) {
            emit("network", JSONObject().put("connected", false).put("transports", ""))
            lastNetworkState = ""
        }
    }

    fun startMonitoring() {
        if (monitoring) return
        monitoring = true
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(systemReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                context.registerReceiver(systemReceiver, filter)
            }
        }
        runCatching {
            context.getSystemService(ConnectivityManager::class.java)?.registerDefaultNetworkCallback(networkCallback)
        }
    }

    fun stopMonitoring() {
        if (!monitoring) return
        monitoring = false
        runCatching { context.unregisterReceiver(systemReceiver) }
        runCatching { context.getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(networkCallback) }
    }

    fun onClientRevoked(clientId: String) { synchronized(lock) { subscriptions.remove(clientId) } }

    fun addStreamListener(listener: (JSONObject) -> Unit): () -> Unit {
        streamListeners.add(listener)
        return { streamListeners.remove(listener) }
    }

    fun emit(type: String, payload: JSONObject) {
        val event = JSONObject()
            .put("seq", seq.incrementAndGet())
            .put("type", type)
            .put("timestamp_ms", System.currentTimeMillis())
            .put("payload", payload)
        synchronized(lock) {
            if (ring.size >= MAX_EVENTS) ring.removeFirst()
            ring.addLast(event)
        }
        streamListeners.forEach { listener -> runCatching { listener(event) } }
        dispatchWebhooks(type, event)
    }

    fun poll(afterSeq: Long = 0L, limit: Int = 50, types: Set<String> = emptySet()): List<JSONObject> {
        synchronized(lock) {
            return ring.filter { ev ->
                ev.getLong("seq") > afterSeq && (types.isEmpty() || "*" in types || ev.getString("type") in types)
            }.takeLast(limit.coerceIn(1, 200))
        }
    }

    fun execute(action: String, clientId: String, args: JSONObject, checkAllowed: () -> Unit): JSONObject? {
        if (action !in ACTIONS) return null
        checkAllowed()
        return when (action) {
            "device.events.subscribe" -> {
                val raw = args.optJSONArray("events")
                val set = if (raw == null || raw.length() == 0) mutableSetOf("*")
                else (0 until raw.length()).map { raw.getString(it) }.toMutableSet()
                synchronized(lock) {
                    val existing = subscriptions.getOrPut(clientId) { mutableSetOf() }
                    existing.addAll(set)
                }
                JSONObject().put("subscribed", JSONArray(subscriptions[clientId]?.sorted().orEmpty()))
            }
            "device.events.unsubscribe" -> {
                val raw = args.optJSONArray("events")
                synchronized(lock) {
                    if (raw == null || raw.length() == 0) subscriptions.remove(clientId)
                    else {
                        val removeSet = (0 until raw.length()).map { raw.getString(it) }.toSet()
                        subscriptions[clientId]?.removeAll(removeSet)
                    }
                }
                JSONObject().put("subscribed", JSONArray(subscriptions[clientId]?.sorted().orEmpty()))
            }
            "device.events.list" -> {
                val subs = synchronized(lock) { subscriptions[clientId]?.sorted().orEmpty() }
                JSONObject()
                    .put("subscribed", JSONArray(subs))
                    .put("latest_seq", seq.get())
                    .put("buffered", synchronized(lock) { ring.size })
                    .put("available_types", JSONArray(KNOWN_TYPES))
            }
            "device.events.poll" -> {
                val after = args.optLong("after_seq", 0L)
                val limit = args.optInt("limit", 50)
                val filterRaw = args.optJSONArray("types")
                val types = if (filterRaw == null) emptySet() else (0 until filterRaw.length()).map { filterRaw.getString(it) }.toSet()
                val items = poll(after, limit, types)
                JSONObject()
                    .put("events", JSONArray(items))
                    .put("count", items.size)
                    .put("latest_seq", seq.get())
            }
            "device.webhooks.set" -> setWebhook(args)
            "device.webhooks.list" -> listWebhooks()
            "device.webhooks.delete" -> deleteWebhook(args)
            "device.webhooks.test" -> testWebhook(args)
            else -> null
        }
    }

    private fun setWebhook(args: JSONObject): JSONObject {
        val url = args.getString("url").trim()
        require(url.startsWith("http://") || url.startsWith("https://")) { "invalid_webhook_url" }
        val id = args.optString("id").takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        val secret = args.optString("secret")
        val targetType = args.optString("target_type", "generic").lowercase()
        require(targetType in setOf("generic", "hermes", "openclaw")) { "invalid_target_type" }
        val hookName = args.optString("hook_name", "Hands Phone Event")
        val eventsArr = args.optJSONArray("events")
        val events = if (eventsArr == null || eventsArr.length() == 0) listOf("*")
        else (0 until eventsArr.length()).map { eventsArr.getString(it) }

        val saved = JSONObject()
            .put("id", id)
            .put("url", url)
            .put("secret", secret)
            .put("target_type", targetType)
            .put("hook_name", hookName)
            .put("events", JSONArray(events))
        webhookPrefs.edit().putString(id, saved.toString()).apply()
        return JSONObject(saved.toString()).apply { remove("secret"); put("has_secret", secret.isNotEmpty()) }
    }

    private fun listWebhooks(): JSONObject {
        val arr = JSONArray()
        webhookPrefs.all.values.forEach { raw ->
            runCatching { JSONObject(raw as String) }.getOrNull()?.let { obj ->
                val hasSecret = obj.optString("secret").isNotEmpty()
                obj.remove("secret")
                obj.put("has_secret", hasSecret)
                arr.put(obj)
            }
        }
        return JSONObject().put("webhooks", arr).put("count", arr.length())
    }

    private fun deleteWebhook(args: JSONObject): JSONObject {
        val id = args.getString("id")
        val existed = webhookPrefs.contains(id)
        webhookPrefs.edit().remove(id).apply()
        return JSONObject().put("deleted", true).put("existed", existed).put("id", id)
    }

    private fun testWebhook(args: JSONObject): JSONObject {
        val sample = JSONObject()
            .put("seq", seq.incrementAndGet())
            .put("type", "webhook_test")
            .put("timestamp_ms", System.currentTimeMillis())
            .put("payload", JSONObject().put("message", args.optString("message", "Hands push event test")))
        val id = args.optString("id").takeIf { it.isNotBlank() }
        val targets = loadWebhooks().filter { id == null || it.id == id }
        require(targets.isNotEmpty()) { "webhook_not_found" }
        val outcomes = JSONArray()
        targets.forEach { hook ->
            val res = postWebhookSync(hook, sample)
            outcomes.put(res)
        }
        return JSONObject().put("sent", true).put("results", outcomes)
    }

    private fun loadWebhooks(): List<Webhook> {
        return webhookPrefs.all.values.mapNotNull { raw ->
            runCatching {
                val obj = JSONObject(raw as String)
                val evArr = obj.optJSONArray("events")
                val evSet = if (evArr == null) setOf("*") else (0 until evArr.length()).map { evArr.getString(it) }.toSet()
                Webhook(
                    id = obj.getString("id"),
                    url = obj.getString("url"),
                    secret = obj.optString("secret"),
                    events = evSet,
                    targetType = obj.optString("target_type", "generic"),
                    hookName = obj.optString("hook_name", "Hands Phone Event"),
                )
            }.getOrNull()
        }
    }

    private fun dispatchWebhooks(eventType: String, event: JSONObject) {
        val matching = loadWebhooks().filter { "*" in it.events || eventType in it.events }
        if (matching.isEmpty()) return
        matching.forEach { hook ->
            webhookExecutor.execute { runCatching { postWebhookSync(hook, event) } }
        }
    }

    private fun postWebhookSync(hook: Webhook, event: JSONObject): JSONObject {
        val bodyJson = when (hook.targetType) {
            "openclaw" -> {
                val summary = "Hands phone event [${event.optString("type")}]: ${event.optJSONObject("payload")}"
                JSONObject()
                    .put("text", summary.take(800))
                    .put("mode", "now")
                    .put("name", hook.hookName)
                    .put("hands_event", event)
            }
            else -> event
        }
        val bodyBytes = bodyJson.toString().toByteArray(Charsets.UTF_8)
        val conn = (URL(hook.url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 5_000
            readTimeout = 8_000
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("X-Hands-Event", event.optString("type"))
            if (hook.secret.isNotBlank()) {
                val mac = Mac.getInstance("HmacSHA256")
                mac.init(SecretKeySpec(hook.secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
                val sig = mac.doFinal(bodyBytes).joinToString("") { "%02x".format(it) }
                setRequestProperty("X-Hands-Signature", "sha256=$sig")
                setRequestProperty("Authorization", "Bearer ${hook.secret}")
            }
        }
        return try {
            conn.outputStream.use { OutputStreamWriter(it, Charsets.UTF_8).apply { write(bodyJson.toString()); flush() } }
            val code = conn.responseCode
            JSONObject().put("id", hook.id).put("status", code).put("ok", code in 200..299)
        } catch (t: Exception) {
            JSONObject().put("id", hook.id).put("ok", false).put("error", t.message ?: "delivery_failed")
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        private const val PREFS_WEBHOOKS = "hands.webhooks"
        private const val MAX_EVENTS = 250
        private val KNOWN_TYPES = listOf(
            "notification",
            "battery",
            "network",
            "screen",
            "scheduler",
            "arm_state",
            "webhook_test",
        )
        val ACTIONS = setOf(
            "device.events.subscribe",
            "device.events.unsubscribe",
            "device.events.list",
            "device.events.poll",
            "device.webhooks.set",
            "device.webhooks.list",
            "device.webhooks.delete",
            "device.webhooks.test",
        )
    }
}
