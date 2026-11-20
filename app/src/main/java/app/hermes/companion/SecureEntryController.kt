package app.hermes.companion

import android.app.KeyguardManager
import android.content.Intent
import app.hermes.companion.device.CompanionAccessibilityService
import app.hermes.companion.device.DevicePrivacy
import app.hermes.companion.domain.DeviceLanePolicy
import app.hermes.companion.model.DeviceArm
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.UUID

/** Metadata only. Sensitive input must never be added to this state, a Bundle, or the wire. */
data class SecureEntryState(
    val requestId: String? = null,
    val status: String = "idle",
    val packageName: String = "",
    val label: String = "",
    val privacyActive: Boolean = false,
)

/** Phone-owned consent and target binding. There is deliberately no remote privacy release. */
class SecureEntryController(private val app: CompanionApp) {
    private val mutable = MutableStateFlow(SecureEntryState(
        status = if (DevicePrivacy.active) "expired" else "idle", privacyActive = DevicePrivacy.active,
    ))
    val state: StateFlow<SecureEntryState> = mutable
    private var owner: String? = null
    private var target: CompanionAccessibilityService.SecureTarget? = null
    private var timeout: Job? = null
    private var fillJob: Job? = null

    @Synchronized fun command(origin: String, raw: String): JSONObject {
        val args = JSONObject(raw)
        val action = args.optString("action")
        val allowed = when (action) {
            "request" -> setOf("action", "package", "ref", "label", "snapshot_id")
            "status", "cancel" -> setOf("action", "request_id")
            else -> error("invalid_args")
        }
        require(args.keys().asSequence().all { it in allowed }) { "invalid_args" }
        if (action == "request") {
            check(!DevicePrivacy.active) { "privacy_active" }
            val pkg = args.getString("package")
            val ref = args.getString("ref").removePrefix("@")
            val label = args.optString("label", "Sensitive value")
            val snapshotId = args.getString("snapshot_id")
            require(runCatching { UUID.fromString(snapshotId).toString() == snapshotId }.getOrDefault(false)) { "invalid_args" }
            require(pkg.isNotBlank() && label.length in 1..80 && !label.any { it.isISOControl() }) { "invalid_args" }
            check(app.deviceNode.state.value.arm != DeviceArm.DISARMED) { "disarmed" }
            check(!DeviceLanePolicy.isProtected(pkg, app.deviceNode.state.value.protectedCustom.toSet())) { "protected_package" }
            val service = CompanionAccessibilityService.instance ?: error("a11y_unavailable")
            val captured = service.captureSecureTarget(ref, pkg, snapshotId) ?: error("stale_ref")
            if (!DevicePrivacy.begin(app)) {
                captured.close()
                mutable.value = SecureEntryState(status = "failed", packageName = pkg, label = label, privacyActive = true)
                app.deviceNode.pauseForPrivateEntry()
                error("privacy_unavailable")
            }
            target = captured
            owner = origin
            val id = UUID.randomUUID().toString()
            mutable.value = SecureEntryState(id, "pending", pkg, label, true)
            app.deviceNode.pauseForPrivateEntry()
            timeout?.cancel()
            timeout = app.appScope.launch { delay(120_000); expire(id) }
            // Background activity launch can be declined by Android. The Device tab always
            // provides the same local entry/recovery screen; the shield is already durable.
            runCatching { open() }
        } else {
            val id = args.getString("request_id")
            require(runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)) { "invalid_args" }
            check(owner == null || owner == origin) { "request_not_found" }
            check(mutable.value.requestId == null || mutable.value.requestId == id) { "request_not_found" }
            if (action == "cancel") cancel(id)
            return response(id)
        }
        return response(mutable.value.requestId!!)
    }

    private fun response(id: String) = JSONObject().put("request_id", id)
        .put("status", mutable.value.status).put("privacy_active", DevicePrivacy.active)

    @Synchronized fun submit(requestId: String, value: String): Boolean {
        if (mutable.value.requestId != requestId || mutable.value.status != "pending" || !DevicePrivacy.active) return false
        if (app.deviceNode.state.value.arm == DeviceArm.DISARMED ||
            DeviceLanePolicy.isProtected(mutable.value.packageName, app.deviceNode.state.value.protectedCustom.toSet()) ||
            app.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true) {
            finish("cancelled"); return false
        }
        if (value.isEmpty() || value.length > 16_384) return false
        // Keep only an in-memory redaction copy. No persistence, hash, length or value is
        // returned. Privacy remains active even if the target disappeared or filling failed.
        DevicePrivacy.rememberValue(value)
        timeout?.cancel(); timeout = null
        mutable.value = mutable.value.copy(status = "filling")
        // The private Activity closes before we use the original node. Android does not
        // permit actions on a background app's inaccessible window. Never re-resolve a
        // field by coordinates/text: wait briefly for this exact captured node to return.
        fillJob = app.appScope.launch {
            repeat(30) {
                delay(100)
                if (mutable.value.requestId != requestId || mutable.value.status != "filling" ||
                    !DevicePrivacy.active || app.deviceNode.state.value.arm == DeviceArm.DISARMED ||
                    app.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true ||
                    DeviceLanePolicy.isProtected(mutable.value.packageName, app.deviceNode.state.value.protectedCustom.toSet())) {
                    finish("cancelled"); return@launch
                }
                if (runCatching { target?.fill(value) == true }.getOrDefault(false)) {
                    finish("filled"); return@launch
                }
            }
            finish("failed")
        }
        return true
    }

    @Synchronized fun cancel(requestId: String) {
        if (mutable.value.requestId == requestId && mutable.value.status in setOf("pending", "filling")) finish("cancelled")
    }

    @Synchronized fun onLaneClosed(origin: String) {
        if (owner == origin) cancelPending()
    }

    @Synchronized fun cancelPending() {
        if (mutable.value.status in setOf("pending", "filling")) finish("cancelled")
    }

    @Synchronized private fun expire(id: String) {
        if (mutable.value.requestId == id && mutable.value.status == "pending") finish("expired")
    }

    private fun finish(status: String) {
        timeout?.cancel(); timeout = null
        fillJob?.cancel(); fillJob = null
        target?.close(); target = null
        mutable.value = mutable.value.copy(status = status, privacyActive = DevicePrivacy.active)
    }

    /** Called only by an explicit local confirmation. Ending private entry leaves Hands OFF. */
    @Synchronized fun releaseLocally(): Boolean {
        app.deviceNode.disarm()
        cancelPending()
        if (!DevicePrivacy.releaseLocally(app)) return false
        mutable.value = mutable.value.copy(status = "released", privacyActive = false)
        app.deviceNode.publishPrivacyStatus()
        return true
    }

    fun open() { app.startActivity(Intent(app, SecureEntryActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}
