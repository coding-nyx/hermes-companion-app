package app.hermes.companion.data.remote

import app.hermes.companion.model.HermesUpdateProgress
import app.hermes.companion.model.HermesUpdateStart
import app.hermes.companion.model.HermesUpdateStatus
import app.hermes.companion.model.UpdateCommit
import app.hermes.companion.model.UpdateReceipt
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject

/**
 * Wire parsing for the Hermes update routes. Pure functions, so every shape the host can send is
 * covered by plain unit tests. Nothing here throws: an unreadable body becomes a typed failure.
 *
 * The check and start shapes are from the host's documented contract. The progress route and its
 * receipt are read tolerantly (several field names, text or list tails) because the receipt is the
 * host's own structure: the completion marker in the log tail and a version re-check back it up.
 */
internal object HermesUpdateJson {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private fun obj(body: String): JsonObject? =
        runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()

    private fun JsonObject.text(vararg keys: String): String? =
        keys.firstNotNullOfOrNull { (this[it] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }

    private fun JsonObject.flag(vararg keys: String): Boolean? =
        keys.firstNotNullOfOrNull { (this[it] as? JsonPrimitive)?.booleanOrNull }

    fun parseCheck(body: String): HermesUpdateStatus {
        val o = obj(body) ?: return HermesUpdateStatus(couldNotCheck = true)
        val behindElement = o["behind"]
        val commits = (o["commits"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.toCommit() }
        return HermesUpdateStatus(
            currentVersion = o.text("current_version").orEmpty(),
            updateAvailable = o.flag("update_available") ?: false,
            canApply = o.flag("can_apply") ?: false,
            behind = (behindElement as? JsonPrimitive)?.intOrNull ?: if (behindElement is JsonNull) -1 else 0,
            summary = commits.firstOrNull()?.summary.orEmpty(),
            updateCommand = o.text("update_command") ?: "hermes update",
            installMethod = o.text("install_method").orEmpty(),
            message = o.text("message").orEmpty(),
            commits = commits,
            couldNotCheck = behindElement is JsonNull,
        )
    }

    private fun JsonObject.toCommit() = UpdateCommit(
        sha = text("sha").orEmpty(), summary = text("summary", "message", "title").orEmpty(),
        author = text("author").orEmpty(), at = text("at", "date").orEmpty(),
    )

    fun parseStart(body: String): HermesUpdateStart {
        val o = obj(body) ?: return HermesUpdateStart.Failed("bad_response", "Hermes sent an answer Companion couldn't read.")
        val actionId = o.text("action_id")
        if (o.flag("already_running") == true) return HermesUpdateStart.AlreadyRunning(actionId)
        if (o.flag("ok") == false) {
            return HermesUpdateStart.Refused(
                code = o.text("error") ?: "refused",
                message = o.text("message").orEmpty(),
                command = o.text("update_command").orEmpty(),
            )
        }
        return HermesUpdateStart.Started(actionId.orEmpty(), (o["pid"] as? JsonPrimitive)?.intOrNull)
    }

    private val completedMarker = Regex("""^===\s*hermes-update completed\s+([0-9A-Za-z-]+)\s*===$""")
    private val receiptKeys = listOf("update_receipt", "receipt", "update_receipt_summary", "action_receipt_summary")
    private val successWords = setOf("ok", "success", "succeeded", "completed", "complete", "done", "updated", "applied")
    private val failureWords = setOf("failed", "failure", "error", "errored", "aborted", "refused", "rolled_back", "rollback", "timeout", "timed_out")

    fun parseProgress(body: String): HermesUpdateProgress? {
        val o = obj(body) ?: return null
        val lines = tail(o)
        val marker = lines.firstNotNullOfOrNull { completedMarker.find(it.trim())?.groupValues?.get(1) }
        val receipt = receiptKeys.firstNotNullOfOrNull { (o[it] as? JsonObject) }?.let(::receipt)
        return HermesUpdateProgress(
            running = o.flag("running", "alive", "is_running", "active"),
            log = lines,
            receipt = receipt,
            completed = marker != null,
            actionId = o.text("action_id") ?: marker ?: receipt?.actionId,
        )
    }

    private fun tail(o: JsonObject): List<String> {
        val element: JsonElement = listOf("lines", "tail", "log", "output").firstNotNullOfOrNull { o[it]?.takeUnless { e -> e is JsonNull } } ?: return emptyList()
        val raw = when (element) {
            is JsonArray -> element.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            is JsonPrimitive -> element.contentOrNull.orEmpty().lines()
            else -> emptyList()
        }
        return raw.map { it.trimEnd() }.filter { it.isNotBlank() }
    }

    private fun receipt(r: JsonObject): UpdateReceipt {
        val word = r.text("outcome", "status", "result", "state")?.lowercase()?.replace(' ', '_')
        val ok = r.flag("ok", "success", "succeeded")
        val outcome = when {
            word in successWords -> UpdateReceipt.Outcome.SUCCEEDED
            word in failureWords -> UpdateReceipt.Outcome.FAILED
            ok == true -> UpdateReceipt.Outcome.SUCCEEDED
            ok == false -> UpdateReceipt.Outcome.FAILED
            else -> UpdateReceipt.Outcome.UNKNOWN
        }
        return UpdateReceipt(
            actionId = r.text("action_id"), outcome = outcome,
            version = r.text("version", "to_version", "new_version", "after_version", "current_version"),
            message = r.text("message", "error", "reason", "detail"),
        )
    }
}
