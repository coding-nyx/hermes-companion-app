package app.hermes.companion.data.local

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys
import java.nio.charset.StandardCharsets
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONArray
import org.json.JSONObject

data class QueuedTranscript(
    val deliveryId: String,
    val origin: String,
    val profile: String,
    val consentVersion: Long,
    val tsMs: Long,
    val transcriptJson: String,
)

/**
 * Bounded encrypted outbox for passive Hands transcript deliveries awaiting gateway ACK.
 * Mirrors NotificationOutboxStore: cleared on route/consent/privacy changes and never stores plaintext in plain prefs.
 */
class TranscriptOutboxStore internal constructor(context: Context, private val testKey: SecretKey?) {
    constructor(context: Context) : this(context.applicationContext, null)

    private val prefs: SharedPreferences? by lazy {
        if (testKey != null) {
            context.getSharedPreferences(PREFS_NAME + "_test", Context.MODE_PRIVATE)
        } else {
            runCatching {
                val masterKeyAlias = MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC)
                EncryptedSharedPreferences.create(
                    PREFS_NAME,
                    masterKeyAlias,
                    context,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
                )
            }.getOrNull()
        }
    }

    private val monitor = Any()
    @Volatile
    private var touched = false

    fun pending(): List<QueuedTranscript> = synchronized(monitor) { readLocked() }

    fun enqueue(item: QueuedTranscript): Boolean = synchronized(monitor) {
        val list = readLocked().toMutableList()
        if (list.any { it.deliveryId == item.deliveryId && it.consentVersion == item.consentVersion }) return@synchronized false
        list.add(item)
        val trimmed = if (list.size > MAX_ENTRIES) list.takeLast(MAX_ENTRIES) else list
        writeLocked(trimmed)
        true
    }

    fun remove(deliveryIds: Collection<String>): Int = synchronized(monitor) {
        if (deliveryIds.isEmpty()) return@synchronized 0
        val drop = deliveryIds.toSet()
        val list = readLocked()
        val kept = list.filterNot { it.deliveryId in drop }
        val removed = list.size - kept.size
        if (removed > 0) writeLocked(kept)
        removed
    }

    fun clear() = synchronized(monitor) {
        if (!touched && testKey == null) return@synchronized
        prefs?.edit()?.remove(KEY_ITEMS)?.apply()
    }

    private fun readLocked(): List<QueuedTranscript> {
        val raw = prefs?.getString(KEY_ITEMS, null) ?: return emptyList()
        touched = true
        val decoded = decode(raw) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(decoded)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("delivery_id")
                    if (id.isBlank()) continue
                    add(
                        QueuedTranscript(
                            deliveryId = id,
                            origin = obj.optString("origin"),
                            profile = obj.optString("profile"),
                            consentVersion = obj.optLong("consent_version", 0L),
                            tsMs = obj.optLong("ts_ms", 0L),
                            transcriptJson = obj.optString("transcript_json"),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun writeLocked(items: List<QueuedTranscript>) {
        val arr = JSONArray()
        for (item in items) {
            arr.put(
                JSONObject()
                    .put("delivery_id", item.deliveryId)
                    .put("origin", item.origin)
                    .put("profile", item.profile)
                    .put("consent_version", item.consentVersion)
                    .put("ts_ms", item.tsMs)
                    .put("transcript_json", item.transcriptJson),
            )
        }
        val payload = encode(arr.toString())
        touched = true
        prefs?.edit()?.putString(KEY_ITEMS, payload)?.apply()
    }

    private fun encode(plain: String): String {
        val key = testKey ?: return plain
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val sealed = cipher.doFinal(plain.toByteArray(StandardCharsets.UTF_8))
        return Base64.getEncoder().encodeToString(iv) + ":" + Base64.getEncoder().encodeToString(sealed)
    }

    private fun decode(stored: String): String? {
        val key = testKey ?: return stored
        val parts = stored.split(':', limit = 2)
        if (parts.size != 2) return null
        return runCatching {
            val iv = Base64.getDecoder().decode(parts[0])
            val sealed = Base64.getDecoder().decode(parts[1])
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            String(cipher.doFinal(sealed), StandardCharsets.UTF_8)
        }.getOrNull()
    }

    companion object {
        private const val PREFS_NAME = "hermes.companion.transcript_outbox"
        private const val KEY_ITEMS = "items"
        private const val MAX_ENTRIES = 128
    }
}
