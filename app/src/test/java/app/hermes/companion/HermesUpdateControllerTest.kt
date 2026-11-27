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
import app.hermes.companion.model.UpdateFollowUp
import app.hermes.companion.model.UpdateNotice
import app.hermes.companion.model.UpdateNoticeCommand
import app.hermes.companion.model.UpdateProbeItem
import app.hermes.companion.model.UpdateProbeReport
import app.hermes.companion.model.UpdateReceipt
import app.hermes.companion.model.UpdateReceipt.Outcome
import app.hermes.companion.model.UpdateUserAction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Fakes only: no host is contacted. Fixtures follow what the real host sends (its status route's `receipt` with outcome words,
 * `action_id` only when its durable marker matched, the latest receipt of any run as a fallback, `behind: null` for installs
 * that cannot update in place). The fake clocks move when the controller pauses, so waits cost nothing.
 */
class HermesUpdateControllerTest {
    private val origin = "https://lab.example:9119"
    private val other = "https://hub.example:9119"
    private val id = "0a1b2c3d4e5f60718293a4b5c6d7e8f9" // a real action id is 32 hex characters

    // ---- fixtures ----

    private fun status(
        version: String = "0.22.5", behind: Int = 2, available: Boolean = true, canApply: Boolean = true, method: String = "git",
        message: String = "", command: String = "hermes update", couldNotCheck: Boolean = false, summary: String = "Fix cron drift",
        rollbackTo: String = "", held: Boolean = false,
    ) = HermesUpdateStatus(version, available, canApply, behind, summary, command, method, message,
        if (available) listOf(UpdateCommit("a1b2c3d", summary, "hermes", 1_795_600_000L)) else emptyList(), couldNotCheck, rollbackTo, held)

    private fun receipt(
        outcome: Outcome, actionId: String? = id, postVersion: String? = "0.23.0",
        followUps: List<UpdateFollowUp> = emptyList(), userAction: UpdateUserAction? = null,
    ) = UpdateReceipt(actionId, outcome, postVersion, followUps, userAction)

    private fun prog(
        running: Boolean? = true, exitCode: Int? = null, lines: List<String> = listOf("Fetching…"), receipt: UpdateReceipt? = null,
        markers: List<String> = emptyList(), statusId: String? = null,
    ) = HermesUpdateProgressResult.Progress(HermesUpdateProgress(running, exitCode, lines, receipt, markers, statusId))

    /** The autostash notice the host really sends as `user_action.reason` (about 295 characters, whitespace-collapsed). */
    private val stash = "stashed 2 local modification(s) and did NOT restore them. Stash ref stash@{0} (3f9c2a1b7d8e4f5a6b7c8d9e0f1a2b3c4d5e6f70). Review with: git stash show --stat 3f9c2a1b7d8e4f5a6b7c8d9e0f1a2b3c4d5e6f70 Re-apply with: git stash show -p 3f9c2a1b7d8e4f5a6b7c8d9e0f1a2b3c4d5e6f70 | git apply --3way"
    private val sha = "3f9c2a1b7d8e4f5a6b7c8d9e0f1a2b3c4d5e6f70"

    private fun marker(of: String = id) = "=== hermes-update completed $of ==="

    /** What the real host answers once this update finished and its durable marker matched. */
    private fun finished(outcome: Outcome = Outcome.SUCCESS, exit: Int? = 0, r: UpdateReceipt? = receipt(outcome), lines: List<String> = listOf("done", marker())) =
        prog(running = false, exitCode = exit, lines = lines, receipt = r, markers = listOf(id), statusId = id)

    /** The old run's receipt the host falls back to when this action has none of its own. */
    private fun stale(outcome: Outcome, actionId: String? = null) = prog(running = true, receipt = receipt(outcome, actionId, "0.21.0"))

    /** What the host answers right after the dashboard restarted itself mid-update: its registries are gone. */
    private fun restarted() = prog(running = false, exitCode = null, lines = emptyList(), receipt = receipt(Outcome.RUNNING, actionId = null, postVersion = null))

    private fun ArrayDeque<() -> HermesUpdateProgressResult>.then(r: HermesUpdateProgressResult) { addLast { r } }

    private class Fake : HermesUpdateRemote {
        val checkScript = ArrayDeque<() -> HermesUpdateStatus>()
        var checkDefault: (Boolean) -> HermesUpdateStatus = { HermesUpdateStatus() }
        var startImpl: () -> HermesUpdateStart = { HermesUpdateStart.Started("0a1b2c3d4e5f60718293a4b5c6d7e8f9", 1) }
        val progressScript = ArrayDeque<() -> HermesUpdateProgressResult>()
        var progressDefault: () -> HermesUpdateProgressResult = { HermesUpdateProgressResult.Progress(HermesUpdateProgress(true, null, listOf("Fetching…"), null, emptyList(), null)) }
        var probeImpl: suspend (ProbeSession?) -> UpdateProbeReport = { UpdateProbeReport(listOf(UpdateProbeItem("status", "Host status", UpdateProbeItem.Result.OK))) }
        var checks = 0; var starts = 0; var progressCalls = 0; var probes = 0
        var checkGate: CompletableDeferred<Unit>? = null
        val forces = mutableListOf<Boolean>()
        var probeSession: ProbeSession? = null
        override suspend fun check(origin: String, force: Boolean): HermesUpdateStatus { checks++; forces += force; checkGate?.await(); return (checkScript.removeFirstOrNull()?.invoke()) ?: checkDefault(force) }
        override suspend fun start(origin: String): HermesUpdateStart { starts++; return startImpl() }
        override suspend fun progress(origin: String): HermesUpdateProgressResult { progressCalls++; return (progressScript.removeFirstOrNull() ?: progressDefault).invoke() }
        override suspend fun probe(origin: String, session: ProbeSession?): UpdateProbeReport { probes++; probeSession = session; return probeImpl(session) }
    }

    private class MemStore : HermesUpdateStore {
        val checks = mutableMapOf<String, UpdateCheckRecord>(); val pend = mutableMapOf<String, PendingUpdate>()
        var failSavePending = false
        override fun lastCheck(hostKey: String) = checks[hostKey]
        override fun saveCheck(hostKey: String, record: UpdateCheckRecord) { checks[hostKey] = record }
        override fun clearCheck(hostKey: String) { checks.remove(hostKey) }
        override fun pending(hostKey: String) = pend[hostKey]
        override fun savePending(hostKey: String, pending: PendingUpdate) { if (failSavePending) throw IllegalStateException("disk full"); pend[hostKey] = pending }
        override fun clearPending(hostKey: String) { pend.remove(hostKey) }
    }

