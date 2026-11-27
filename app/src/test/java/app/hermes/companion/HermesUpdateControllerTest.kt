package app.hermes.companion

import app.hermes.companion.data.local.HermesUpdateStore
import app.hermes.companion.data.local.PendingUpdate
import app.hermes.companion.data.local.UpdateCheckRecord
import app.hermes.companion.data.remote.DashboardException
import app.hermes.companion.model.HermesUpdateProgress
import app.hermes.companion.model.HermesUpdateProgressResult
import app.hermes.companion.model.HermesUpdateStart
import app.hermes.companion.model.HermesUpdateStatus
import app.hermes.companion.model.HermesUpdateUi
import app.hermes.companion.model.UpdateCommit
import app.hermes.companion.model.UpdateProbeItem
import app.hermes.companion.model.UpdateProbeReport
import app.hermes.companion.model.UpdateReceipt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** Fakes only: no host is contacted. The fake clock moves when the controller pauses, so waits cost nothing. */
class HermesUpdateControllerTest {
    private val origin = "https://lab.example:9119"
    private val other = "https://hub.example:9119"

    // ---- fixtures ----

    private fun status(
        version: String = "0.22.5", behind: Int = 2, available: Boolean = true, canApply: Boolean = true, method: String = "git",
        message: String = "", command: String = "hermes update", couldNotCheck: Boolean = false, summary: String = "Fix cron drift",
    ) = HermesUpdateStatus(version, available, canApply, behind, summary, command, method, message,
        if (available) listOf(UpdateCommit("a1", summary)) else emptyList(), couldNotCheck)

    private fun prog(running: Boolean? = true, lines: List<String> = listOf("Fetching…"), receipt: UpdateReceipt? = null, completed: Boolean = false, id: String? = null) =
        HermesUpdateProgressResult.Progress(HermesUpdateProgress(running, lines, receipt, completed, id))

    private fun receipt(outcome: UpdateReceipt.Outcome, version: String? = "0.23.0", id: String? = "act1", message: String? = null) = UpdateReceipt(id, outcome, version, message)
    private val ok = UpdateReceipt.Outcome.SUCCEEDED
    private val bad = UpdateReceipt.Outcome.FAILED

    private class Fake : HermesUpdateRemote {
        val checkScript = ArrayDeque<() -> HermesUpdateStatus>()
        var checkDefault: (Boolean) -> HermesUpdateStatus = { HermesUpdateStatus() }
        var startImpl: () -> HermesUpdateStart = { HermesUpdateStart.Started("act1", 1) }
        val progressScript = ArrayDeque<HermesUpdateProgressResult>()
        var progressDefault: HermesUpdateProgressResult = HermesUpdateProgressResult.Progress(HermesUpdateProgress(true, listOf("Fetching…"), null, false, null))
        var probeImpl: (ProbeSession?) -> UpdateProbeReport = { UpdateProbeReport(listOf(UpdateProbeItem("status", "Host status", UpdateProbeItem.Result.OK))) }
        var checks = 0; var starts = 0; var progressCalls = 0; var probes = 0
        var checkGate: CompletableDeferred<Unit>? = null
        val forces = mutableListOf<Boolean>()
        var probeSession: ProbeSession? = null
        override suspend fun check(origin: String, force: Boolean): HermesUpdateStatus { checks++; forces += force; checkGate?.await(); return (checkScript.removeFirstOrNull()?.invoke()) ?: checkDefault(force) }
        override suspend fun start(origin: String): HermesUpdateStart { starts++; return startImpl() }
        override suspend fun progress(origin: String): HermesUpdateProgressResult { progressCalls++; return progressScript.removeFirstOrNull() ?: progressDefault }
        override suspend fun probe(origin: String, session: ProbeSession?): UpdateProbeReport { probes++; probeSession = session; return probeImpl(session) }
    }

