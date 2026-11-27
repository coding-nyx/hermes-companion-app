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
    const val NO_VERDICT = "Hermes stopped updating without saying whether it worked. Check the host before trying again."
    const val STILL_BEHIND = "Hermes finished but still reports an update. Check the host before trying again."
    const val TIMED_OUT = "Hermes hasn't said whether the update finished. Check the host before trying again."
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
 * The result of an update is decided from the host's durable receipt or completion marker, never from whether
 * the host answers: Hermes restarts mid-update, so a dropped connection is expected and only means "reconnecting".
 * A failed update is never retried automatically. Companion never edits host config.
 */
class HermesUpdateController(
    private val remote: HermesUpdateRemote,
    private val store: HermesUpdateStore,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
    private val pause: suspend (Long) -> Unit = { delay(it) },
    private val probeSession: (String) -> ProbeSession? = { null },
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

    /** Restore the last known state of each saved host so a badge shows before any network call. */
    fun seed(origins: List<String>) {
        origins.forEach { origin ->
            val k = key(origin)
            if (current(k) !is HermesUpdateUi.Unknown) return@forEach
            val pending = store.pending(k)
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

    /** The host screen opened: resume, else confirm with a real check once per process, else honour the daily throttle. */
    fun onHostScreenOpened(origin: String) {
        if (resumePending(origin)) return
        if (key(origin) !in verified) check(origin, force = false) else checkIfDue(origin)
    }

    fun checkIfDue(origin: String) {
        val k = key(origin)
        if (current(k).let { it is HermesUpdateUi.Updating || it is HermesUpdateUi.Checking }) return
        val record = store.lastCheck(k)
        if (record != null && clock() - record.atMs in 0 until DAY_MS) {
            if (current(k) is HermesUpdateUi.Unknown) set(k, fromRecord(record))
            return
        }
        check(origin, force = false)
    }

    /** "Check now" is [force]d; the host then bypasses its own 24 h cache. */
    fun check(origin: String, force: Boolean = true) {
        val k = key(origin)
        if (current(k).let { it is HermesUpdateUi.Updating || it is HermesUpdateUi.Checking }) return
        set(k, HermesUpdateUi.Checking(lastStatus[k]))
        scope.launch {
            val status = try { remote.check(origin, force) } catch (c: CancellationException) { throw c } catch (t: Throwable) {
                set(k, HermesUpdateUi.CantCheck(UpdateWords.cantCheck(t))); return@launch
            }
            lastStatus[k] = status
            verified += k
            set(k, classify(status))
            if (!status.couldNotCheck) store.saveCheck(k, UpdateCheckRecord(clock(), status.updateAvailable, status.behind, status.currentVersion, status.summary))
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
                is HermesUpdateStart.Refused -> set(k, HermesUpdateUi.ManagedElsewhere(
                    version = from, message = started.message.ifBlank { UpdateWords.MANAGED },
                    command = started.command.ifBlank { lastStatus[k]?.updateCommand.orEmpty() }, updateAvailable = true))
                is HermesUpdateStart.Failed -> set(k, HermesUpdateUi.Failed(UpdateWords.startFailed(started.code, started.message), emptyList(), null))
            }
        }
    }

    /** Leave a result (Updated, Failed, a refusal) and look at the host again. */
    fun dismiss(origin: String) {
        val k = key(origin)
        if (current(k).let { it is HermesUpdateUi.Updating || it is HermesUpdateUi.Checking }) return
        set(k, HermesUpdateUi.Unknown)
        check(origin, force = true)
    }

    // ---- following an update ----

    private suspend fun begin(origin: String, k: String, actionId: String, from: String, startedAt: Long) {
        store.savePending(k, PendingUpdate(actionId, startedAt, from))
        set(k, HermesUpdateUi.Updating(actionId, UpdateWords.WORKING, false, true, startedAt))
        follow(origin, k, actionId, from, startedAt, readFirst = false)
    }

    private fun resumePending(origin: String): Boolean {
        val k = key(origin)
        val pending = store.pending(k) ?: return false
        if (jobs[k]?.isActive == true) return true
        set(k, HermesUpdateUi.Updating(pending.actionId, UpdateWords.RESUMING, true, true, pending.startedAtMs))
        jobs[k] = scope.launch { follow(origin, k, pending.actionId, pending.fromVersion, pending.startedAtMs, readFirst = true) }
        return true
    }

    private suspend fun follow(origin: String, k: String, actionId: String, from: String, startedAt: Long, readFirst: Boolean) {
        var attempt = 0
        var unchanged = 0
        var lastLine = ""
        var tail: List<String> = emptyList()
        var canFollow = true
        var first = readFirst
        while (true) {
            if (!first) pause(backoff(attempt++))
            first = false
            when (val read = remote.progress(origin)) {
                is HermesUpdateProgressResult.Unsupported -> {
                    // An older host with no status route: the version is the only thing we can watch.
                    canFollow = false
                    val status = checkQuietly(origin)
                    if (status != null && versionChanged(status.currentVersion, from)) return succeed(origin, k, status.currentVersion, from)
                    set(k, HermesUpdateUi.Updating(actionId, UpdateWords.WAITING_NO_LOG, reconnecting = status == null, canFollow = false, startedAtMs = startedAt))
                }
                is HermesUpdateProgressResult.Failed ->
                    // Expected while Hermes restarts. Not a verdict; keep waiting.
                    set(k, HermesUpdateUi.Updating(actionId, lastLine.ifBlank { UpdateWords.WORKING }, reconnecting = true, canFollow = canFollow, startedAtMs = startedAt))
                is HermesUpdateProgressResult.Progress -> {
                    val p = read.progress
                    tail = p.log
                    val line = p.log.lastOrNull()?.let { plainLine(it) }.orEmpty().ifBlank { lastLine }
                    unchanged = if (line == lastLine) unchanged + 1 else 0
                    lastLine = line
                    // Another run's receipt or marker never certifies this one.
                    val receipt: UpdateReceipt? = p.receipt?.takeIf { actionId.isBlank() || it.actionId == null || it.actionId == actionId }
                    val markerIsOurs = p.completed && (actionId.isBlank() || p.actionId == null || p.actionId == actionId)
                    when {
                        receipt?.outcome == UpdateReceipt.Outcome.FAILED ->
                            return fail(k, receipt.message?.let { plainLine(it) }?.takeIf(String::isNotBlank) ?: UpdateWords.DIDNT_FINISH, p.log)
                        receipt?.outcome == UpdateReceipt.Outcome.SUCCEEDED -> return succeed(origin, k, receipt.version, from)
                        markerIsOurs -> {
                            // The host says it finished but gave no verdict: the version must agree before we say it worked.
                            val status = checkQuietly(origin)
                            when {
                                status == null -> Unit // host still restarting; keep waiting
                                versionChanged(status.currentVersion, from) || !status.updateAvailable -> return succeed(origin, k, status.currentVersion, from)
                                else -> return fail(k, UpdateWords.STILL_BEHIND, p.log)
                            }
                        }
                        p.running == false || (p.running == null && unchanged >= UNKNOWN_RUNNING_POLLS) -> {
                            // No verdict and nothing running: only a changed version is evidence of success.
                            val status = checkQuietly(origin)
                            if (status != null && versionChanged(status.currentVersion, from)) return succeed(origin, k, status.currentVersion, from)
                            if (p.running == false && status != null) return fail(k, UpdateWords.NO_VERDICT, p.log)
                        }
                    }
                    set(k, HermesUpdateUi.Updating(actionId, lastLine.ifBlank { UpdateWords.WORKING }, reconnecting = false, canFollow = canFollow, startedAtMs = startedAt))
                }
            }
            if (clock() - startedAt > MAX_FOLLOW_MS) return fail(k, UpdateWords.TIMED_OUT, tail)
        }
    }

    private suspend fun succeed(origin: String, k: String, versionHint: String?, from: String) {
        store.clearPending(k)
        // The host has only just come back: ask what it reports now, a few times, but never hold the verdict on it.
        var status: HermesUpdateStatus? = null
        for (i in 0 until 3) {
            status = checkQuietly(origin)
            if (status != null) break
            pause(2_000)
        }
        val version = status?.currentVersion?.takeIf(String::isNotBlank) ?: versionHint?.takeIf(String::isNotBlank) ?: from
        if (status != null) {
            lastStatus[k] = status
            verified += k
            if (!status.couldNotCheck) store.saveCheck(k, UpdateCheckRecord(clock(), status.updateAvailable, status.behind, status.currentVersion, status.summary))
        }
        set(k, HermesUpdateUi.Updated(version, probing = true, probe = null))
        val report = try { remote.probe(origin, probeSession(origin)) } catch (c: CancellationException) { throw c } catch (_: Throwable) {
            // A probe that cannot run says so; it never turns a finished update into a failed one.
            UpdateProbeReport(listOf(UpdateProbeItem("probe", "Compatibility check", UpdateProbeItem.Result.FAILED, "Couldn't run the check.")))
        }
        set(k, HermesUpdateUi.Updated(version, probing = false, probe = report))
    }

    private fun fail(k: String, reason: String, log: List<String>) {
        store.clearPending(k)
        set(k, HermesUpdateUi.Failed(reason, log.takeLast(LOG_TAIL).map { plainLine(it) }.filter(String::isNotBlank),
            lastStatus[k]?.updateCommand?.takeIf(String::isNotBlank)))
    }

    private suspend fun checkQuietly(origin: String): HermesUpdateStatus? =
        try { remote.check(origin, true).takeUnless { it.couldNotCheck } } catch (c: CancellationException) { throw c } catch (_: Throwable) { null }

    // ---- classification ----

    private fun classify(s: HermesUpdateStatus): HermesUpdateUi {
        val managed = (s.installMethod.isNotBlank() && s.installMethod != "git") || (!s.canApply && s.message.isNotBlank())
        return when {
            managed -> HermesUpdateUi.ManagedElsewhere(s.currentVersion, s.message.ifBlank { UpdateWords.MANAGED }, s.updateCommand, s.updateAvailable)
            s.couldNotCheck -> HermesUpdateUi.CantCheck(UpdateWords.HOST_COULD_NOT_CHECK)
            s.updateAvailable && s.canApply -> HermesUpdateUi.Available(s.currentVersion, s.behind, s.summary, s.commits, clock())
            s.updateAvailable -> HermesUpdateUi.ManagedElsewhere(s.currentVersion, s.message.ifBlank { UpdateWords.MANAGED }, s.updateCommand, true)
            else -> HermesUpdateUi.UpToDate(s.currentVersion, clock())
        }
    }

    private fun fromRecord(r: UpdateCheckRecord): HermesUpdateUi =
        if (r.updateAvailable) HermesUpdateUi.Available(r.version, r.behind, r.summary, emptyList(), r.atMs) else HermesUpdateUi.UpToDate(r.version, r.atMs)

    private fun versionChanged(now: String, from: String) = now.isNotBlank() && from.isNotBlank() && now != from

    private fun backoff(attempt: Int): Long = BACKOFF_MS.getOrElse(attempt) { BACKOFF_MS.last() }

    companion object {
        const val DAY_MS = 24L * 60 * 60 * 1000
        const val MAX_FOLLOW_MS = 20L * 60 * 1000
        private const val UNKNOWN_RUNNING_POLLS = 4
        private const val LOG_TAIL = 30
        private val BACKOFF_MS = listOf(2_000L, 3_000L, 5_000L, 8_000L, 10_000L)
        private val ansi = Regex("\u001B\\[[0-9;?]*[ -/]*[@-~]")

        /** A log line made fit for a sentence on screen: no colour codes, one space between words, bounded length. */
        internal fun plainLine(raw: String): String {
            val clean = raw.replace(ansi, "").replace(Regex("\\s+"), " ").trim()
            return if (clean.length > 140) clean.take(139) + "…" else clean
        }
    }
}