    private class Rig(scope: CoroutineScope, val fake: Fake = Fake(), val store: MemStore = MemStore(), var now: Long = 10_000_000_000L,
                      session: () -> ProbeSession? = { null }, slow: Boolean = false) {
        var mono = 1_000L
        /** A slow pause really suspends (on virtual time), so a test can watch every state go by; the default moves the clocks only. */
        val controller = HermesUpdateController(fake, store, scope, clock = { now }, monotonic = { mono },
            pause = { now += it; mono += it; if (slow) delay(it) }, probeSession = { session() })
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
    private fun Rig.neverSaidUpdated() = assertTrue("history: $history", history.none { it is HermesUpdateUi.Updated })
    private fun Rig.neverFailed() = assertTrue("history: $history", history.none { it is HermesUpdateUi.Failed })

    // ---- checking and classifying ----

    @Test fun aGitHostBehindIsAvailableWithItsChanges() = runTest {
        val r = rig { fake.checkDefault = { status(behind = 3) } }; track(r)
        r.controller.check(origin)
        val ui = r.ui() as HermesUpdateUi.Available
        assertEquals(3, ui.behind); assertEquals("0.22.5", ui.version); assertEquals("Fix cron drift", ui.summary); assertEquals(1, ui.commits.size)
        assertEquals("", ui.rollbackTo); assertFalse(ui.held)
        assertTrue(r.history.first() is HermesUpdateUi.Checking)
        assertTrue(ui.offersUpdateBadge(r.now))
    }

    @Test fun aHostWithNothingNewIsUpToDate() = runTest {
        val r = rig { fake.checkDefault = { status(available = false, behind = 0) } }
        r.controller.check(origin)
        assertEquals("0.22.5", (r.ui() as HermesUpdateUi.UpToDate).version)
        assertFalse(r.ui().offersUpdateBadge(r.now))
    }

    @Test fun aDockerHostIsBehindNullCannotApplyAndKeepsItsOwnWordsAndCommand() = runTest {
        val r = rig { fake.checkDefault = { status(method = "docker", available = false, canApply = false, behind = -1, couldNotCheck = true,
            message = "Hermes runs in Docker; pull the image.", command = "docker compose pull") } }
        r.controller.check(origin)
        val ui = r.ui() as HermesUpdateUi.ManagedElsewhere
        assertEquals("Hermes runs in Docker; pull the image.", ui.message); assertEquals("docker compose pull", ui.command)
        assertFalse(ui.updateAvailable); assertFalse(ui.offersUpdateBadge(r.now))
        assertTrue(r.store.checks.isEmpty())
    }

    @Test fun aCommitBuildHasNoCommandAndNoneIsMadeUp() = runTest {
        val r = rig { fake.checkDefault = { status(method = "commit-build", available = false, canApply = false, couldNotCheck = true, message = "This is a commit build.", command = "") } }
        r.controller.check(origin)
        val ui = r.ui() as HermesUpdateUi.ManagedElsewhere
        assertEquals("", ui.command); assertEquals("This is a commit build.", ui.message)
    }

    @Test fun aStewardsWordsAreAMessageNotACommandToCopy() = runTest {
        val r = rig { fake.checkDefault = { status(method = "desktop-app", available = false, canApply = false, couldNotCheck = true,
            message = "Updates come from the desktop app.", command = "Manage updates from within the desktop app") } }
        r.controller.check(origin)
        val ui = r.ui() as HermesUpdateUi.ManagedElsewhere
        assertEquals("", ui.command)
        assertEquals("Updates come from the desktop app. Manage updates from within the desktop app", ui.message)
        r.fake.checkDefault = { status(method = "desktop-app", available = false, canApply = false, couldNotCheck = true, message = "", command = "update via Studio") }
        r.controller.dismiss(origin)
        assertEquals("update via Studio", (r.ui() as HermesUpdateUi.ManagedElsewhere).message)
        assertEquals("", (r.ui() as HermesUpdateUi.ManagedElsewhere).command)
    }

    @Test fun anUpdateTheHostCannotApplyStillGetsTheBadgeAndNoUpdateButton() = runTest {
        val r = rig { fake.checkDefault = { status(method = "apt", available = true, canApply = false, message = "", command = "sudo apt install --only-upgrade hermes-agent") } }
        r.controller.check(origin)
        val ui = r.ui() as HermesUpdateUi.ManagedElsewhere
        assertTrue(ui.updateAvailable); assertTrue(ui.offersUpdateBadge(r.now))
        assertEquals("Update Hermes on the computer that runs it.", ui.message)
        assertEquals("sudo apt install --only-upgrade hermes-agent", ui.command)
        r.controller.startUpdate(origin)
        assertEquals(0, r.fake.starts)
        assertTrue("a host that cannot apply is never restored as updatable", r.store.checks.isEmpty())
    }

    @Test fun aGitHostThatCouldNotRunItsCheckIsCantCheckNotUpToDate() = runTest {
        val r = rig { fake.checkDefault = { status(available = false, behind = -1, couldNotCheck = true) } }
        r.controller.check(origin)
        assertTrue(r.ui() is HermesUpdateUi.CantCheck)
        assertTrue(r.store.checks.isEmpty())
    }

    @Test fun aRollbackAndAHeldUpdateAreCarriedToTheScreen() = runTest {
        val r = rig { fake.checkDefault = { status(behind = -1, rollbackTo = "0.22.9", held = true, message = "This release was pulled.") } }
        r.controller.check(origin)
        val ui = r.ui() as HermesUpdateUi.Available
        assertEquals("0.22.9", ui.rollbackTo); assertTrue(ui.held); assertEquals("This release was pulled.", ui.message); assertEquals(-1, ui.behind)
    }

    @Test fun theHostsMessageIsMadePlainBeforeItIsShown() = runTest {
        val r = rig { fake.checkDefault = { status(method = "docker", available = false, canApply = false, couldNotCheck = true, message = "\u001B[31mPull\u001B[0m   the\timage", command = "") } }
        r.controller.check(origin)
        assertEquals("Pull the image", (r.ui() as HermesUpdateUi.ManagedElsewhere).message)
    }

    @Test fun anUnreachableHostIsCantCheckInPlainWords() = runTest {
        val r = rig { fake.checkScript.addLast { throw DashboardException("http_503", "down") } }
        r.controller.check(origin)
        assertEquals("Couldn't reach this host.", (r.ui() as HermesUpdateUi.CantCheck).reason)
        r.fake.checkScript.addLast { throw IOException("timeout") }
        r.controller.check(origin)
        assertTrue(r.ui() is HermesUpdateUi.CantCheck)
        r.fake.checkScript.addLast { throw DashboardException("http_403", "no") }
        r.controller.check(origin)
        assertEquals("This sign-in isn't allowed to update Hermes.", (r.ui() as HermesUpdateUi.CantCheck).reason)
    }

    @Test fun aCheckThatThrowsAnythingIsCantCheckNeverStuckOnChecking() = runTest {
        val r = rig { fake.checkScript.addLast { throw IllegalStateException("boom") } }
        r.controller.check(origin)
        assertTrue(r.ui() is HermesUpdateUi.CantCheck)
    }

    @Test fun aManualCheckIsForcedAndABackgroundOneIsNot() = runTest {
        val r = rig()
        r.controller.check(origin)
        r.controller.check(origin, force = false)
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

    // ---- the daily throttle, restored state and stale badges ----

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
        assertEquals(3, r.fake.checks)
    }

    @Test fun aClockThatWentBackwardsStillGetsACheck() = runTest {
        val r = rig()
        r.store.checks[r.controller.key(origin)] = UpdateCheckRecord(r.now + 3 * DAY, true, 4, "0.22.5", "x") // "checked" in the future
        r.controller.checkIfDue(origin)
        assertEquals(1, r.fake.checks)
    }

    @Test fun aDailyCheckNeverReplacesAResultOnScreen() = runTest {
        val r = rig(); r.controller.check(origin)
        r.fake.progressScript.then(finished())
        r.controller.startUpdate(origin)
        assertTrue(r.ui() is HermesUpdateUi.Updated)
        val before = r.fake.checks
        r.now += 3 * DAY
        r.controller.checkIfDue(origin)
        assertEquals(before, r.fake.checks)
        assertTrue(r.ui() is HermesUpdateUi.Updated)
    }

    @Test fun aRestoredStateShowsTheBadgeBeforeAnyNetworkCall() = runTest {
        val r = rig()
        r.store.checks[r.controller.key(origin)] = UpdateCheckRecord(r.now - 1000, true, 4, "0.22.5", "Fix cron drift")
        r.controller.seed(listOf(origin, other))
        val ui = r.ui() as HermesUpdateUi.Available
        assertEquals(4, ui.behind); assertTrue(ui.offersUpdateBadge(r.now))
        assertEquals(0, r.fake.checks)
        assertEquals(HermesUpdateUi.Unknown, r.ui(other))
    }

    @Test fun aBadgeFromAnOldCheckIsNotShown() = runTest {
        val r = rig()
        r.store.checks[r.controller.key(origin)] = UpdateCheckRecord(r.now - 8 * DAY, true, 4, "0.22.5", "x")
        r.controller.seed(listOf(origin))
        val ui = r.ui() as HermesUpdateUi.Available
        assertFalse("checked 8 days ago", ui.offersUpdateBadge(r.now))
        assertTrue("checked 6 days ago", ui.copy(checkedAtMs = r.now - 6 * DAY).offersUpdateBadge(r.now))
    }

    @Test fun openingTheHostScreenConfirmsARestoredStateOncePerProcess() = runTest {
        val r = rig { fake.checkDefault = { status(available = false, behind = 0) } }
        r.store.checks[r.controller.key(origin)] = UpdateCheckRecord(r.now - 1000, true, 4, "0.22.5", "x")
        r.controller.seed(listOf(origin))
        r.controller.onHostScreenOpened(origin)
        assertEquals(1, r.fake.checks)
        assertTrue(r.ui() is HermesUpdateUi.UpToDate)
        r.controller.onHostScreenOpened(origin)
        assertEquals(1, r.fake.checks)
    }

    @Test fun aSavedHostThatIsNotConnectedIsCheckedWhenItsRowIsSeenOnlyIfItsAnswerIsOld() = runTest {
        val r = rig()
        r.store.checks[r.controller.key(other)] = UpdateCheckRecord(r.now - 1000, false, 0, "0.22.5", "")
        r.controller.checkIfDue(other)
        assertEquals(0, r.fake.checks)
        r.now += 2 * DAY
        r.controller.checkIfDue(other)
        assertEquals(1, r.fake.checks)
    }

    // ---- starting an update ----

    @Test fun onlyAnAvailableUpdateCanBeStartedAndOnlyOnce() = runTest {
        val r = rig()
        r.controller.startUpdate(origin)
        assertEquals(0, r.fake.starts)
        r.fake.checkDefault = { status(available = false, behind = 0) }
        r.controller.check(origin); r.controller.startUpdate(origin)
        assertEquals(0, r.fake.starts)
        r.fake.checkDefault = { status() }
        r.controller.check(origin)
        r.fake.progressScript.then(finished())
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
        assertEquals(PendingUpdate(id, 5_000L, "0.22.5"), store.pending(c.key(origin)))
        c.startUpdate(origin); c.check(origin); c.dismiss(origin)
        assertEquals(1, fake.starts); assertEquals(1, fake.checks)
        fake.progressScript.then(finished())
        gate.complete(Unit)
        assertTrue(c.ui(origin) is HermesUpdateUi.Updated)
        assertNull(store.pending(c.key(origin)))
    }

    @Test fun aPendingRecordThatCannotBeSavedDoesNotStopTheUpdateBeingFollowed() = runTest {
        val r = rig { store.failSavePending = true }
        r.controller.check(origin)
        r.fake.progressScript.then(finished())
        r.controller.startUpdate(origin)
        assertTrue(r.ui() is HermesUpdateUi.Updated)
        assertEquals(1, r.fake.starts)
    }

    // ---- verdicts: only the receipt for THIS update decides ----

    @Test fun aSuccessReceiptOfThisUpdateEndsUpdatedWithTheHostsVersionThenChecksCompatibility() = runTest {
        val r = rig(slow = true); track(r)
        r.controller.check(origin)
        r.fake.progressScript.then(prog(lines = listOf("Fetching…")))
        r.fake.progressScript.then(prog(lines = listOf("Fetching…", "Installing 12 packages")))
        r.fake.progressScript.then(finished())
        r.controller.startUpdate(origin); advanceUntilIdle()
        val done = r.ui() as HermesUpdateUi.Updated
        assertEquals("0.23.0", done.version); assertFalse(done.probing); assertTrue(done.probe!!.works); assertTrue(done.followUps.isEmpty())
        assertEquals(1, r.fake.starts); assertEquals(1, r.fake.probes)
        assertEquals(ProbeSession("s1", "ash"), r.fake.probeSession)
        val order = listOf<(HermesUpdateUi) -> Boolean>(
            { it is HermesUpdateUi.Checking }, { it is HermesUpdateUi.Available },
            { it is HermesUpdateUi.Updating && it.lastLine == UpdateWords.STARTING }, { it is HermesUpdateUi.Updating && it.lastLine == UpdateWords.WORKING },
            { it is HermesUpdateUi.Updating && it.lastLine == "Installing 12 packages" },
            { it is HermesUpdateUi.Updated && it.probing }, { it is HermesUpdateUi.Updated && !it.probing })
        val at = order.map { match -> r.history.indexOfFirst(match) }
        assertTrue("every state appears: $at", at.all { it >= 0 }); assertEquals("in order", at.sorted(), at)
        assertNull(r.store.pending(r.controller.key(origin)))
        // The old dashboard may still report the old version, so nothing from before is kept: the next open asks the host again.
        assertNull(r.store.lastCheck(r.controller.key(origin)))
        assertEquals("no version check was used to reach the verdict", 1, r.fake.checks)
    }

    @Test fun aSuccessReceiptWithNoPostVersionSaysJustUpdatedAndNeverTheOldVersion() = runTest {
        val r = rig(); r.controller.check(origin)
        r.fake.progressScript.then(finished(r = receipt(Outcome.SUCCESS, postVersion = null)))
        r.controller.startUpdate(origin)
        assertEquals("", (r.ui() as HermesUpdateUi.Updated).version)
    }

    @Test fun aProbeThatFindsProblemsIsReportedAndTheUpdateStaysUpdated() = runTest {
        val r = rig { fake.probeImpl = { UpdateProbeReport(listOf(
            UpdateProbeItem("status", "Host status", UpdateProbeItem.Result.OK),
            UpdateProbeItem("schedules", "Schedules", UpdateProbeItem.Result.FAILED, "This version of Hermes doesn't offer it."))) } }
        r.controller.check(origin)
        r.fake.progressScript.then(finished())
        r.controller.startUpdate(origin)
        val done = r.ui() as HermesUpdateUi.Updated
        assertFalse(done.probe!!.works); assertEquals(listOf("Schedules"), done.probe!!.failed.map { it.label })
    }

    @Test fun aProbeThatCannotRunNeverFailsTheUpdate() = runTest {
        val r = rig { fake.probeImpl = { throw IOException("boom") } }
        r.controller.check(origin)
        r.fake.progressScript.then(finished())
        r.controller.startUpdate(origin)
        val done = r.ui() as HermesUpdateUi.Updated
        assertFalse(done.probing); assertEquals(UpdateProbeItem.Result.FAILED, done.probe!!.items.single().result)
    }

    @Test fun doneWhileTheCompatibilityCheckRunsDoesNotStartAnotherCheck() = runTest {
        val gate = CompletableDeferred<Unit>()
        val r = rig { fake.probeImpl = { gate.await(); UpdateProbeReport(listOf(UpdateProbeItem("status", "Host status", UpdateProbeItem.Result.OK))) } }
        r.controller.check(origin)
        r.fake.progressScript.then(finished())
        r.controller.startUpdate(origin)
        assertTrue((r.ui() as HermesUpdateUi.Updated).probing)
        val checks = r.fake.checks
        r.controller.dismiss(origin)
        assertTrue("still showing the result", (r.ui() as HermesUpdateUi.Updated).probing)
        assertEquals(checks, r.fake.checks)
        gate.complete(Unit)
        assertFalse((r.ui() as HermesUpdateUi.Updated).probing)
        r.controller.dismiss(origin)
        assertEquals(checks + 1, r.fake.checks)
    }

    // ---- B2: the host's outcome word decides, not liveness or the version ----

    @Test fun aRunningReceiptKeepsWaitingEvenWhenTheHostSaysNotRunningAndTheVersionChanged() = runTest {
        val r = rig(slow = true); track(r)
        r.controller.check(origin)
        r.fake.checkDefault = { status(version = "0.23.0", available = false, behind = 0) } // the host already reports the new version
        repeat(3) { r.fake.progressScript.then(prog(running = false, exitCode = null, lines = emptyList(), receipt = receipt(Outcome.RUNNING))) }
        r.fake.progressScript.then(finished())
        r.controller.startUpdate(origin); advanceUntilIdle()
        assertEquals("the three running answers were waited out, then the finished one", 4, r.fake.progressCalls)
        assertEquals("the version was never used to decide", 1, r.fake.checks)
        r.neverFailed()
        assertEquals("0.23.0", (r.ui() as HermesUpdateUi.Updated).version)
    }

    @Test fun theDashboardRestartAnswerIsNotAVerdict() = runTest {
        val r = rig(slow = true); track(r); r.controller.check(origin)
        r.fake.progressScript.then(prog(lines = listOf("Restarting services")))
        repeat(3) { r.fake.progressScript.then(restarted()) }
        r.fake.progressScript.then(finished())
        r.controller.startUpdate(origin); advanceUntilIdle()
        assertTrue(r.ui() is HermesUpdateUi.Updated)
        r.neverFailed()
        assertEquals(1, r.history.count { it is HermesUpdateUi.Updated && it.probing })
    }

    @Test fun aPartialReceiptWithTheRealStashNoticeIsUpdatedWithTheHostsCommandsEvenThoughItExitedWithOne() = runTest {
        val r = rig(); r.controller.check(origin)
        r.fake.progressScript.then(finished(Outcome.PARTIAL, exit = 1, r = receipt(Outcome.PARTIAL,
            followUps = listOf(UpdateFollowUp("restart-gateway", "Restart the gateway to finish."), UpdateFollowUp("None", ""), UpdateFollowUp("plugins", "")),
            userAction = UpdateUserAction(stash, "local_changes"))))
        r.controller.startUpdate(origin)
        val done = r.ui() as HermesUpdateUi.Updated
        assertEquals("0.23.0", done.version)
        assertTrue("a partial run exits with 1 by design: it is Updated, never Failed", r.history.none { it is HermesUpdateUi.Failed })
        // "None" and blank steps are absent; a step with no reason stands in for it.
        assertEquals(listOf("Restart the gateway to finish.", "plugins"), done.followUps.take(2).map { it.text })
        val notice = done.followUps.last()
        assertEquals("stashed 2 local modification(s) and did NOT restore them. Stash ref stash@{0} ($sha).", notice.text)
        assertEquals(listOf(
            UpdateNoticeCommand("Review with", "git stash show --stat $sha"),
            UpdateNoticeCommand("Re-apply with", "git stash show -p $sha | git apply --3way"),
        ), notice.commands)
    }

    @Test fun aStashNoticeSurvivesWholeAtItsFullLength() = runTest {
        val long = stash + " " + "x".repeat(150) // still within the host's 500-character cap
        assertTrue(long.length <= 500)
        val r = rig(); r.controller.check(origin)
        r.fake.progressScript.then(finished(Outcome.PARTIAL, exit = 1, r = receipt(Outcome.PARTIAL, userAction = UpdateUserAction(long, "local_changes"))))
        r.controller.startUpdate(origin)
        val notice = (r.ui() as HermesUpdateUi.Updated).followUps.single()
        assertFalse(notice.commands.last().command.endsWith("…"))
        assertTrue(notice.commands.last().command.endsWith("x".repeat(150)))
    }

    @Test fun aUserActionWithNoReasonWeCanReadIsTheGenericOneMoreStepNotAGuess() = runTest {
        val r = rig(); r.controller.check(origin)
        r.fake.progressScript.then(finished(Outcome.PARTIAL, exit = 1, r = receipt(Outcome.PARTIAL, userAction = UpdateUserAction("", "local_changes"))))
        r.controller.startUpdate(origin)
        assertEquals(listOf(UpdateNotice(UpdateWords.ONE_MORE_STEP)), (r.ui() as HermesUpdateUi.Updated).followUps)
    }

    @Test fun aSuccessThatCarriesFollowUpsIsNeverPlainSuccess() = runTest {
        val r = rig(); r.controller.check(origin)
        r.fake.progressScript.then(finished(r = receipt(Outcome.SUCCESS, followUps = listOf(UpdateFollowUp("plugins", "Re-enable the add-on.")))))
        r.controller.startUpdate(origin)
        assertEquals(listOf(UpdateNotice("Re-enable the add-on.")), (r.ui() as HermesUpdateUi.Updated).followUps)
    }

    @Test fun aPartialReceiptThatSaysNothingStillAsksForACheck() = runTest {
        val r = rig(); r.controller.check(origin)
        r.fake.progressScript.then(finished(Outcome.PARTIAL, exit = 1, r = receipt(Outcome.PARTIAL)))
        r.controller.startUpdate(origin)
        assertEquals(listOf(UpdateNotice(UpdateWords.PARTIAL_UNSPECIFIED)), (r.ui() as HermesUpdateUi.Updated).followUps)
    }

    @Test fun aFailedReceiptEndsFailedWithTheLogAndNoRetry() = runTest {
        val r = rig(); r.controller.check(origin)
        r.fake.progressScript.then(prog(lines = listOf("Fetching…")))
        r.fake.progressScript.then(finished(Outcome.FAILED, exit = null, r = receipt(Outcome.FAILED, postVersion = null),
            lines = listOf("Fetching…", "\u001B[31mMerge conflict in cron/jobs.py\u001B[0m", marker())))
        r.controller.startUpdate(origin)
        val failed = r.ui() as HermesUpdateUi.Failed
        assertEquals(UpdateWords.DIDNT_FINISH, failed.reason) // the receipt has no message of its own
        assertEquals(listOf("Fetching…", "Merge conflict in cron/jobs.py", marker()), failed.logTail) // colour codes stripped
        assertEquals("hermes update", failed.command)
        assertEquals(1, r.fake.starts)
        assertNull(r.store.pending(r.controller.key(origin)))
        r.controller.startUpdate(origin)
        assertEquals(1, r.fake.starts)
    }

    @Test fun aFailedReceiptUsesTheHostsFollowUpWordsWhenItHasThem() = runTest {
        val r = rig(); r.controller.check(origin)
        r.fake.progressScript.then(finished(Outcome.FAILED, exit = null, r = receipt(Outcome.FAILED, followUps = listOf(UpdateFollowUp("git", "Local changes would be overwritten.")))))
        r.controller.startUpdate(origin)
        assertEquals("Local changes would be overwritten.", (r.ui() as HermesUpdateUi.Failed).reason)
    }

    @Test fun aFailureOnAHostWhoseCommandIsNotRunnableOffersNoCommand() = runTest {
        val r = rig { fake.checkDefault = { status(command = "") } }; r.controller.check(origin)
        r.fake.progressScript.then(finished(Outcome.FAILED, exit = null, r = receipt(Outcome.FAILED)))
        r.controller.startUpdate(origin)
        assertNull((r.ui() as HermesUpdateUi.Failed).command)
    }

    @Test fun aRefusedReceiptFailsWithTheHostsWording() = runTest {
        val r = rig(); r.controller.check(origin)
        r.fake.progressScript.then(finished(Outcome.REFUSED, exit = null, r = receipt(Outcome.REFUSED, userAction = UpdateUserAction("Commit or stash your changes first.", "preflight"))))
        r.controller.startUpdate(origin)
        assertEquals("Commit or stash your changes first.", (r.ui() as HermesUpdateUi.Failed).reason)
        val r2 = rig(); r2.controller.check(origin)
        r2.fake.progressScript.then(finished(Outcome.REFUSED, exit = null, r = receipt(Outcome.REFUSED)))
        r2.controller.startUpdate(origin)
        assertEquals(UpdateWords.REFUSED, (r2.ui() as HermesUpdateUi.Failed).reason)
    }

    @Test fun anInterruptedReceiptFailsAsInterrupted() = runTest {
        val r = rig(); r.controller.check(origin)
        r.fake.progressScript.then(finished(Outcome.INTERRUPTED, exit = null, r = receipt(Outcome.INTERRUPTED)))
        r.controller.startUpdate(origin)
        assertEquals("The update was interrupted.", (r.ui() as HermesUpdateUi.Failed).reason)
    }

    @Test fun theOutcomeDecidesWhateverTheExitCodeSays() = runTest {
        for ((outcome, exit) in listOf(Outcome.SUCCESS to 0, Outcome.PARTIAL to 1, Outcome.SUCCESS to 2, Outcome.PARTIAL to 0, Outcome.SUCCESS to null)) {
            val r = rig(); r.controller.check(origin)
            r.fake.progressScript.then(finished(outcome, exit = exit, r = receipt(outcome, followUps = if (outcome == Outcome.PARTIAL) listOf(UpdateFollowUp("x", "Do the thing.")) else emptyList())))
            r.controller.startUpdate(origin)
            assertTrue("$outcome with exit $exit is Updated, got ${r.ui()}", r.ui() is HermesUpdateUi.Updated)
        }
    }

    @Test fun aFailedReceiptStaysFailedEvenWithAZeroExitCode() = runTest {
        val r = rig(); r.controller.check(origin)
        r.fake.progressScript.then(finished(Outcome.FAILED, exit = 0, r = receipt(Outcome.FAILED)))
        r.controller.startUpdate(origin)
        assertTrue(r.ui() is HermesUpdateUi.Failed)
    }

    // ---- a run that is certainly over but never said how it ended ----

    @Test fun aRunThatStoppedWithANonZeroExitAndNoReceiptOfOursIsUnconfirmedEarlyNotFailedAndNotAfterTwentyMinutes() = runTest {
        val r = rig(slow = true); track(r); r.controller.check(origin)
        val over = { prog(running = false, exitCode = 2, lines = listOf("preflight refused"), receipt = receipt(Outcome.REFUSED, actionId = "ffffffffffffffffffffffffffffffff")) }
        r.fake.progressDefault = over
        val monoStart = r.mono
        r.controller.startUpdate(origin); advanceUntilIdle()
        val ui = r.ui() as HermesUpdateUi.Unconfirmed
        assertTrue("says it stopped", ui.stopped)
        assertEquals("three polls, not twenty minutes", 3, r.fake.progressCalls)
        assertTrue(r.mono - monoStart < 60_000)
        r.neverFailed(); r.neverSaidUpdated()
        assertEquals("the pending update is kept", id, r.store.pending(r.controller.key(origin))?.actionId)
    }

    @Test fun theEarlyStopNeedsThreeConsecutivePollsAndEveryOtherAnswerResetsIt() = runTest {
        val r = rig(slow = true); track(r); r.controller.check(origin)
        val over = prog(running = false, exitCode = 2, lines = listOf("x"), receipt = null)
        r.fake.progressScript.then(over); r.fake.progressScript.then(over)
        r.fake.progressScript.then(prog(running = true))        // runs again: the count starts over
        r.fake.progressScript.then(over); r.fake.progressScript.then(over)
        r.fake.progressScript.then(finished())                  // a real receipt arrives before the third
        r.controller.startUpdate(origin); advanceUntilIdle()
        assertTrue(r.ui() is HermesUpdateUi.Updated)
        assertEquals(6, r.fake.progressCalls)
    }

    @Test fun aZeroOrMissingExitCodeNeverEndsItEarly() = runTest {
        for (exit in listOf(0, null)) {
            val r = rig(slow = true); r.controller.check(origin)
            r.fake.progressDefault = { prog(running = false, exitCode = exit, lines = listOf("x"), receipt = null) }
            r.controller.startUpdate(origin); advanceUntilIdle()
            assertFalse("exit $exit", (r.ui() as HermesUpdateUi.Unconfirmed).stopped) // only the 20-minute limit ended it
            assertTrue(r.fake.progressCalls > 30)
        }
    }

    @Test fun aRunThatIsStillRunningNeverStopsEarlyWhateverTheExitCode() = runTest {
        val r = rig(slow = true); r.controller.check(origin)
        r.fake.progressDefault = { prog(running = true, exitCode = 2) }
        r.controller.startUpdate(origin); advanceUntilIdle()
        assertFalse((r.ui() as HermesUpdateUi.Unconfirmed).stopped)
    }

    @Test fun aReceiptWordTheAppDoesNotKnowIsNotAVerdict() = runTest {
        val r = rig(slow = true); track(r); r.controller.check(origin)
        r.fake.progressScript.then(prog(running = false, receipt = receipt(Outcome.UNKNOWN)))
        r.fake.progressScript.then(finished())
        r.controller.startUpdate(origin); advanceUntilIdle()
        r.neverFailed()
        assertTrue(r.ui() is HermesUpdateUi.Updated)
    }

    // ---- B1: a receipt only counts when its id is ours ----

    @Test fun aStaleSuccessReceiptWithNoIdIsNeverCreditedToThisUpdate() = runTest {
        val r = rig(slow = true); track(r); r.controller.check(origin)
        r.fake.progressScript.then(stale(Outcome.SUCCESS, actionId = null))
        r.fake.progressScript.then(stale(Outcome.SUCCESS, actionId = null))
        r.fake.progressScript.then(finished(Outcome.FAILED, exit = null, r = receipt(Outcome.FAILED)))
        r.controller.startUpdate(origin); advanceUntilIdle()
        r.neverSaidUpdated()
        assertTrue(r.ui() is HermesUpdateUi.Failed)
        assertEquals("both stale answers were polled past, not believed", 3, r.fake.progressCalls)
    }

    @Test fun aStaleRefusedOrFailedReceiptWithNoIdNeverShowsAnInstantFailure() = runTest {
        val r = rig(slow = true); track(r); r.controller.check(origin)
        r.fake.progressScript.then(stale(Outcome.REFUSED, actionId = null))
        r.fake.progressScript.then(stale(Outcome.FAILED, actionId = null))
        r.fake.progressScript.then(finished())
        r.controller.startUpdate(origin); advanceUntilIdle()
        r.neverFailed()
        assertTrue(r.ui() is HermesUpdateUi.Updated)
    }

    @Test fun anotherRunsReceiptNeverCertifiesThisOne() = runTest {
        val r = rig(slow = true); track(r); r.controller.check(origin)
        r.fake.progressScript.then(stale(Outcome.SUCCESS, actionId = "ffffffffffffffffffffffffffffffff"))
        r.fake.progressScript.then(stale(Outcome.FAILED, actionId = "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee"))
        r.fake.progressScript.then(finished(Outcome.FAILED, exit = null, r = receipt(Outcome.FAILED, followUps = listOf(UpdateFollowUp("net", "Network down.")))))
        r.controller.startUpdate(origin); advanceUntilIdle()
        r.neverSaidUpdated()
        assertEquals("Network down.", (r.ui() as HermesUpdateUi.Failed).reason)
    }

    @Test fun anUpdateAttachedToWithoutAnIdTakesTheHostsIdOnlyOnceItsMarkerMatched() = runTest {
        val r = rig(slow = true) { fake.startImpl = { HermesUpdateStart.AlreadyRunning(null) } }
        track(r); r.controller.check(origin)
        r.fake.progressScript.then(stale(Outcome.SUCCESS, actionId = "dddddddddddddddddddddddddddddddd")) // no id of ours yet: nothing can match
        r.fake.progressScript.then(finished())                                                            // status action_id = ours, receipt id = ours
        r.controller.startUpdate(origin); advanceUntilIdle()
        r.neverFailed()
        assertEquals("0.23.0", (r.ui() as HermesUpdateUi.Updated).version)
    }

    @Test fun theCompletionMarkerAloneIsNotAVerdictAndWithoutAReceiptEndsUnconfirmedNotFailedNotUpdated() = runTest {
        val r = rig(slow = true); track(r); r.controller.check(origin)
        r.fake.progressDefault = { prog(running = false, lines = listOf(marker()), receipt = null, markers = listOf(id), statusId = id) }
        r.controller.startUpdate(origin); advanceUntilIdle()
        assertTrue((r.ui() as HermesUpdateUi.Unconfirmed).stopped)
        r.neverSaidUpdated(); r.neverFailed()
        assertEquals("the pending update is kept so the next connect looks again", id, r.store.pending(r.controller.key(origin))?.actionId)
    }

    @Test fun aMarkerOfAnotherRunIsIgnoredAndTheOneWithOurIdIsPreferred() = runTest {
        val r = rig(slow = true); track(r); r.controller.check(origin)
        val older = "9".repeat(32)
        r.fake.progressScript.then(prog(lines = listOf(marker(older)), markers = listOf(older)))
        r.fake.progressScript.then(prog(running = false, exitCode = 0, lines = listOf(marker(older), marker()), receipt = receipt(Outcome.SUCCESS), markers = listOf(older, id), statusId = id))
        r.controller.startUpdate(origin); advanceUntilIdle()
        assertEquals("0.23.0", (r.ui() as HermesUpdateUi.Updated).version)
        r.neverFailed()
    }

    // ---- never "updated" while running or after a stale receipt (regression net) ----

    @Test fun neverUpdatedWhileTheHostSaysRunningOrFromAnyStaleReceipt() = runTest {
        val r = rig(slow = true); track(r); r.controller.check(origin)
        r.fake.checkDefault = { status(version = "0.23.0", available = false, behind = 0) } // the version already changed
        listOf(
            prog(running = true, receipt = receipt(Outcome.RUNNING)),
            prog(running = false, exitCode = null, lines = emptyList(), receipt = receipt(Outcome.RUNNING, actionId = null)),
            prog(running = true, receipt = receipt(Outcome.SUCCESS, actionId = null)),
            prog(running = false, exitCode = 0, receipt = receipt(Outcome.SUCCESS, actionId = "ffffffffffffffffffffffffffffffff")),
            prog(running = false, exitCode = 0, receipt = receipt(Outcome.PARTIAL, actionId = null)),
            prog(running = false, receipt = receipt(Outcome.UNKNOWN)),
            prog(running = false, receipt = null),
            prog(running = null, receipt = null),
        ).forEach { r.fake.progressScript.then(it) }
        r.fake.progressDefault = { prog(running = true, receipt = receipt(Outcome.RUNNING)) }
        r.controller.startUpdate(origin)
        advanceUntilIdle() // follows the scripted answers and then on to the follow limit
        r.neverSaidUpdated(); r.neverFailed()
        assertTrue("ends honestly unconfirmed: ${r.ui()}", r.ui() is HermesUpdateUi.Unconfirmed)
    }

    // ---- reconnecting, resuming and the follow limit ----

    @Test fun aConnectionLostMidUpdateIsReconnectingNeverFailedAndTheReceiptDecides() = runTest {
        val r = rig(slow = true); track(r); r.controller.check(origin)
        r.fake.progressScript.then(prog(lines = listOf("Restarting services")))
        repeat(4) { r.fake.progressScript.then(HermesUpdateProgressResult.Failed("network", "Couldn't reach the host.")) }
        r.fake.progressScript.then(finished())
        r.controller.startUpdate(origin); advanceUntilIdle()
        assertTrue(r.ui() is HermesUpdateUi.Updated)
        assertTrue(r.history.any { it is HermesUpdateUi.Updating && it.reconnecting })
        r.neverFailed()
        assertEquals("Restarting services", r.history.filterIsInstance<HermesUpdateUi.Updating>().first { it.lastLine.startsWith("Restart") }.lastLine)
    }

    @Test fun anythingUnexpectedWhileFollowingIsTreatedAsReconnectingAndFollowingGoesOn() = runTest {
        val r = rig(slow = true); track(r); r.controller.check(origin)
        r.fake.progressScript.addLast { throw IllegalStateException("parser blew up") }
        r.fake.progressScript.addLast { throw RuntimeException("again") }
        r.fake.progressScript.then(finished())
        r.controller.startUpdate(origin); advanceUntilIdle()
        assertTrue(r.history.any { it is HermesUpdateUi.Updating && it.reconnecting })
        assertTrue(r.ui() is HermesUpdateUi.Updated)
    }

    @Test fun aKilledAppResumesFollowingAndReadsTheReceiptItMissed() = runTest {
        val r = rig(); val key = r.controller.key(origin)
        r.store.pend[key] = PendingUpdate(id, r.now - 60_000, "0.22.5")
        r.fake.progressScript.then(finished())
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
        assertEquals(id, store.pending(first.key(origin))?.actionId)
        firstJob.cancel() // the app is killed with the update still running
        val fake2 = Fake().apply { progressScript.then(finished()) }
        val second = HermesUpdateController(fake2, store, CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()), clock = { now }, pause = { })
        second.onConnected(origin)
        assertEquals("0.23.0", (second.ui(origin) as HermesUpdateUi.Updated).version)
        assertEquals(0, fake2.starts)
    }

