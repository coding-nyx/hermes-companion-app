package app.hermes.companion

import app.hermes.companion.data.remote.HostClientPool
import app.hermes.companion.model.HermesUpdateProgressResult
import app.hermes.companion.model.HermesUpdateStart
import app.hermes.companion.model.HermesUpdateStatus
import app.hermes.companion.model.UpdateProbeItem
import app.hermes.companion.model.UpdateProbeReport

/** The real host behind [HermesUpdateController]: one client per host from the shared pool. */
class DashboardUpdateRemote(private val clients: HostClientPool) : HermesUpdateRemote {
    override suspend fun check(origin: String, force: Boolean): HermesUpdateStatus = clients.forOrigin(origin).checkHermesUpdate(origin, force)
    override suspend fun start(origin: String): HermesUpdateStart = clients.forOrigin(origin).startHermesUpdate(origin)
    override suspend fun progress(origin: String): HermesUpdateProgressResult = clients.forOrigin(origin).hermesUpdateProgress(origin)

    override suspend fun probe(origin: String, session: ProbeSession?): UpdateProbeReport {
        val api = clients.forOrigin(origin)
        val items = UpdateProbe.plan(session).map { step ->
            val code = when {
                step.skipReason.isNotEmpty() -> 0
                else -> try {
                    if (step.id == "voice") api.probeVoiceSettings(origin, session?.profileId.orEmpty()) else api.probeRead(origin, step.path.orEmpty())
                } catch (c: kotlinx.coroutines.CancellationException) { throw c } catch (_: Exception) { UpdateProbe.UNREADABLE }
            }
            UpdateProbe.item(step, code)
        }
        return UpdateProbeReport(items)
    }
}

/**
 * The read-only checks run after an update to see whether Companion still works with the new Hermes.
 * Nothing here changes anything on the host. A check that cannot run is reported, never treated as a failed update.
 */
internal object UpdateProbe {
    data class Step(val id: String, val label: String, val path: String?, val optional: Boolean, val skipReason: String = "")

    fun plan(session: ProbeSession?): List<Step> = listOf(
        Step("status", "Host status", "/api/status", optional = false),
        if (session != null) Step("sessions", "Editing chats", "/api/sessions/${enc(session.sessionId)}/mutation-snapshot?profile=${enc(session.profileId)}", optional = true)
        else Step("sessions", "Editing chats", null, optional = true, skipReason = "No chat is open to try."),
        if (session != null) Step("voice", "Voice settings", "", optional = true)
        else Step("voice", "Voice settings", null, optional = true, skipReason = "No agent is selected to try."),
        Step("schedules", "Schedules", "/api/cron/jobs", optional = false),
        Step("addon", "Companion add-on", "/companion/health", optional = true),
    )

    /** Turns one read's HTTP status (-1 = unreachable, 0 = not run) into a plain result. */
    fun item(step: Step, code: Int): UpdateProbeItem = when {
        step.skipReason.isNotEmpty() -> UpdateProbeItem(step.id, step.label, UpdateProbeItem.Result.SKIPPED, step.skipReason)
        code in 200..299 -> UpdateProbeItem(step.id, step.label, UpdateProbeItem.Result.OK)
        (code == 404 || code == 405) && step.optional -> UpdateProbeItem(step.id, step.label, UpdateProbeItem.Result.SKIPPED, "This host doesn't offer it.")
        code == 404 || code == 405 -> UpdateProbeItem(step.id, step.label, UpdateProbeItem.Result.FAILED, "This version of Hermes doesn't offer it.")
        code == 401 || code == 403 -> UpdateProbeItem(step.id, step.label, UpdateProbeItem.Result.FAILED, "This sign-in isn't allowed to use it.")
        code == -1 -> UpdateProbeItem(step.id, step.label, UpdateProbeItem.Result.FAILED, "Couldn't reach the host.")
        code == UNREADABLE -> UpdateProbeItem(step.id, step.label, UpdateProbeItem.Result.FAILED, "Hermes sent an answer Companion couldn't read.")
        else -> UpdateProbeItem(step.id, step.label, UpdateProbeItem.Result.FAILED, "Hermes answered with an error ($code).")
    }

    /** A read that threw something other than a network or HTTP error. */
    const val UNREADABLE = -2

    private fun enc(s: String): String = java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")
}