    private class MemStore : HermesUpdateStore {
        val checks = mutableMapOf<String, UpdateCheckRecord>(); val pend = mutableMapOf<String, PendingUpdate>()
        override fun lastCheck(hostKey: String) = checks[hostKey]
        override fun saveCheck(hostKey: String, record: UpdateCheckRecord) { checks[hostKey] = record }
        override fun pending(hostKey: String) = pend[hostKey]
        override fun savePending(hostKey: String, pending: PendingUpdate) { pend[hostKey] = pending }
        override fun clearPending(hostKey: String) { pend.remove(hostKey) }
    }

    private class Rig(scope: CoroutineScope, val fake: Fake = Fake(), val store: MemStore = MemStore(), var now: Long = 10_000_000_000L,
                      session: () -> ProbeSession? = { null }, slow: Boolean = false) {
        /** A slow pause really suspends (on virtual time), so a test can watch every state go by; the default moves the clock only. */
        val controller = HermesUpdateController(fake, store, scope, clock = { now }, pause = { now += it; if (slow) delay(it) }, probeSession = { session() })
        val history = mutableListOf<HermesUpdateUi>()
    }

    private fun TestScope.rig(slow: Boolean = false, configure: Rig.() -> Unit = {}): Rig {
        val scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job())
        val r = Rig(scope, session = { ProbeSession("s1", "ash") }, slow = slow)
        r.fake.checkDefault = { status() }
        r.configure()
        return r
    }

    /** Records every state this host passes through, so a transition can be asserted, not just the end. */
    private fun TestScope.track(r: Rig, host: String = origin) {
        val scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job())
        scope.launch { r.controller.hosts.collect { map -> map[r.controller.key(host)]?.let { if (r.history.lastOrNull() != it) r.history += it } } }
    }

    private fun Rig.ui(host: String = origin) = controller.ui(host)

    // ---- checking and classifying ----

    @Test fun aGitHostBehindIsAvailableWithItsChanges() = runTest {
        val r = rig { fake.checkDefault = { status(behind = 3) } }; track(r)
        r.controller.check(origin)
        val ui = r.ui() as HermesUpdateUi.Available
        assertEquals(3, ui.behind); assertEquals("0.22.5", ui.version); assertEquals("Fix cron drift", ui.summary); assertEquals(1, ui.commits.size)
        assertTrue(r.history.first() is HermesUpdateUi.Checking)
        assertTrue(ui.offersUpdateBadge)
    }

    @Test fun aHostWithNothingNewIsUpToDate() = runTest {
        val r = rig { fake.checkDefault = { status(available = false, behind = 0) } }
        r.controller.check(origin)
        assertEquals("0.22.5", (r.ui() as HermesUpdateUi.UpToDate).version)
        assertFalse(r.ui().offersUpdateBadge)
    }

    @Test fun aContainerHostIsManagedElsewhereWithItsOwnWordsAndCommand() = runTest {
        val r = rig { fake.checkDefault = { status(method = "docker", available = false, canApply = false, behind = -1, message = "Hermes runs in Docker; pull the image.", command = "docker compose pull") } }
        r.controller.check(origin)
        val ui = r.ui() as HermesUpdateUi.ManagedElsewhere
        assertEquals("Hermes runs in Docker; pull the image.", ui.message); assertEquals("docker compose pull", ui.command)
        assertFalse(ui.updateAvailable); assertFalse(ui.offersUpdateBadge)
    }

    @Test fun anUpdateTheHostCannotApplyStillGetsTheBadgeAndNoUpdateButton() = runTest {
        val r = rig { fake.checkDefault = { status(method = "apt", available = true, canApply = false, message = "") } }
        r.controller.check(origin)
        val ui = r.ui() as HermesUpdateUi.ManagedElsewhere
        assertTrue(ui.updateAvailable); assertTrue(ui.offersUpdateBadge)
        assertEquals("Update Hermes on the computer that runs it.", ui.message)
        r.controller.startUpdate(origin)
        assertEquals(0, r.fake.starts)
    }

    @Test fun aHostThatCouldNotRunItsCheckIsCantCheckNotUpToDate() = runTest {
        val r = rig { fake.checkDefault = { status(available = false, behind = -1, couldNotCheck = true) } }
        r.controller.check(origin)
        assertTrue(r.ui() is HermesUpdateUi.CantCheck)
        assertTrue(r.store.checks.isEmpty())
    }

    @Test fun anUnreachableHostIsCantCheckInPlainWords() = runTest {
        val r = rig { fake.checkScript += { throw DashboardException("http_503", "down") } }
        r.controller.check(origin)
        assertEquals("Couldn't reach this host.", (r.ui() as HermesUpdateUi.CantCheck).reason)
        r.fake.checkScript += { throw IOException("timeout") }
        r.controller.check(origin)
        assertTrue(r.ui() is HermesUpdateUi.CantCheck)
        r.fake.checkScript += { throw DashboardException("http_403", "no") }
        r.controller.check(origin)
        assertEquals("This sign-in isn't allowed to update Hermes.", (r.ui() as HermesUpdateUi.CantCheck).reason)
    }

    @Test fun aManualCheckIsForcedAndABackgroundOneIsNot() = runTest {
        val r = rig()
        r.controller.check(origin)                       // manual
        r.controller.check(origin, force = false)        // background
        assertEquals(listOf(true, false), r.fake.forces)
    }

    @Test fun aCheckWhileCheckingIsIgnored() = runTest {
        val r = rig(); val gate = CompletableDeferred<Unit>(); r.fake.checkGate = gate
        r.controller.check(origin)
        assertTrue(r.ui() is HermesUpdateUi.Checking)
        r.controller.check(origin)
        assertEquals(1, r.fake.checks)
        gate.complete(Unit)
        assertTrue(r.ui() is HermesUpdateUi.Available)
    }

    // ---- the daily throttle ----

    @Test fun theDailyCheckHappensOnceADayPerHost() = runTest {
        val r = rig()
        r.controller.checkIfDue(origin)
        assertEquals(1, r.fake.checks)
        r.now += 23 * 60 * 60 * 1000L
        r.controller.checkIfDue(origin)
        assertEquals(1, r.fake.checks)
        r.now += 2 * 60 * 60 * 1000L
        r.controller.checkIfDue(origin)
        assertEquals(2, r.fake.checks)
        r.controller.checkIfDue(other)
        assertEquals(3, r.fake.checks) // another host has its own clock
    }

    @Test fun aRestoredStateShowsTheBadgeBeforeAnyNetworkCall() = runTest {
        val r = rig()
        r.store.checks[r.controller.key(origin)] = UpdateCheckRecord(r.now - 1000, true, 4, "0.22.5", "Fix cron drift")
        r.controller.seed(listOf(origin, other))
        val ui = r.ui() as HermesUpdateUi.Available
        assertEquals(4, ui.behind); assertTrue(ui.offersUpdateBadge)
        assertEquals(0, r.fake.checks)
        assertEquals(HermesUpdateUi.Unknown, r.ui(other))
    }

    @Test fun openingTheHostScreenConfirmsARestoredStateOncePerProcess() = runTest {
        val r = rig { fake.checkDefault = { status(available = false, behind = 0) } }
        r.store.checks[r.controller.key(origin)] = UpdateCheckRecord(r.now - 1000, true, 4, "0.22.5", "x")
        r.controller.seed(listOf(origin))
        r.controller.onHostScreenOpened(origin)
        assertEquals(1, r.fake.checks)
        assertTrue(r.ui() is HermesUpdateUi.UpToDate)
        r.controller.onHostScreenOpened(origin)
        assertEquals(1, r.fake.checks) // verified now: the daily throttle applies
    }

    // ---- starting an update ----

    @Test fun onlyAnAvailableUpdateCanBeStartedAndOnlyOnce() = runTest {
        val r = rig()
        r.controller.startUpdate(origin)                 // Unknown
        assertEquals(0, r.fake.starts)
        r.fake.checkDefault = { status(available = false, behind = 0) }
        r.controller.check(origin); r.controller.startUpdate(origin) // UpToDate
        assertEquals(0, r.fake.starts)
        r.fake.checkDefault = { status() }
        r.controller.check(origin)
        r.fake.progressDefault = prog()
        r.fake.progressScript += prog(running = false, receipt = receipt(ok))
        r.controller.startUpdate(origin)
        assertEquals(1, r.fake.starts)
    }

    @Test fun aSecondTapOrCheckWhileUpdatingChangesNothingAndThePendingUpdateIsSaved() = runTest {
        val gate = CompletableDeferred<Unit>()
        val fake = Fake().apply { checkDefault = { status() } }
        val store = MemStore(); var now = 5_000L
        val c = HermesUpdateController(fake, store, CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()), clock = { now }, pause = { gate.await(); now += it })
        c.check(origin); c.startUpdate(origin)
        assertTrue(c.ui(origin) is HermesUpdateUi.Updating)
        // While it runs, the id and the version it started from are saved so a restart can resume.
        assertEquals(PendingUpdate("act1", 5_000L, "0.22.5"), store.pending(c.key(origin)))
        c.startUpdate(origin); c.check(origin); c.dismiss(origin)
        assertEquals(1, fake.starts); assertEquals(1, fake.checks)
        fake.progressScript += prog(running = false, receipt = receipt(ok))
        gate.complete(Unit)
        assertTrue(c.ui(origin) is HermesUpdateUi.Updated)
        assertNull(store.pending(c.key(origin)))
    }

    // ---- a successful update ----

    @Test fun aSuccessfulUpdateEndsFromTheReceiptThenChecksCompatibility() = runTest {
        val r = rig(slow = true) { fake.checkDefault = { status(version = "0.23.0", available = false, behind = 0) } }
        track(r)
        r.fake.checkScript += { status() }
        r.controller.check(origin)
        r.fake.progressScript += prog(lines = listOf("Fetching…"))
        r.fake.progressScript += prog(lines = listOf("Fetching…", "Installing 12 packages"))
        r.fake.progressScript += prog(running = false, lines = listOf("done", "=== hermes-update completed act1 ==="), receipt = receipt(ok), completed = true, id = "act1")
        r.controller.startUpdate(origin); advanceUntilIdle()
        val done = r.ui() as HermesUpdateUi.Updated
        assertEquals("0.23.0", done.version); assertFalse(done.probing); assertTrue(done.probe!!.works)
        assertEquals(1, r.fake.starts); assertEquals(1, r.fake.probes)
        assertEquals(ProbeSession("s1", "ash"), r.fake.probeSession)
        // The states it went through, in order.
        val order = listOf<(HermesUpdateUi) -> Boolean>(
            { it is HermesUpdateUi.Checking }, { it is HermesUpdateUi.Available },
            { it is HermesUpdateUi.Updating && it.lastLine == UpdateWords.STARTING }, { it is HermesUpdateUi.Updating && it.lastLine == UpdateWords.WORKING },
            { it is HermesUpdateUi.Updating && it.lastLine == "Installing 12 packages" },
            { it is HermesUpdateUi.Updated && it.probing }, { it is HermesUpdateUi.Updated && !it.probing })
        val at = order.map { match -> r.history.indexOfFirst(match) }
        assertTrue("every state appears: $at", at.all { it >= 0 }); assertEquals("in order", at.sorted(), at)
        // Pending is cleared, and the new version is what the next daily check remembers.
        assertNull(r.store.pending(r.controller.key(origin)))
        assertFalse(r.store.lastCheck(r.controller.key(origin))!!.updateAvailable)
    }

    @Test fun aProbeThatFindsProblemsIsReportedAndTheUpdateStaysUpdated() = runTest {
        val r = rig { fake.probeImpl = { UpdateProbeReport(listOf(
            UpdateProbeItem("status", "Host status", UpdateProbeItem.Result.OK),
            UpdateProbeItem("schedules", "Schedules", UpdateProbeItem.Result.FAILED, "This version of Hermes doesn't offer it."))) } }
        r.controller.check(origin)
        r.fake.progressScript += prog(running = false, receipt = receipt(ok))
        r.controller.startUpdate(origin)
        val done = r.ui() as HermesUpdateUi.Updated
        assertFalse(done.probe!!.works); assertEquals(listOf("Schedules"), done.probe!!.failed.map { it.label })
    }

    @Test fun aProbeThatCannotRunNeverFailsTheUpdate() = runTest {
        val r = rig { fake.probeImpl = { throw IOException("boom") } }
        r.controller.check(origin)
        r.fake.progressScript += prog(running = false, receipt = receipt(ok))
        r.controller.startUpdate(origin)
        val done = r.ui() as HermesUpdateUi.Updated
        assertFalse(done.probing); assertEquals(UpdateProbeItem.Result.FAILED, done.probe!!.items.single().result)
    }

    @Test fun theVersionIsReadAfterTheRestartWithAFewTriesAndFallsBackToTheReceipt() = runTest {
        val r = rig(); r.controller.check(origin)
        r.fake.progressScript += prog(running = false, receipt = receipt(ok, version = "0.23.0"))
        r.fake.checkScript += { throw IOException("restarting") }
        r.fake.checkScript += { throw IOException("restarting") }
        r.fake.checkScript += { throw IOException("restarting") }
        r.controller.startUpdate(origin)
        assertEquals("0.23.0", (r.ui() as HermesUpdateUi.Updated).version) // from the receipt: all three reads failed
    }

    // ---- a dropped connection is not a verdict ----

    @Test fun aConnectionLostMidUpdateIsReconnectingNeverFailedAndTheReceiptDecides() = runTest {
        val r = rig(slow = true); track(r); r.controller.check(origin)
        r.fake.progressScript += prog(lines = listOf("Restarting services"))
        repeat(4) { r.fake.progressScript += HermesUpdateProgressResult.Failed("network", "Couldn't reach the host.") }
        r.fake.progressScript += prog(running = false, lines = listOf("=== hermes-update completed act1 ==="), receipt = receipt(ok), completed = true)
        r.controller.startUpdate(origin); advanceUntilIdle()
        assertTrue(r.ui() is HermesUpdateUi.Updated)
        assertTrue(r.history.any { it is HermesUpdateUi.Updating && it.reconnecting })
        assertTrue(r.history.none { it is HermesUpdateUi.Failed })
        assertEquals("Restarting services", r.history.filterIsInstance<HermesUpdateUi.Updating>().first { it.lastLine.startsWith("Restart") }.lastLine)
    }

    @Test fun aKilledAppResumesFollowingAndReadsTheReceiptItMissed() = runTest {
        val r = rig(); val key = r.controller.key(origin)
        r.store.pend[key] = PendingUpdate("act9", r.now - 60_000, "0.22.5")
        r.fake.progressScript += prog(running = false, lines = listOf("=== hermes-update completed act9 ==="), receipt = receipt(ok, version = "0.23.0", id = "act9"), completed = true)
        r.fake.checkDefault = { status(version = "0.23.0", available = false, behind = 0) }
        r.controller.seed(listOf(origin))
        assertTrue(r.ui() is HermesUpdateUi.Updating) // never offers a second update meanwhile
        r.controller.onConnected(origin)
        assertEquals("0.23.0", (r.ui() as HermesUpdateUi.Updated).version)
        assertEquals(0, r.fake.starts)
        assertNull(r.store.pending(key))
    }

    @Test fun aNewControllerOnTheSameStoreResumesAnUpdateThatWasInFlight() = runTest {
        val store = MemStore(); val now = 7_000L
        val firstJob = Job()
        val first = HermesUpdateController(Fake().apply { checkDefault = { status() } }, store,
            CoroutineScope(UnconfinedTestDispatcher(testScheduler) + firstJob), clock = { now }, pause = { awaitCancellation() })
        first.check(origin); first.startUpdate(origin)
        assertEquals("act1", store.pending(first.key(origin))?.actionId)
        firstJob.cancel() // the app is killed with the update still running
        val fake2 = Fake().apply {
            progressScript += prog(running = false, receipt = receipt(ok, version = "0.23.0"))
            checkDefault = { status(version = "0.23.0", available = false, behind = 0) }
        }
        val second = HermesUpdateController(fake2, store, CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()), clock = { now }, pause = { })
        second.onConnected(origin)
        assertEquals("0.23.0", (second.ui(origin) as HermesUpdateUi.Updated).version)
        assertEquals(0, fake2.starts)
    }

    // ---- failures ----

    @Test fun aFailureReceiptEndsFailedWithTheReasonTheLogAndNoRetry() = runTest {
        val r = rig(); r.controller.check(origin)
        r.fake.progressScript += prog(lines = listOf("Fetching…"))
        r.fake.progressScript += prog(running = false, lines = listOf("Fetching…", "\u001B[31mMerge conflict in cron/jobs.py\u001B[0m"),
            receipt = receipt(bad, message = "Merge conflict in cron/jobs.py"))
        r.controller.startUpdate(origin)
        val failed = r.ui() as HermesUpdateUi.Failed
        assertEquals("Merge conflict in cron/jobs.py", failed.reason)
        assertEquals(listOf("Fetching…", "Merge conflict in cron/jobs.py"), failed.logTail) // colour codes stripped
        assertEquals("hermes update", failed.command)
        assertEquals(1, r.fake.starts)
        assertNull(r.store.pending(r.controller.key(origin)))
        r.controller.startUpdate(origin)                 // Failed is not Available: nothing happens
        assertEquals(1, r.fake.starts)
    }

    @Test fun dismissingAResultLooksAtTheHostAgain() = runTest {
        val r = rig(); r.controller.check(origin)
        r.fake.progressScript += prog(running = false, receipt = receipt(bad, message = "boom"))
        r.controller.startUpdate(origin)
        assertTrue(r.ui() is HermesUpdateUi.Failed)
        r.fake.checkDefault = { status(available = false, behind = 0) }
        r.controller.dismiss(origin)
        assertTrue(r.ui() is HermesUpdateUi.UpToDate)
        assertEquals(true, r.fake.forces.last())
    }

    @Test fun aStoppedUpdateWithNoVerdictAndTheSameVersionFailsHonestly() = runTest {
        val r = rig(); r.controller.check(origin)
        r.fake.progressScript += prog(running = false, lines = listOf("Fetching…"))
        r.controller.startUpdate(origin)
        assertEquals(UpdateWords.NO_VERDICT, (r.ui() as HermesUpdateUi.Failed).reason)
    }

    @Test fun aStoppedUpdateWithNoVerdictButANewVersionIsUpdated() = runTest {
        val r = rig(); r.controller.check(origin)
        r.fake.progressScript += prog(running = false)
        r.fake.checkDefault = { status(version = "0.23.0", available = false, behind = 0) }
        r.controller.startUpdate(origin)
        assertEquals("0.23.0", (r.ui() as HermesUpdateUi.Updated).version)
    }

    @Test fun theCompletionMarkerAloneNeedsTheVersionToAgree() = runTest {
        val r = rig(); r.controller.check(origin)
        r.fake.progressScript += prog(running = false, lines = listOf("=== hermes-update completed act1 ==="), completed = true, id = "act1")
        r.fake.checkScript += { status() } // still reports an update: not a success
        r.controller.startUpdate(origin)
        assertEquals(UpdateWords.STILL_BEHIND, (r.ui() as HermesUpdateUi.Failed).reason)
    }

    @Test fun aMarkerWithTheHostStillRestartingKeepsWaiting() = runTest {
        val r = rig(); r.controller.check(origin)
        r.fake.progressScript += prog(running = false, lines = listOf("=== hermes-update completed act1 ==="), completed = true, id = "act1")
        r.fake.checkScript += { throw IOException("restarting") }
        r.fake.progressScript += prog(running = false, lines = listOf("=== hermes-update completed act1 ==="), completed = true, id = "act1", receipt = receipt(ok))
        r.controller.startUpdate(origin)
        assertTrue(r.ui() is HermesUpdateUi.Updated)
    }

    @Test fun anotherRunsReceiptNeverCertifiesThisOne() = runTest {
        val r = rig(); r.controller.check(origin)
        r.fake.progressScript += prog(running = true, receipt = receipt(ok, id = "old-run"), lines = listOf("Fetching…"))
        r.fake.progressScript += prog(running = false, receipt = receipt(bad, id = "act1", message = "network down"))
        r.controller.startUpdate(origin)
        assertEquals("network down", (r.ui() as HermesUpdateUi.Failed).reason) // the stale "success" was ignored
    }

    @Test fun anUpdateThatNeverReportsEndsFailedAfterTwentyMinutes() = runTest {
        val r = rig(); r.controller.check(origin)
        r.fake.progressDefault = prog(lines = listOf("Still going"))
        val start = r.now
        r.controller.startUpdate(origin)
        val failed = r.ui() as HermesUpdateUi.Failed
        assertEquals(UpdateWords.TIMED_OUT, failed.reason); assertEquals(listOf("Still going"), failed.logTail)
        assertTrue(r.now - start > HermesUpdateController.MAX_FOLLOW_MS)
        assertNull(r.store.pending(r.controller.key(origin)))
    }

    @Test fun aHostThatDoesNotSayIfItIsRunningWaitsUnlessTheVersionChanges() = runTest {
        val r = rig(); r.controller.check(origin)
        repeat(6) { r.fake.progressScript += prog(running = null, lines = listOf("same line")) }
        r.fake.checkDefault = { status(version = "0.23.0", available = false, behind = 0) } // seen once the line stops changing
        r.controller.startUpdate(origin)
        assertEquals("0.23.0", (r.ui() as HermesUpdateUi.Updated).version)
    }

    // ---- hosts that cannot follow, refuse, or fail to start ----

    @Test fun anOlderHostWithNoStatusRouteIsWatchedByItsVersion() = runTest {
        val r = rig(slow = true); track(r); r.controller.check(origin)
        r.fake.progressDefault = HermesUpdateProgressResult.Unsupported
        r.fake.checkScript += { throw IOException("restarting") }
        r.fake.checkScript += { status() }
        r.fake.checkDefault = { status(version = "0.23.0", available = false, behind = 0) }
        r.controller.startUpdate(origin); advanceUntilIdle()
        assertEquals("0.23.0", (r.ui() as HermesUpdateUi.Updated).version)
        val waiting = r.history.filterIsInstance<HermesUpdateUi.Updating>().first { !it.canFollow }
        assertEquals(UpdateWords.WAITING_NO_LOG, waiting.lastLine)
    }

    @Test fun aRefusalBecomesGuidanceNotAFailureAndNothingIsFollowed() = runTest {
        val r = rig { fake.startImpl = { HermesUpdateStart.Refused("dashboard_update_managed_externally", "Updates are managed by the launcher.", "") } }
        r.controller.check(origin)
        r.controller.startUpdate(origin)
        val ui = r.ui() as HermesUpdateUi.ManagedElsewhere
        assertEquals("Updates are managed by the launcher.", ui.message)
        assertEquals("hermes update", ui.command) // the host gave none; the check's command is kept
        assertEquals(0, r.fake.progressCalls)
        assertNull(r.store.pending(r.controller.key(origin)))
    }

    @Test fun anUpdateAlreadyRunningIsAttachedToNotStartedAgain() = runTest {
        val r = rig { fake.startImpl = { HermesUpdateStart.AlreadyRunning("zz9") } }
        r.controller.check(origin)
        r.fake.progressScript += prog(running = false, receipt = receipt(ok, id = "zz9"))
        r.controller.startUpdate(origin)
        assertTrue(r.ui() is HermesUpdateUi.Updated)
        assertEquals(1, r.fake.starts)
    }

    @Test fun aStartThatLostItsConnectionSaysTheUpdateMayStillBeRunning() = runTest {
        val r = rig { fake.startImpl = { HermesUpdateStart.Failed("network", "") } }
        r.controller.check(origin)
        r.controller.startUpdate(origin)
        assertEquals(UpdateWords.CONNECTION_LOST_ON_START, (r.ui() as HermesUpdateUi.Failed).reason)
        assertNull(r.store.pending(r.controller.key(origin)))
        assertEquals(0, r.fake.progressCalls)
    }

    @Test fun aStartThatThrowsIsFailedNotACrash() = runTest {
        val r = rig { fake.startImpl = { throw IllegalStateException("boom") } }
        r.controller.check(origin)
        r.controller.startUpdate(origin)
        assertTrue(r.ui() is HermesUpdateUi.Failed)
    }

    @Test fun aForbiddenStartExplainsInPlainWords() = runTest {
        val r = rig { fake.startImpl = { HermesUpdateStart.Failed("http_403", "admin required") } }
        r.controller.check(origin)
        r.controller.startUpdate(origin)
        assertEquals("This sign-in isn't allowed to update Hermes.", (r.ui() as HermesUpdateUi.Failed).reason)
    }

    // ---- hosts are independent ----

    @Test fun updatingOneHostLeavesTheOthersBadgeAlone() = runTest {
        val r = rig(); r.controller.check(origin); r.controller.check(other)
        assertTrue(r.ui(origin).offersUpdateBadge && r.ui(other).offersUpdateBadge)
        r.fake.progressScript += prog(running = false, receipt = receipt(ok))
        r.controller.startUpdate(origin)
        assertTrue(r.ui(origin) is HermesUpdateUi.Updated)
        assertTrue(r.ui(other) is HermesUpdateUi.Available)
        assertEquals(1, r.fake.starts)
    }

    // ---- wording ----

    @Test fun logLinesAreMadePlainForTheScreen() {
        assertEquals("Installing 12 packages", HermesUpdateController.plainLine("\u001B[1;32mInstalling\u001B[0m   12\tpackages  "))
        assertEquals(140, HermesUpdateController.plainLine("x".repeat(500)).length)
        assertEquals("", HermesUpdateController.plainLine("   "))
    }

    @Test fun everyCheckOutcomeHasPlainCopyWithNoJargon() {
        val words = listOf(UpdateWords.STARTING, UpdateWords.WORKING, UpdateWords.RESUMING, UpdateWords.WAITING_NO_LOG, UpdateWords.MANAGED,
            UpdateWords.HOST_COULD_NOT_CHECK, UpdateWords.DIDNT_FINISH, UpdateWords.NO_VERDICT, UpdateWords.STILL_BEHIND, UpdateWords.TIMED_OUT, UpdateWords.CONNECTION_LOST_ON_START)
        words.forEach { w ->
            listOf("git", "commit-build", "HTTP", "http_", "action_id", "receipt", "MCP", "endpoint").forEach { jargon -> assertFalse("'$w' says $jargon", w.contains(jargon, ignoreCase = false)) }
            assertTrue(w.first().isUpperCase())
        }
    }
}
