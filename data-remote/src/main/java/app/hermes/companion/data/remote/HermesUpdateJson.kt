package app.hermes.companion.data.remote

import app.hermes.companion.model.HermesUpdateProgress
import app.hermes.companion.model.HermesUpdateStart
import app.hermes.companion.model.HermesUpdateStatus
import app.hermes.companion.model.UpdateCommit
import app.hermes.companion.model.UpdateFollowUp
import app.hermes.companion.model.UpdateReceipt
import app.hermes.companion.model.UpdateUserAction
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.jsonObject

/**
 * Wire parsing for the Hermes update routes, from the shapes the host really sends (its actions router and update receipt).
 * Pure functions, so every shape is covered by plain unit tests. Nothing here throws: an unreadable body becomes a typed failure.
 *
 * Two traps the host sets, both handled by the caller and recorded here so they are not forgotten:
 * the status route falls back to the latest receipt of ANY run when this action has none, and its completion marker is
 * printed for any completion, failed ones included. Neither is a verdict on its own.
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
            // Verbatim: "" means there is nothing to run, and a steward's words are not a command.
            updateCommand = (o["update_command"] as? JsonPrimitive)?.contentOrNull.orEmpty().trim(),
            installMethod = o.text("install_method").orEmpty(),
            message = o.text("message").orEmpty(),
            commits = commits,
            couldNotCheck = behindElement is JsonNull,
            rollbackTo = o.text("rollback_to").orEmpty(),
            held = (o["held"] as? JsonPrimitive)?.let { it.booleanOrNull ?: !it.contentOrNull.isNullOrBlank() } ?: false,
        )
    }

    private fun JsonObject.toCommit() = UpdateCommit(
        sha = text("sha").orEmpty(), summary = text("summary", "message", "title").orEmpty(),
        author = text("author").orEmpty(), atSec = (this["at"] as? JsonPrimitive)?.let { it.longOrNull ?: it.contentOrNull?.toLongOrNull() } ?: 0,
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
    private val outcomes = mapOf(
        "running" to UpdateReceipt.Outcome.RUNNING, "success" to UpdateReceipt.Outcome.SUCCESS, "partial" to UpdateReceipt.Outcome.PARTIAL,
        "failed" to UpdateReceipt.Outcome.FAILED, "refused" to UpdateReceipt.Outcome.REFUSED, "interrupted" to UpdateReceipt.Outcome.INTERRUPTED,
    )

    fun parseProgress(body: String): HermesUpdateProgress? {
        val o = obj(body) ?: return null
        val lines = tail(o)
        return HermesUpdateProgress(
            running = o.flag("running"),
            exitCode = (o["exit_code"] as? JsonPrimitive)?.intOrNull,
            log = lines,
            receipt = (o["receipt"] as? JsonObject)?.let(::receipt),
            markerIds = lines.mapNotNull { completedMarker.find(it.trim())?.groupValues?.get(1) },
            actionId = o.text("action_id"),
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

    private fun receipt(r: JsonObject): UpdateReceipt = UpdateReceipt(
        actionId = r.text("action_id"),
        outcome = outcomes[r.text("outcome")?.lowercase()] ?: UpdateReceipt.Outcome.UNKNOWN,
        postVersion = r.text("post_version"),
        followUps = (r["followups"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.let { f ->
            UpdateFollowUp(f.text("step").orEmpty(), f.text("reason").orEmpty()).takeIf { u -> u.step.isNotBlank() || u.reason.isNotBlank() }
        } },
        userAction = (r["user_action"] as? JsonObject)?.let(::userAction),
    )

    /** The shape of `user_action` is the host's own: read the words and the command out of whatever keys carry them. */
    private fun userAction(o: JsonObject): UpdateUserAction? {
        val command = o.text("command", "cmd", "run").orEmpty()
        val text = o.text("message", "reason", "text", "instruction", "instructions", "description", "detail", "summary", "title", "step")
            ?: o.values.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }.filter { it != command }.joinToString(". ")
        return UpdateUserAction(text, command).takeIf { it.text.isNotBlank() || it.command.isNotBlank() }
    }
}
