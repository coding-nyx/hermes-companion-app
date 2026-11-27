package app.hermes.companion

import app.hermes.companion.data.local.HermesUpdateStore
import app.hermes.companion.data.local.PendingUpdate
import app.hermes.companion.data.local.UpdateCheckRecord
import app.hermes.companion.domain.GatewayBook
import app.hermes.companion.model.HermesUpdateProgressResult
import app.hermes.companion.model.HermesUpdateStart
import app.hermes.companion.model.HermesUpdateStatus
import app.hermes.companion.model.HermesUpdateUi
import app.hermes.companion.model.UpdateProbeItem
import app.hermes.companion.model.UpdateProbeReport
import app.hermes.companion.model.UpdateCommandText
import app.hermes.companion.model.UpdateNotice
import app.hermes.companion.model.UpdateReceipt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What the update controller needs from a host. The real one wraps [app.hermes.companion.data.remote.DashboardClient]. */
interface HermesUpdateRemote {
    suspend fun check(origin: String, force: Boolean): HermesUpdateStatus
    suspend fun start(origin: String): HermesUpdateStart
    suspend fun progress(origin: String): HermesUpdateProgressResult
    suspend fun probe(origin: String, session: ProbeSession?): UpdateProbeReport
}

/** A chat on the host that can be used to try the session-edit routes after an update. */
data class ProbeSession(val sessionId: String, val profileId: String)

/** User-facing sentences produced by the controller. Plain words; the host's own message is kept where it matters. */
internal object UpdateWords {
    const val STARTING = "Starting the update…"
    const val WORKING = "Hermes is updating…"
    const val RESUMING = "Checking how the update went…"
    const val WAITING_NO_LOG = "Hermes is updating. This host can't show progress, so Companion will wait and check."
    const val MANAGED = "Update Hermes on the computer that runs it."
    const val HOST_COULD_NOT_CHECK = "Hermes couldn't check for updates right now."
    const val DIDNT_FINISH = "The update didn't finish."
    const val INTERRUPTED = "The update was interrupted."
    const val REFUSED = "Hermes refused the update."
    const val ONE_MORE_STEP = "Hermes needs one more step. Check the host."
    const val PARTIAL_UNSPECIFIED = "Hermes says one more step is needed. Check the host."
    const val CONNECTION_LOST_ON_START = "Companion lost the connection while starting the update. Hermes may still be updating, so check before trying again."

    fun cantCheck(t: Throwable): String = byCode((t as? app.hermes.companion.data.remote.DashboardException)?.code, t.message.orEmpty(), "Couldn't check for updates.")

    fun startFailed(code: String, message: String): String =
        if (code == "network") CONNECTION_LOST_ON_START else byCode(code, message, "Couldn't start the update.")

    private fun byCode(code: String?, message: String, fallback: String): String = when {
        code == null -> fallback
        code == "network" || code == "host_dashboard_down" || code in setOf("http_502", "http_503", "http_504") -> "Couldn't reach this host."
        code == "http_401" -> "This host asked you to sign in again."
        code == "http_403" -> "This sign-in isn't allowed to update Hermes."
        code == "http_404" || code == "http_405" -> "This host can't update itself from here."
        code == "bad_response" -> "Hermes sent an answer Companion couldn't read."
        else -> fallback
    }
}

/**
 * Hermes update, per host (U2). One entry per host key in [hosts]; hosts are independent and an update is
 * never started for more than one host from one tap.
 *
 * The result of an update is decided from the host's durable receipt for THIS update (its id must equal ours), never from
 * whether the host answers, whether it says it is running, or which version it reports: Hermes restarts mid-update, so a
 * dropped connection only means "reconnecting", the host falls back to the latest receipt of any run when ours has none,
 * its completion marker is printed for failures too, and the old dashboard reports the old version until it restarts.
 * Without a receipt of its own the update stays "updating" and, after [MAX_FOLLOW_MS], becomes "unconfirmed", never "failed"
 * and never "updated". A failed update is never retried automatically. Companion never edits host config.
 *
 * [clock] is wall time, for what is stored and shown. [monotonic] measures how long this process has been following.
 */
