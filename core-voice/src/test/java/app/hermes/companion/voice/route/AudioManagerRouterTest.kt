package app.hermes.companion.voice.route

import android.media.AudioDeviceInfo
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AudioManagerRouterTest {
    /** A phone as Android leaves it: earpiece and speaker, with the earpiece as the platform default. */
    private fun phone() = FakePort().apply { communication += listOf(EARPIECE, SPEAKER); active = EARPIECE }

    private fun TestScope.router(port: FakePort, grace: Long = 1_200) =
        AudioManagerRouter(port, UnconfinedTestDispatcher(testScheduler), settleMs = 2_000, bluetoothSettleMs = 4_000, removalGraceMs = grace)

    /** Device callbacks arrive a few milliseconds after the change, as they do through a handler. */
    private fun TestScope.asynchronous(port: FakePort) {
        port.deliver = { cb -> backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { delay(5); cb() } }
    }

    private fun TestScope.history(router: AudioManagerRouter): List<RouteState> {
        val seen = mutableListOf<RouteState>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { router.state.toList(seen) }
        return seen
    }

    // ---- the rules ----

    @Test fun withNoHeadsetTheSpeakerIsUsedAndTheEarpieceNever() = runTest {
        val port = phone(); val router = router(port)
        assertTrue(router.start())
        val state = router.state.value
        assertEquals(RouteKind.SPEAKER, state.active?.kind)
        assertTrue(state.automatic)
        assertEquals(listOf(SPEAKER.id), port.requested)
        assertEquals(SPEAKER.id, port.active?.id)
        assertEquals(setOf(RouteKind.EARPIECE, RouteKind.SPEAKER), state.available.map { it.kind }.toSet())
    }

    @Test fun aHeadsetAlreadyConnectedAtStartIsUsedWithoutAnAnnouncement() = runTest {
        val port = phone().apply { communication += listOf(WIRED, BUDS, HEARING) }; val router = router(port)
        router.start()
        assertEquals("Bluetooth beats wired, hearing aid and speaker", RouteKind.BLUETOOTH, router.state.value.active?.kind)
        assertEquals("Galaxy Buds2", router.state.value.active?.label)
        assertNull("a headset that was already there is not news", router.state.value.notice)
    }

    @Test fun wiredBeatsHearingAidBeatsSpeaker() {
        val routes = RouteRules.routes(listOf(SPEAKER, HEARING, WIRED), emptyList())
        assertEquals(RouteKind.WIRED, RouteRules.automatic(routes)?.kind)
        assertEquals(RouteKind.HEARING_AID, RouteRules.automatic(routes.filter { it.kind != RouteKind.WIRED })?.kind)
        assertEquals(RouteKind.SPEAKER, RouteRules.automatic(routes.filter { !it.isHeadset })?.kind)
    }

    @Test fun automaticSkipsBlockedRoutesAndEndsAtTheSpeaker() {
        val routes = RouteRules.routes(listOf(EARPIECE, SPEAKER, WIRED, BUDS), emptyList())
        assertEquals(RouteKind.WIRED, RouteRules.automatic(routes, setOf(BUDS.id))?.kind)
        assertEquals(RouteKind.SPEAKER, RouteRules.automatic(routes, setOf(BUDS.id, WIRED.id))?.kind)
        assertEquals(RouteKind.EARPIECE, RouteRules.automatic(routes, setOf(BUDS.id, WIRED.id, SPEAKER.id))?.kind)
    }

    @Test fun aHeadsetThatArrivesMidCallTakesOverAtOnceAndSaysSo() = runTest {
        val port = phone(); asynchronous(port); val router = router(port); router.start()
        port.plug(BUDS)
        advanceTimeBy(10)
        assertEquals(RouteKind.BLUETOOTH, router.state.value.active?.kind)
        assertEquals(RouteNotice.HEADSET_CONNECTED, router.state.value.notice)
        router.clearNotice()
        assertNull(router.state.value.notice)
    }

    @Test fun aManualPickHoldsWhenAHeadsetArrivesAndAutomaticTakesItBack() = runTest {
        val port = phone(); val router = router(port); router.start()
        assertTrue(router.select(EARPIECE.id))
        assertEquals(RouteKind.EARPIECE, router.state.value.active?.kind)
        assertFalse(router.state.value.automatic)
        port.plug(BUDS)
        assertEquals("the caller's choice wins over the rules", RouteKind.EARPIECE, router.state.value.active?.kind)
        assertTrue(router.automatic())
        assertEquals(RouteKind.BLUETOOTH, router.state.value.active?.kind)
        assertTrue(router.state.value.automatic)
    }

    @Test fun aManualPickThatDisappearsFallsBackToTheRules() = runTest {
        val port = phone().apply { communication += BUDS }; val router = router(port); router.start()
        assertTrue(router.select(SPEAKER.id))
        assertEquals(RouteKind.SPEAKER, router.state.value.active?.kind)
        port.unplug(SPEAKER.id)
        port.plug(DeviceInfo(9, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, "Speaker"))
        assertTrue(router.state.value.automatic)
        assertEquals(RouteKind.BLUETOOTH, router.state.value.active?.kind)
    }

    @Test fun selectingARouteThatIsNotAvailableIsRefused() = runTest {
        val router = router(phone()); router.start()
        assertFalse(router.select(99))
        assertTrue(router.state.value.automatic)
    }

    @Test fun routesFollowThePlatformWhenItMovesTheDeviceItself() = runTest {
        val port = phone().apply { communication += BUDS }; val router = router(port); router.start()
        assertTrue(router.select(SPEAKER.id))
        port.active = EARPIECE; port.listener?.invoke()
        assertEquals("the caller's pick is enforced", SPEAKER.id, port.active?.id)
    }

    // ---- hysteresis ----

    @Test fun removingTheActiveHeadsetWaitsOutTheGraceThenFallsBackToTheSpeaker() = runTest {
        val port = phone().apply { communication += BUDS }; asynchronous(port); val router = router(port); router.start()
        port.unplug(BUDS.id)
        advanceTimeBy(1_000)
        assertEquals("nothing changes inside the grace period", RouteKind.BLUETOOTH, router.state.value.active?.kind)
        assertNull(router.state.value.notice)
        advanceTimeBy(400)
        val state = router.state.value
        assertEquals(RouteKind.SPEAKER, state.active?.kind)
        assertEquals(RouteNotice.HEADSET_REMOVED, state.notice)
        assertNull("falling back is not a failure", state.problem)
        assertEquals("the call is put on the speaker, not left where Android re-picked it", SPEAKER.id, port.active?.id)
    }

    @Test fun theRouteIsUncertainWhileAVanishedHeadsetIsBeingWaitedOnSoTheEchoGuardsComeBackOn() = runTest {
        val port = phone().apply { communication += BUDS }; asynchronous(port); val router = router(port); router.start()
        assertFalse(RouteRules.echoRisk(router.state.value))
        port.unplug(BUDS.id)
        advanceTimeBy(300)
        assertTrue(router.state.value.settling)
        assertEquals("still shown as the headset", RouteKind.BLUETOOTH, router.state.value.active?.kind)
        assertTrue("Android already re-picked the earpiece, so Hermes may be audible to the mic", RouteRules.echoRisk(router.state.value))
        port.plug(BUDS); advanceTimeBy(100)
        assertFalse(router.state.value.settling)
        assertFalse("the headset is back", RouteRules.echoRisk(router.state.value))
        port.unplug(BUDS.id); advanceTimeBy(2_000)
        assertFalse(router.state.value.settling)
        assertTrue(RouteRules.echoRisk(router.state.value))
    }

    @Test fun aPendingSwitchKeepsTheGuardsOnUntilItConfirms() = runTest {
        val port = phone().apply { communication += WIRED }; val router = router(port); router.start()
        port.stallIds += BUDS.id
        port.plug(BUDS)
        assertNotNull(router.state.value.pending)
        assertTrue(RouteRules.echoRisk(router.state.value))
        port.stallIds.clear(); port.confirm(BUDS.id)
        assertFalse(RouteRules.echoRisk(router.state.value))
    }

    @Test fun aHeadsetThatDropsAndReturnsInsideTheGraceChangesNothing() = runTest {
        val port = phone().apply { communication += BUDS }; asynchronous(port); val router = router(port); router.start()
        val seen = history(router)
        val before = seen.size
        port.unplug(BUDS.id)
        advanceTimeBy(600)
        port.plug(BUDS)
        advanceTimeBy(2_000)
        assertEquals(RouteKind.BLUETOOTH, router.state.value.active?.kind)
        assertNull(router.state.value.notice)
        assertNull(router.state.value.problem)
        assertTrue("the active route never changed, so nothing rebuilds the microphone",
            seen.drop(before).all { it.active?.id == BUDS.id })
        assertEquals("the headset is back in use on the platform", BUDS.id, port.active?.id)
    }

    @Test fun aHeadsetThatReturnsWithANewIdIsAdoptedQuietly() = runTest {
        val port = phone().apply { communication += BUDS }; asynchronous(port); val router = router(port); router.start()
        port.unplug(BUDS.id); advanceTimeBy(500)
        port.plug(DeviceInfo(44, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, "Galaxy Buds2")); advanceTimeBy(2_000)
        assertEquals(44, router.state.value.active?.id)
        assertNull(router.state.value.notice)
    }

    @Test fun flappingNeverAnnouncesAndTheFinalRemovalFallsBackOnce() = runTest {
        val port = phone().apply { communication += BUDS }; asynchronous(port); val router = router(port); router.start()
        val seen = history(router)
        repeat(12) {
            port.unplug(BUDS.id); advanceTimeBy(100)
            port.plug(BUDS); advanceTimeBy(100)
        }
        assertEquals(RouteKind.BLUETOOTH, router.state.value.active?.kind)
        assertTrue(seen.none { it.notice != null })
        port.unplug(BUDS.id); advanceTimeBy(3_000)
        assertEquals(RouteKind.SPEAKER, router.state.value.active?.kind)
        assertEquals("one fallback, one announcement", 1, seen.map { it.notice }.zipWithNext().count { (x, y) -> x != RouteNotice.HEADSET_REMOVED && y == RouteNotice.HEADSET_REMOVED })
        assertEquals(RouteNotice.HEADSET_REMOVED, router.state.value.notice)
    }

    @Test fun aDifferentHeadsetArrivingDuringTheGraceIsUsedAtOnce() = runTest {
        val port = phone().apply { communication += BUDS }; asynchronous(port); val router = router(port); router.start()
        port.unplug(BUDS.id); advanceTimeBy(300)
        port.plug(WIRED); advanceTimeBy(10)
        assertEquals(RouteKind.WIRED, router.state.value.active?.kind)
        assertEquals(RouteNotice.HEADSET_CONNECTED, router.state.value.notice)
        advanceTimeBy(3_000)
        assertEquals("the old headset's grace ending changes nothing", RouteKind.WIRED, router.state.value.active?.kind)
        assertEquals(RouteNotice.HEADSET_CONNECTED, router.state.value.notice)
    }

    @Test fun aBurstOfCallbacksIsOneEvaluation() = runTest {
        val port = phone(); val router = router(port); router.start()
        port.communication += listOf(BUDS, HEARING)
        val before = port.requested.size
        repeat(6) { port.listener?.invoke() }
        assertEquals(1, port.requested.size - before)
        assertEquals(RouteKind.BLUETOOTH, router.state.value.active?.kind)
    }

    // ---- a failed first switch never strands the call ----

    @Test fun aRefusedFirstRouteFallsBackToTheSpeakerAtStart() = runTest {
        val port = phone().apply { communication += BUDS; refused += BUDS.id }; val router = router(port); router.start()
        val state = router.state.value
        assertEquals(RouteKind.SPEAKER, state.active?.kind)
        assertEquals(RouteProblem.SWITCH_FAILED, state.problem)
        assertNull("no announcement for a headset that never worked", state.notice)
        assertEquals(listOf(BUDS.id, SPEAKER.id), port.requested)
        assertEquals(SPEAKER.id, port.active?.id)
    }

    @Test fun aStalledFirstRouteRevertsToTheSpeakerAfterTheBluetoothWait() = runTest {
        val port = phone().apply { communication += BUDS; stallIds += BUDS.id }; val router = router(port); router.start()
        assertEquals("pending, not yet active", BUDS.id, router.state.value.pending?.id)
        assertNull("nothing is claimed before the platform confirms", router.state.value.active)
        advanceTimeBy(3_900)
        assertNotNull(router.state.value.pending)
        advanceTimeBy(300)
        val state = router.state.value
        assertNull(state.pending)
        assertEquals(RouteKind.SPEAKER, state.active?.kind)
        assertEquals(RouteProblem.SWITCH_FAILED, state.problem)
        assertEquals("the stalled request is overridden, not left to land later", SPEAKER.id, port.active?.id)
        assertEquals(listOf(BUDS.id, SPEAKER.id), port.requested)
    }

    @Test fun refusalThenStallOnTheNextCandidateStillEndsOnTheSpeaker() = runTest {
        val port = phone().apply { communication += listOf(BUDS, WIRED); refused += BUDS.id; stallIds += WIRED.id }
        val router = router(port); router.start()
        assertEquals(WIRED.id, router.state.value.pending?.id)
        advanceTimeBy(2_100)
        assertEquals(RouteKind.SPEAKER, router.state.value.active?.kind)
        assertEquals(listOf(BUDS.id, WIRED.id, SPEAKER.id), port.requested)
    }

    @Test fun stallThenRefusalThenSpeaker() = runTest {
        val port = phone().apply { communication += listOf(BUDS, WIRED); stallIds += BUDS.id; refused += WIRED.id }
        val router = router(port); router.start()
        advanceTimeBy(4_100)
        assertEquals(RouteKind.SPEAKER, router.state.value.active?.kind)
        assertEquals(listOf(BUDS.id, WIRED.id, SPEAKER.id), port.requested)
        assertEquals(RouteProblem.SWITCH_FAILED, router.state.value.problem)
    }

    @Test fun whenEveryRouteIsRefusedAndroidGetsTheCallBackAndNothingLoops() = runTest {
        val port = phone().apply { communication += BUDS; refused += listOf(BUDS.id, SPEAKER.id, EARPIECE.id) }
        val router = router(port); router.start()
        assertNull(router.state.value.active)
        assertEquals(RouteProblem.SWITCH_FAILED, router.state.value.problem)
        assertTrue("every route was tried once", port.requested.size <= 3)
        assertTrue(port.clears >= 1)
    }

    @Test fun aRefusedMidCallSwitchKeepsTheOldRouteReportsAProblemAndDoesNotLoop() = runTest {
        val port = phone(); val router = router(port); router.start()
        port.refused += BUDS.id
        port.plug(BUDS)
        assertEquals(RouteKind.SPEAKER, router.state.value.active?.kind)
        assertEquals(RouteProblem.SWITCH_FAILED, router.state.value.problem)
        assertNull("a failed switch is not 'headset connected'", router.state.value.notice)
        val tries = port.requested.size
        repeat(5) { port.listener?.invoke() }
        assertEquals("a refused route is not retried until the devices change", tries, port.requested.size)
    }

    @Test fun aMidCallSwitchThatStallsRevertsAfterTheSettleTimeAndReassertsTheOldRoute() = runTest {
        val port = phone(); val router = router(port); router.start()
        port.stallIds += WIRED.id
        port.plug(WIRED)
        assertEquals(WIRED.id, router.state.value.pending?.id)
        assertEquals("the old route holds meanwhile", RouteKind.SPEAKER, router.state.value.active?.kind)
        advanceTimeBy(2_100)
        assertNull(router.state.value.pending)
        assertEquals(RouteKind.SPEAKER, router.state.value.active?.kind)
        assertEquals(RouteProblem.SWITCH_FAILED, router.state.value.problem)
        assertNull(router.state.value.notice)
        assertEquals(listOf(SPEAKER.id, WIRED.id, SPEAKER.id), port.requested)
    }

    @Test fun bluetoothGetsALongerSettleTimeAndConfirmingEndsTheWait() = runTest {
        val port = phone(); val router = router(port); router.start()
        port.stallIds += BUDS.id
        port.plug(BUDS)
        advanceTimeBy(3_000)
        assertNotNull("still waiting after the wired limit", router.state.value.pending)
        port.stallIds.clear(); port.confirm(BUDS.id)
        assertEquals(RouteKind.BLUETOOTH, router.state.value.active?.kind)
        assertNull(router.state.value.pending)
        assertNull(router.state.value.problem)
        assertEquals("the platform confirmed before the poll: the arrival is still announced", RouteNotice.HEADSET_CONNECTED, router.state.value.notice)
    }

    @Test fun aSwitchThatTheUserPickedIsNotAnnouncedAsAHeadsetArriving() = runTest {
        val port = phone().apply { communication += BUDS }; val router = router(port); router.start()
        router.select(SPEAKER.id)
        port.stallIds += BUDS.id
        router.select(BUDS.id)
        port.stallIds.clear(); port.confirm(BUDS.id)
        assertEquals(RouteKind.BLUETOOTH, router.state.value.active?.kind)
        assertNull(router.state.value.notice)
    }

    // ---- headphones that are only an output ----

    @Test fun bluetoothHeadphonesAreListedForAManualPickNeverAutoSelectedAndKeepTheEchoGuard() = runTest {
        val port = phone().apply { outputs += A2DP; outputRoute = A2DP }
        val router = router(port); router.start()
        val headphones = router.state.value.available.single { it.kind == RouteKind.HEADPHONES }
        assertEquals("Studio Buds, phone mic", headphones.label)
        assertFalse(headphones.hasMic)
        assertEquals("not auto-selected", RouteKind.SPEAKER, router.state.value.active?.kind)
        assertTrue(router.select(headphones.id))
        assertEquals(RouteKind.HEADPHONES, router.state.value.active?.kind)
        assertTrue("the platform default output is used", port.clears >= 1)
        assertTrue("until verified on a device the guards stay on", RouteRules.echoRisk(router.state.value.active))
    }

    @Test fun headphonesThatAndroidRoutesToTheEarpieceAreNotCalledHeadphones() = runTest {
        val port = phone().apply { outputs += A2DP; outputRoute = EARPIECE }
        val router = router(port); router.start()
        val headphones = router.state.value.available.single { it.kind == RouteKind.HEADPHONES }
        router.select(headphones.id)
        advanceTimeBy(2_100)
        assertEquals("the truthful route", RouteKind.SPEAKER, router.state.value.active?.kind)
        assertEquals(RouteProblem.SWITCH_FAILED, router.state.value.problem)
        assertTrue(router.state.value.automatic)
    }

    @Test fun headphonesWhoseRouteCannotBeReadBackAreAcceptedOnTheirWord() = runTest {
        val port = phone().apply { outputs += A2DP; outputRoute = null }
        val router = router(port); router.start()
        router.select(router.state.value.available.single { it.kind == RouteKind.HEADPHONES }.id)
        assertEquals(RouteKind.HEADPHONES, router.state.value.active?.kind)
        assertTrue(RouteRules.echoRisk(router.state.value.active))
    }

    @Test fun theSameBudsAsHeadsetAndHeadphonesAreOneRoute() {
        val routes = RouteRules.routes(listOf(SPEAKER, BUDS), listOf(DeviceInfo(21, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, "galaxy buds2")))
        assertEquals(1, routes.count { it.kind == RouteKind.BLUETOOTH || it.kind == RouteKind.HEADPHONES })
    }

    @Test fun echoRiskIsOffOnlyForHeadsetsThatCarryTheMicrophone() {
        assertTrue(RouteRules.echoRisk(null))
        assertTrue(RouteRules.echoRisk(AudioRoute(1, RouteKind.SPEAKER)))
        assertTrue(RouteRules.echoRisk(AudioRoute(2, RouteKind.EARPIECE)))
        assertTrue("phone microphone beside the phone speaker", RouteRules.echoRisk(AudioRoute(3, RouteKind.HEADPHONES, hasMic = false)))
        listOf(RouteKind.WIRED, RouteKind.USB, RouteKind.BLUETOOTH, RouteKind.HEARING_AID).forEach {
            assertFalse("$it", RouteRules.echoRisk(AudioRoute(3, it)))
        }
    }

    // ---- permission and a misbehaving platform ----

    @Test fun nearbyDevicesIsOfferedWheneverThePermissionIsMissingAndGoneOnceGranted() = runTest {
        val port = phone().apply { bluetoothPermission = false }
        val router = router(port); router.start()
        assertTrue("no Bluetooth device has to be visible first", router.state.value.needsBluetoothPermission)
        assertEquals("wired and built-in routes still work", RouteKind.SPEAKER, router.state.value.active?.kind)
        port.bluetoothPermission = true; port.communication += BUDS
        router.refresh()
        assertFalse(router.state.value.needsBluetoothPermission)
        assertEquals(RouteKind.BLUETOOTH, router.state.value.active?.kind)
    }

    @Test fun noDevicesAtAllIsNotACrash() = runTest {
        val router = router(FakePort()); assertTrue(router.start())
        assertNull(router.state.value.active)
        assertTrue(router.state.value.available.isEmpty())
        assertTrue(router.automatic())
        assertFalse(router.select(1))
    }

    @Test fun securityAndIllegalArgumentExceptionsFromThePlatformNeverCrashACall() = runTest {
        for (failure in listOf(SecurityException("no BLUETOOTH_CONNECT"), IllegalArgumentException("bad device"), IllegalStateException("audio service died"))) {
            val port = phone().apply { communication += BUDS }
            val router = router(port)
            port.throwOnGet = failure
            assertTrue(router.start())
            assertTrue(router.state.value.available.isEmpty())
            port.throwOnGet = null; port.throwOnSet = failure
            router.refresh()
            assertEquals("the refused switch is reported, not thrown", RouteProblem.SWITCH_FAILED, router.state.value.problem)
            port.throwOnSet = null; port.throwOnClear = failure
            router.automatic(); router.stop()
            assertNull(port.listener)
        }
    }

    @Test fun stopGivesTheDefaultRouteBackOnlyIfWeChangedItAndIsIdempotent() = runTest {
        val port = phone(); val router = router(port); router.start()
        assertEquals(0, port.clears)
        router.stop()
        assertEquals(1, port.clears)
        assertEquals(RouteState(), router.state.value)
        router.stop()
        assertEquals("stopping twice is harmless", 1, port.clears)
        assertNull(port.listener)

        val quiet = FakePort().apply { communication += EARPIECE; active = EARPIECE }
        val idle = router(quiet); idle.start(); idle.stop()
        assertEquals("nothing to give back when nothing was set", 0, quiet.clears)
    }

    @Test fun stopCancelsAPendingSettleAndGraceSoNothingFiresAfterwards() = runTest {
        val port = phone().apply { communication += BUDS; stallIds += BUDS.id }; val router = router(port); router.start()
        router.stop(); advanceTimeBy(10_000)
        assertEquals(RouteState(), router.state.value)
        assertEquals(listOf(BUDS.id), port.requested)
    }

    @Test fun deviceTypesMapToRoutesAndUnknownOnesAreIgnored() {
        val routes = RouteRules.routes(listOf(
            DeviceInfo(1, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, "Cans"),
            DeviceInfo(2, AudioDeviceInfo.TYPE_USB_HEADSET, "Desk USB"),
            DeviceInfo(3, AudioDeviceInfo.TYPE_BLE_HEADSET, "LE buds"),
            DeviceInfo(4, AudioDeviceInfo.TYPE_REMOTE_SUBMIX, "x"),
            DeviceInfo(5, AudioDeviceInfo.TYPE_BLE_SPEAKER, "Room speaker"),
            DeviceInfo(1, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, "dup"),
        ), emptyList())
        assertEquals(listOf(RouteKind.WIRED, RouteKind.USB, RouteKind.BLUETOOTH), routes.map { it.kind })
        assertFalse("wired headphones have no microphone", routes[0].hasMic)
        assertEquals("Wired headset, phone mic", routes[0].label)
        assertEquals("Desk USB", routes[1].label)
        assertEquals("LE buds", routes[2].label)
        assertEquals("a nameless Bluetooth device still reads", "Bluetooth headset", AudioRoute(7, RouteKind.BLUETOOTH).label)
    }

    @Test fun wiredHeadphonesWithoutAMicAreUsedAutomaticallyBecauseAndroidCanRouteThem() {
        val routes = RouteRules.routes(listOf(SPEAKER, DeviceInfo(7, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, "Cans")), emptyList())
        assertEquals(RouteKind.WIRED, RouteRules.automatic(routes)?.kind)
    }
}