    @Test fun anUpdateStartedADayAgoIsNotFollowedAgain() = runTest {
        val r = rig(); val key = r.controller.key(origin)
        r.store.pend[key] = PendingUpdate(id, r.now - 25 * 60 * 60 * 1000L, "0.22.5")
        r.controller.seed(listOf(origin))
        assertEquals(HermesUpdateUi.Unknown, r.ui())
        r.controller.onConnected(origin)
        assertEquals(0, r.fake.progressCalls)
        assertNull(r.store.pending(key))
    }

    @Test fun twentyMinutesWithoutAVerdictIsUnconfirmedNotFailedAndThePendingUpdateIsKept() = runTest {
        val r = rig(); r.controller.check(origin)
        r.fake.progressDefault = { prog(lines = listOf("Still going")) }
        val monoStart = r.mono
        r.controller.startUpdate(origin)
        val ui = r.ui() as HermesUpdateUi.Unconfirmed
        assertTrue(r.mono - monoStart > HermesUpdateController.MAX_FOLLOW_MS)
        assertTrue(ui.startedAtMs > 0)
        assertEquals(id, r.store.pending(r.controller.key(origin))?.actionId)
    }

    @Test fun theFollowLimitUsesTheMonotonicClockSoAWallClockJumpChangesNothing() = runTest {
        val fake = Fake().apply { checkDefault = { status() } }
        var now = 10_000_000_000L; var mono = 1_000L
        val c = HermesUpdateController(fake, MemStore(), CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()), clock = { now }, monotonic = { mono },
            pause = { mono += it; now += 3 * DAY }) // each pause: a few seconds really pass, but the wall clock leaps three days
        c.check(origin)
        fake.progressScript.then(prog()); fake.progressScript.then(prog()); fake.progressScript.then(finished())
        c.startUpdate(origin)
        assertTrue(c.ui(origin) is HermesUpdateUi.Updated)
    }

    @Test fun checkNowAfterAnUnconfirmedUpdateLooksAtThatUpdateAgain() = runTest {
        val r = rig(); r.controller.check(origin)
        r.fake.progressDefault = { prog(lines = listOf("Still going")) }
        r.controller.startUpdate(origin)
        assertTrue(r.ui() is HermesUpdateUi.Unconfirmed)
        r.fake.progressScript.then(finished())
        r.controller.check(origin)
        assertEquals("0.23.0", (r.ui() as HermesUpdateUi.Updated).version)
        assertNull(r.store.pending(r.controller.key(origin)))
        assertEquals("only the first check asked the host for its version", 1, r.fake.checks)
    }

    @Test fun theNextConnectAfterAnUnconfirmedUpdateResumesFollowing() = runTest {
        val r = rig(); r.controller.check(origin)
        r.fake.progressDefault = { prog() }
        r.controller.startUpdate(origin)
        assertTrue(r.ui() is HermesUpdateUi.Unconfirmed)
        r.fake.progressScript.then(finished(Outcome.FAILED, exit = null, r = receipt(Outcome.FAILED)))
        r.controller.onConnected(origin)
        assertTrue(r.ui() is HermesUpdateUi.Failed)
    }

    @Test fun dismissingAResultLooksAtTheHostAgain() = runTest {
        val r = rig(); r.controller.check(origin)
        r.fake.progressScript.then(finished(Outcome.FAILED, exit = null, r = receipt(Outcome.FAILED)))
        r.controller.startUpdate(origin)
        assertTrue(r.ui() is HermesUpdateUi.Failed)
        r.fake.checkDefault = { status(available = false, behind = 0) }
        r.controller.dismiss(origin)
        assertTrue(r.ui() is HermesUpdateUi.UpToDate)
        assertEquals(true, r.fake.forces.last())
    }

    // ---- hosts with no status route, refusals and start failures ----

    @Test fun anOlderHostWithNoStatusRouteIsWatchedByItsVersionAndOnlySuccessCanBeReadFromIt() = runTest {
        val r = rig(slow = true); track(r); r.controller.check(origin)
        r.fake.progressDefault = { HermesUpdateProgressResult.Unsupported }
        r.fake.checkScript.addLast { throw IOException("restarting") }
        r.fake.checkDefault = { status() }
        r.controller.startUpdate(origin)
        advanceUntilIdle() // never shows a failure however long the version stays the same
        assertTrue("stays unconfirmed, not failed: ${r.ui()}", r.ui() is HermesUpdateUi.Unconfirmed)
        r.neverFailed()
        assertEquals(UpdateWords.WAITING_NO_LOG, r.history.filterIsInstance<HermesUpdateUi.Updating>().first { !it.canFollow }.lastLine)
    }

    @Test fun onAnOlderHostANewVersionWithNothingLeftToUpdateIsUpdatedWithThatVersion() = runTest {
        val r = rig(slow = true); r.controller.check(origin)
        r.fake.progressDefault = { HermesUpdateProgressResult.Unsupported }
        r.fake.checkDefault = { status(version = "0.23.0", available = false, behind = 0) }
        r.controller.startUpdate(origin); advanceUntilIdle()
        assertEquals("0.23.0", (r.ui() as HermesUpdateUi.Updated).version)
    }

    @Test fun anOlderHostIsAskedItsVersionOnTheFirstPollAndThenEveryThirdNotEveryTime() = runTest {
        val r = rig(slow = true); r.controller.check(origin)
        r.fake.progressDefault = { HermesUpdateProgressResult.Unsupported }
        r.controller.startUpdate(origin); advanceUntilIdle()
        val polls = r.fake.progressCalls
        assertTrue("polls=$polls", polls > 30)
        val versionChecks = r.fake.checks - 1 // minus the first, ordinary check
        assertTrue("version asked $versionChecks times over $polls polls", versionChecks in (polls / 3)..(polls / 3 + 1))
    }

    @Test fun aRefusalBecomesGuidanceInTheHostsWordsNotAFailureAndNothingIsFollowed() = runTest {
        val r = rig { fake.startImpl = { HermesUpdateStart.Refused("docker_update_unsupported", "Hermes runs in Docker; pull the new image.", "docker compose pull") } }
        r.controller.check(origin)
        r.controller.startUpdate(origin)
        val ui = r.ui() as HermesUpdateUi.ManagedElsewhere
        assertEquals("Hermes runs in Docker; pull the new image.", ui.message); assertEquals("docker compose pull", ui.command)
        assertEquals(0, r.fake.progressCalls)
        assertNull(r.store.pending(r.controller.key(origin)))
    }

    @Test fun aRefusalWithNoCommandShowsNoCommandNotOneFromTheCheck() = runTest {
        val r = rig { fake.startImpl = { HermesUpdateStart.Refused("commit-build", "This is a commit build.", "") } }
        r.controller.check(origin) // the check's own command is "hermes update"
        r.controller.startUpdate(origin)
        assertEquals("", (r.ui() as HermesUpdateUi.ManagedElsewhere).command)
    }

    @Test fun aRefusalThatNamesASteward() = runTest {
        val r = rig { fake.startImpl = { HermesUpdateStart.Refused("dashboard_update_managed_externally", "", "Manage updates from within the desktop app") } }
        r.controller.check(origin)
        r.controller.startUpdate(origin)
        val ui = r.ui() as HermesUpdateUi.ManagedElsewhere
        assertEquals("", ui.command); assertEquals("Manage updates from within the desktop app", ui.message)
    }

    @Test fun anUpdateAlreadyRunningIsAttachedToNotStartedAgain() = runTest {
        val r = rig { fake.startImpl = { HermesUpdateStart.AlreadyRunning(id) } }
        r.controller.check(origin)
        r.fake.progressScript.then(finished())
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
        assertTrue(r.ui(origin).offersUpdateBadge(r.now) && r.ui(other).offersUpdateBadge(r.now))
        r.fake.progressScript.then(finished())
        r.controller.startUpdate(origin)
        assertTrue(r.ui(origin) is HermesUpdateUi.Updated)
        assertTrue(r.ui(other) is HermesUpdateUi.Available)
        assertEquals(1, r.fake.starts)
    }

    // ---- wording ----

    @Test fun logLinesAreMadePlainForTheScreen() {
        assertEquals("Installing 12 packages", HermesUpdateController.plainLine("\u001B[1;32mInstalling\u001B[0m   12\tpackages  "))
        assertEquals(140, HermesUpdateController.plainLine("x".repeat(500)).length)
        assertEquals(300, HermesUpdateController.plainLine("x".repeat(500), 300).length)
        assertEquals("", HermesUpdateController.plainLine("   "))
    }

    @Test fun everyOutcomeHasPlainCopyWithNoJargon() {
        val words = listOf(UpdateWords.STARTING, UpdateWords.WORKING, UpdateWords.RESUMING, UpdateWords.WAITING_NO_LOG, UpdateWords.MANAGED,
            UpdateWords.HOST_COULD_NOT_CHECK, UpdateWords.DIDNT_FINISH, UpdateWords.INTERRUPTED, UpdateWords.REFUSED, UpdateWords.ONE_MORE_STEP,
            UpdateWords.PARTIAL_UNSPECIFIED, UpdateWords.CONNECTION_LOST_ON_START)
        words.forEach { w ->
            listOf("git", "commit-build", "HTTP", "http_", "action_id", "receipt", "MCP", "endpoint", "exit code").forEach { jargon -> assertFalse("'$w' says $jargon", w.contains(jargon, ignoreCase = false)) }
            assertTrue(w.first().isUpperCase())
        }
    }

    private companion object { const val DAY = 24L * 60 * 60 * 1000 }
}