class HermesUpdateController(
    private val remote: HermesUpdateRemote,
    private val store: HermesUpdateStore,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
    private val pause: suspend (Long) -> Unit = { delay(it) },
    private val probeSession: (String) -> ProbeSession? = { null },
    private val monotonic: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val _hosts = MutableStateFlow<Map<String, HermesUpdateUi>>(emptyMap())
    val hosts: StateFlow<Map<String, HermesUpdateUi>> = _hosts.asStateFlow()

    private val lastStatus = HashMap<String, HermesUpdateStatus>()
    private val jobs = HashMap<String, Job>()
    /** Hosts whose state was confirmed by a real check in this process (a restored state is only a hint). */
    private val verified = HashSet<String>()

    fun key(origin: String): String = GatewayBook.key(origin)
    fun ui(origin: String): HermesUpdateUi = _hosts.value[key(origin)] ?: HermesUpdateUi.Unknown
    private fun set(key: String, ui: HermesUpdateUi) = _hosts.update { it + (key to ui) }
    private fun current(key: String): HermesUpdateUi = _hosts.value[key] ?: HermesUpdateUi.Unknown
    private fun busy(key: String) = current(key).let { it is HermesUpdateUi.Updating || it is HermesUpdateUi.Checking }

    /** An update started a day or more ago is not being followed any more; the host's answer would be about some other run. */
    private fun livePending(key: String): PendingUpdate? {
        val pending = store.pending(key) ?: return null
        if (clock() - pending.startedAtMs > PENDING_MAX_AGE_MS) { store.clearPending(key); return null }
        return pending
    }

    /** Restore the last known state of each saved host so a badge shows before any network call. */
    fun seed(origins: List<String>) {
        origins.forEach { origin ->
            val k = key(origin)
            if (current(k) !is HermesUpdateUi.Unknown) return@forEach
            val pending = livePending(k)
            val record = store.lastCheck(k)
            when {
                pending != null -> set(k, HermesUpdateUi.Updating(pending.actionId, UpdateWords.RESUMING, true, true, pending.startedAtMs))
                record != null -> set(k, fromRecord(record))
            }
        }
    }

    /** The app connected to [origin]: resume an update that was in flight, else do the daily check if it is due. */
    fun onConnected(origin: String) {
        if (!resumePending(origin)) checkIfDue(origin)
    }

    /** The host screen (or a host's row) opened: resume, else confirm with a real check once per process, else honour the daily throttle. */
    fun onHostScreenOpened(origin: String) {
        if (resumePending(origin)) return
        if (key(origin) !in verified) check(origin, force = false) else checkIfDue(origin)
    }

    fun checkIfDue(origin: String) {
        val k = key(origin)
        if (busy(k) || current(k).let { it is HermesUpdateUi.Updated || it is HermesUpdateUi.Failed || it is HermesUpdateUi.Unconfirmed }) return
        val record = store.lastCheck(k)
        // A record from the future (the clock went back) is not "recent": ask the host.
        if (record != null && clock() - record.atMs in 0 until DAY_MS) {
            if (current(k) is HermesUpdateUi.Unknown) set(k, fromRecord(record))
            return
        }
        check(origin, force = false)
    }

    /** "Check now" is [force]d; the host then bypasses its own 24 h cache. After an unconfirmed update it looks at the update again. */
    fun check(origin: String, force: Boolean = true) {
        val k = key(origin)
        if (busy(k)) return
        if (current(k) is HermesUpdateUi.Unconfirmed && resumePending(origin)) return
        set(k, HermesUpdateUi.Checking(lastStatus[k]))
        scope.launch {
            try {
                val status = remote.check(origin, force)
                lastStatus[k] = status
                verified += k
                val ui = classify(status)
                set(k, ui)
                if (ui is HermesUpdateUi.Available || ui is HermesUpdateUi.UpToDate) {
                    store.saveCheck(k, UpdateCheckRecord(clock(), status.updateAvailable, status.behind, status.currentVersion, status.summary))
                }
            } catch (c: CancellationException) { throw c } catch (t: Throwable) {
                set(k, HermesUpdateUi.CantCheck(UpdateWords.cantCheck(t)))
            }
        }
    }

    /** Only an in-place update ([HermesUpdateUi.Available]) can be started, and only one per host at a time. */
    fun startUpdate(origin: String) {
        val k = key(origin)
        val available = current(k) as? HermesUpdateUi.Available ?: return
        if (jobs[k]?.isActive == true) return
        val from = available.version
        val startedAt = clock()
        set(k, HermesUpdateUi.Updating("", UpdateWords.STARTING, reconnecting = false, canFollow = true, startedAtMs = startedAt))
        jobs[k] = scope.launch {
            val started = try { remote.start(origin) } catch (c: CancellationException) { throw c } catch (t: Throwable) {
                HermesUpdateStart.Failed("network", t.message.orEmpty())
            }
            when (started) {
                is HermesUpdateStart.Started -> begin(origin, k, started.actionId, from, startedAt)
                is HermesUpdateStart.AlreadyRunning -> begin(origin, k, started.actionId.orEmpty(), from, startedAt)
                is HermesUpdateStart.Refused -> set(k, refusal(from, started))
                is HermesUpdateStart.Failed -> set(k, HermesUpdateUi.Failed(UpdateWords.startFailed(started.code, started.message), emptyList(), null))
            }
        }
    }

    /** Leave a result (Updated, Failed, a refusal) and look at the host again. Not while the compatibility check is still running. */
    fun dismiss(origin: String) {
        val k = key(origin)
        if (busy(k) || (current(k) as? HermesUpdateUi.Updated)?.probing == true) return
        set(k, HermesUpdateUi.Unknown)
        check(origin, force = true)
    }

    // ---- following an update ----

    private suspend fun begin(origin: String, k: String, actionId: String, from: String, startedAt: Long) {
        runCatching { store.savePending(k, PendingUpdate(actionId, startedAt, from)) }
        set(k, HermesUpdateUi.Updating(actionId, UpdateWords.WORKING, false, true, startedAt))
        follow(origin, k, actionId, from, startedAt, readFirst = false)
    }

    private fun resumePending(origin: String): Boolean {
        val k = key(origin)
        val pending = livePending(k) ?: return false
        if (jobs[k]?.isActive == true) return true
        set(k, HermesUpdateUi.Updating(pending.actionId, UpdateWords.RESUMING, true, true, pending.startedAtMs))
        jobs[k] = scope.launch { follow(origin, k, pending.actionId, pending.fromVersion, pending.startedAtMs, readFirst = true) }
        return true
    }

    private suspend fun follow(origin: String, k: String, actionId0: String, from: String, startedAt: Long, readFirst: Boolean) {
        val began = monotonic()
        var actionId = actionId0
        var attempt = 0
        var polls = 0
        var markerWithoutReceipt = 0
        var stoppedPolls = 0
        var lastLine = ""
        var tail: List<String> = emptyList()
        var canFollow = true
        var first = readFirst
        fun working(reconnecting: Boolean, line: String = lastLine.ifBlank { UpdateWords.WORKING }) =
            set(k, HermesUpdateUi.Updating(actionId, line, reconnecting, canFollow, startedAt))
        while (true) {
            if (!first) pause(backoff(attempt++))
            first = false
            polls++
            try {
                when (val read = remote.progress(origin)) {
                    is HermesUpdateProgressResult.Unsupported -> {
                        // An older host with no status route: the version is the only thing left to watch, and only success can be read from it.
                        canFollow = false
                        val status = if (polls % CHECK_EVERY_POLLS == 1) checkQuietly(origin) else null
                        if (status != null && versionChanged(status.currentVersion, from) && !status.updateAvailable) {
                            return succeed(origin, k, status.currentVersion, emptyList())
                        }
                        set(k, HermesUpdateUi.Updating(actionId, UpdateWords.WAITING_NO_LOG, reconnecting = status == null && polls % CHECK_EVERY_POLLS == 1, canFollow = false, startedAtMs = startedAt))
                    }
                    // Expected while Hermes restarts. Not a verdict; keep waiting.
                    is HermesUpdateProgressResult.Failed -> working(reconnecting = true)
                    is HermesUpdateProgressResult.Progress -> {
                        val p = read.progress
                        tail = p.log
                        lastLine = p.log.lastOrNull()?.let { plainLine(it) }.orEmpty().ifBlank { lastLine }
                        // The host's own id for a finished action stands in for ours when it never told us one.
                        if (actionId.isBlank()) p.actionId?.let { actionId = it }
                        // A receipt is ours only when its id is ours. Null or another run's id means "not ours", whatever it says.
                        val receipt = p.receipt?.takeIf { actionId.isNotBlank() && it.actionId == actionId }
                        when (receipt?.outcome) {
                            // The host's outcome decides. A partial run exits with 1 by design, so the exit code never demotes it.
                            UpdateReceipt.Outcome.SUCCESS, UpdateReceipt.Outcome.PARTIAL -> return finish(origin, k, receipt)
                            UpdateReceipt.Outcome.FAILED -> return fail(k, hostWords(receipt) ?: UpdateWords.DIDNT_FINISH, p.log)
                            UpdateReceipt.Outcome.REFUSED -> return fail(k, hostWords(receipt) ?: UpdateWords.REFUSED, p.log)
                            UpdateReceipt.Outcome.INTERRUPTED -> return fail(k, UpdateWords.INTERRUPTED, p.log)
                            // Still running, or a word we do not know: not a verdict.
                            UpdateReceipt.Outcome.RUNNING, UpdateReceipt.Outcome.UNKNOWN, null -> Unit
                        }
                        // No usable outcome of ours: a run that is certainly over (not running, non-zero exit) only breaks the tie
                        // toward "stop waiting", never toward failed.
                        val overWithoutVerdict = p.running == false && p.exitCode != null && p.exitCode != 0
                        stoppedPolls = if (overWithoutVerdict) stoppedPolls + 1 else 0
                        if (stoppedPolls >= STOPPED_POLLS) return unconfirmed(k, startedAt, stopped = true)
                        // The host says this run finished but its receipt is not there yet: give it a few polls, then stop guessing.
                        val markerIsOurs = actionId.isNotBlank() && (p.actionId == actionId || actionId in p.markerIds)
                        if (markerIsOurs) markerWithoutReceipt++
                        if (markerWithoutReceipt >= MARKER_WITHOUT_RECEIPT_POLLS) return unconfirmed(k, startedAt, stopped = true)
                        working(reconnecting = false)
                    }
                }
            } catch (c: CancellationException) { throw c } catch (_: Throwable) {
                // Anything unexpected is treated like a dropped connection: never a dead job showing "Updating" for ever.
                runCatching { working(reconnecting = true) }
            }
            if (monotonic() - began > MAX_FOLLOW_MS) return unconfirmed(k, startedAt)
        }
    }

    /** A success or partial receipt: updated, plus the host's own "one more step" when it has one. */
    private suspend fun finish(origin: String, k: String, receipt: UpdateReceipt) {
        val words = receipt.followUps.mapNotNull { f -> meaningful(f.reason) ?: meaningful(f.step) } + listOfNotNull(
            receipt.userAction?.let { meaningful(it.text) ?: UpdateWords.ONE_MORE_STEP },
        )
        val notices = words.distinct().map { UpdateNotice.parse(plainLine(it, STEP_MAX)) }.filter { it.text.isNotBlank() || it.commands.isNotEmpty() }
        // A partial receipt always asks for something, even when the host did not say what.
        val withFallback = if (receipt.outcome == UpdateReceipt.Outcome.PARTIAL && notices.isEmpty()) listOf(UpdateNotice(UpdateWords.PARTIAL_UNSPECIFIED)) else notices
        succeed(origin, k, receipt.postVersion, withFallback)
    }

    /** A host's word counted only when it says something: blank and the literal "None" (a step that was never set) are absent. */
    private fun meaningful(raw: String?): String? = raw?.trim()?.takeIf { it.isNotEmpty() && !it.equals("none", ignoreCase = true) }

    private suspend fun succeed(origin: String, k: String, version: String?, followUps: List<UpdateNotice>) {
        runCatching { store.clearPending(k); store.clearCheck(k) }
        // The old dashboard reports the old version until it restarts, so what it says now is not trusted: the next open asks again.
        lastStatus.remove(k); verified -= k
        val shown = version?.trim().orEmpty()
        set(k, HermesUpdateUi.Updated(shown, probing = true, probe = null, followUps = followUps))
        val report = try { remote.probe(origin, probeSession(origin)) } catch (c: CancellationException) { throw c } catch (_: Throwable) {
            // A probe that cannot run says so; it never turns a finished update into a failed one.
            UpdateProbeReport(listOf(UpdateProbeItem("probe", "Compatibility check", UpdateProbeItem.Result.FAILED, "Couldn't run the check.")))
        }
        set(k, HermesUpdateUi.Updated(shown, probing = false, probe = report, followUps = followUps))
    }

    private fun fail(k: String, reason: String, log: List<String>) {
        runCatching { store.clearPending(k) }
        val command = lastStatus[k]?.updateCommand?.takeIf(UpdateCommandText::isRunnable)
        set(k, HermesUpdateUi.Failed(plainLine(reason, STEP_MAX), log.takeLast(LOG_TAIL).map { plainLine(it) }.filter(String::isNotBlank), command))
    }

    /** We stopped waiting without a verdict. The update may have finished, so the pending record stays and the next connect looks again. */
    private fun unconfirmed(k: String, startedAt: Long, stopped: Boolean = false) = set(k, HermesUpdateUi.Unconfirmed(startedAt, stopped))

    private fun hostWords(r: UpdateReceipt): String? =
        (meaningful(r.userAction?.text) ?: r.followUps.firstNotNullOfOrNull { meaningful(it.reason) })?.let { plainLine(it, STEP_MAX) }?.takeIf(String::isNotBlank)

    private suspend fun checkQuietly(origin: String): HermesUpdateStatus? =
        try { remote.check(origin, true).takeUnless { it.couldNotCheck } } catch (c: CancellationException) { throw c } catch (_: Throwable) { null }

    // ---- classification ----

    /** What the host says about handling an update by hand: a real command, or words (a steward's name) that read as a message. */
    private fun guidance(message: String, command: String): Pair<String, String> {
        val runnable = UpdateCommandText.isRunnable(command)
        val words = listOf(plainLine(message, STEP_MAX), if (!runnable) plainLine(command, STEP_MAX) else "").filter(String::isNotBlank).distinct().joinToString(" ")
        return words to if (runnable) command.trim() else ""
    }

    private fun classify(s: HermesUpdateStatus): HermesUpdateUi {
        val (words, command) = guidance(s.message, s.updateCommand)
        val managed = (s.installMethod.isNotBlank() && s.installMethod != "git") || (!s.canApply && s.message.isNotBlank())
        return when {
            managed || (s.updateAvailable && !s.canApply) ->
                HermesUpdateUi.ManagedElsewhere(s.currentVersion, words.ifBlank { UpdateWords.MANAGED }, command, s.updateAvailable, clock())
            s.couldNotCheck -> HermesUpdateUi.CantCheck(UpdateWords.HOST_COULD_NOT_CHECK)
            s.updateAvailable -> HermesUpdateUi.Available(s.currentVersion, s.behind, s.summary, s.commits, clock(), s.rollbackTo, s.held, plainLine(s.message, STEP_MAX))
            else -> HermesUpdateUi.UpToDate(s.currentVersion, clock())
        }
    }

    private fun refusal(from: String, r: HermesUpdateStart.Refused): HermesUpdateUi {
        val (words, command) = guidance(r.message, r.command)
        return HermesUpdateUi.ManagedElsewhere(from, words.ifBlank { UpdateWords.MANAGED }, command, updateAvailable = true, checkedAtMs = clock())
    }

    private fun fromRecord(r: UpdateCheckRecord): HermesUpdateUi =
        if (r.updateAvailable) HermesUpdateUi.Available(r.version, r.behind, r.summary, emptyList(), r.atMs) else HermesUpdateUi.UpToDate(r.version, r.atMs)

    private fun versionChanged(now: String, from: String) = now.isNotBlank() && from.isNotBlank() && now != from

    private fun backoff(attempt: Int): Long = BACKOFF_MS.getOrElse(attempt) { BACKOFF_MS.last() }

    companion object {
        const val DAY_MS = 24L * 60 * 60 * 1000
        const val MAX_FOLLOW_MS = 20L * 60 * 1000
        const val PENDING_MAX_AGE_MS = 24L * 60 * 60 * 1000
        /** On a host with no status route, the version is read on the first poll and then every third. */
        private const val CHECK_EVERY_POLLS = 3
        private const val MARKER_WITHOUT_RECEIPT_POLLS = 3
        private const val STOPPED_POLLS = 3
        private const val LOG_TAIL = 30
        private const val STEP_MAX = 600
        private val BACKOFF_MS = listOf(2_000L, 3_000L, 5_000L, 8_000L, 10_000L)
        private val ansi = Regex("\u001B\\[[0-9;?]*[ -/]*[@-~]")
        private val whitespace = Regex("\\s+")

        /** A line from the host made fit for a sentence on screen: no colour codes, one space between words, bounded length. */
        internal fun plainLine(raw: String, max: Int = 140): String {
            val clean = raw.replace(ansi, "").replace(whitespace, " ").trim()
            return if (clean.length > max) clean.take(max - 1) + "…" else clean
        }
    }
}
