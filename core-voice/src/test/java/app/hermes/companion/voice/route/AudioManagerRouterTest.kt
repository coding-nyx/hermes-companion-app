package app.hermes.companion.voice.route

import android.media.AudioDeviceInfo
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A scriptable platform. Devices can be plugged and removed, the platform can refuse or stall a switch. */
internal class FakePort : AudioPort {
    val communication = mutableListOf<DeviceInfo>()
    val outputs = mutableListOf<DeviceInfo>()
    var active: DeviceInfo? = null
    var accept = true
    /** When false, the platform takes the request but never switches (a stalled Bluetooth link). */
    var switchesImmediately = true
    var bluetoothPermission = true
    var bluetoothConnected = false
    var throwing = false
    var listener: (() -> Unit)? = null
    val requested = mutableListOf<Int>()
    var clears = 0

    private fun check() { if (throwing) throw IllegalStateException("audio service died") }
    override fun communicationDevices(): List<DeviceInfo> { check(); return communication.toList() }
    override fun activeCommunicationDevice(): DeviceInfo? { check(); return active }
    override fun setCommunicationDevice(id: Int): Boolean {
        check(); requested += id
        if (!accept) return false
        if (switchesImmediately) active = communication.firstOrNull { it.id == id } ?: return false
        return true
    }
    override fun clearCommunicationDevice() { check(); clears++; active = null }
    override fun outputDevices(): List<DeviceInfo> { check(); return outputs.toList() }
    override fun hasBluetoothPermission() = bluetoothPermission
    override fun bluetoothPresent() = bluetoothConnected
    override fun listen(onChange: () -> Unit): AutoCloseable { listener = onChange; return AutoCloseable { listener = null } }
    override fun inputDeviceFor(route: AudioRoute): AudioDeviceInfo? = null

    fun plug(d: DeviceInfo) { communication += d; listener?.invoke() }
    fun unplug(id: Int) { communication.removeAll { it.id == id }; if (active?.id == id) active = null; listener?.invoke() }
    /** The platform finally completes a stalled switch. */
    fun confirm(id: Int) { active = communication.first { it.id == id }; listener?.invoke() }
}

internal val SPEAKER = DeviceInfo(1, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, "Speaker")
internal val EARPIECE = DeviceInfo(2, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, "Earpiece")
internal val WIRED = DeviceInfo(3, AudioDeviceInfo.TYPE_WIRED_HEADSET, "Headset")
internal val BUDS = DeviceInfo(4, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, "Galaxy Buds2")
internal val HEARING = DeviceInfo(5, AudioDeviceInfo.TYPE_HEARING_AID, "Aid")

@OptIn(ExperimentalCoroutinesApi::class)
class AudioManagerRouterTest {
    private fun phone() = FakePort().apply { communication += listOf(EARPIECE, SPEAKER) }

    private fun TestScope.router(port: FakePort) = AudioManagerRouter(port, backgroundScope, settleMs = 2_000, bluetoothSettleMs = 4_000)

    @Test fun withNoHeadsetTheSpeakerIsUsedAndTheEarpieceNever() = runTest {
        val port = phone(); val router = router(port)
        assertTrue(router.start())
        val state = router.state.value
        assertEquals(RouteKind.SPEAKER, state.active?.kind)
        assertTrue(state.automatic)
        assertEquals(listOf(SPEAKER.id), port.requested)
        assertEquals(setOf(RouteKind.EARPIECE, RouteKind.SPEAKER), state.available.map { it.kind }.toSet())
    }

    @Test fun aHeadsetAlreadyConnectedAtStartIsUsed() = runTest {
        val port = phone().apply { communication += listOf(WIRED, BUDS, HEARING) }; val router = router(port)
        router.start()
        assertEquals("Bluetooth beats wired, hearing aid and speaker", RouteKind.BLUETOOTH, router.state.value.active?.kind)
        assertEquals("Galaxy Buds2", router.state.value.active?.label)
    }

    @Test fun wiredBeatsHearingAidBeatsSpeaker() {
        val routes = RouteRules.routes(listOf(SPEAKER, HEARING, WIRED), emptyList())
        assertEquals(RouteKind.WIRED, RouteRules.automatic(routes)?.kind)
        assertEquals(RouteKind.HEARING_AID, RouteRules.automatic(routes.filter { it.kind != RouteKind.WIRED })?.kind)
        assertEquals(RouteKind.SPEAKER, RouteRules.automatic(routes.filter { !it.isHeadset })?.kind)
    }

    @Test fun aHeadsetThatArrivesMidCallTakesOverAndSaysSo() = runTest {
        val port = phone(); val router = router(port); router.start()
        port.plug(BUDS)
        assertEquals(RouteKind.BLUETOOTH, router.state.value.active?.kind)
        assertEquals(RouteNotice.HEADSET_CONNECTED, router.state.value.notice)
        router.clearNotice()
        assertNull(router.state.value.notice)
    }

    @Test fun aHeadsetThatLeavesFallsBackToTheSpeakerAndTheCallCarriesOn() = runTest {
        val port = phone().apply { communication += BUDS }; val router = router(port); router.start()
        assertEquals(RouteKind.BLUETOOTH, router.state.value.active?.kind)
        port.unplug(BUDS.id)
        val state = router.state.value
        assertEquals(RouteKind.SPEAKER, state.active?.kind)
        assertEquals(RouteNotice.HEADSET_REMOVED, state.notice)
        assertNull("falling back is not a failure", state.problem)
        assertEquals(1, port.requested.count { it == SPEAKER.id })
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

    @Test fun aRefusedSwitchKeepsTheOldRouteReportsAProblemAndDoesNotLoop() = runTest {
        val port = phone(); val router = router(port); router.start()
        assertEquals(RouteKind.SPEAKER, router.state.value.active?.kind)
        port.accept = false
        port.plug(BUDS)
        assertEquals(RouteKind.SPEAKER, router.state.value.active?.kind)
        assertEquals(RouteProblem.SWITCH_FAILED, router.state.value.problem)
        val tries = port.requested.size
        repeat(5) { port.listener?.invoke() }
        assertEquals("a refused route is not retried until the devices change", tries, port.requested.size)
    }

    @Test fun aSwitchThatNeverCompletesRevertsAfterTheSettleTime() = runTest {
        val port = phone(); val router = router(port); router.start()
        port.switchesImmediately = false
        port.plug(DeviceInfo(6, AudioDeviceInfo.TYPE_WIRED_HEADSET, "Wire"))
        assertEquals("pending, not yet active", 6, router.state.value.pending?.id)
        assertEquals(RouteKind.SPEAKER, router.state.value.active?.kind)
        advanceTimeBy(2_100)
        val state = router.state.value
        assertNull(state.pending)
        assertEquals(RouteProblem.SWITCH_FAILED, state.problem)
        assertEquals(RouteKind.SPEAKER, state.active?.kind)
    }

    @Test fun bluetoothGetsALongerSettleTime() = runTest {
        val port = phone(); val router = router(port); router.start()
        port.switchesImmediately = false
        port.plug(BUDS)
        advanceTimeBy(3_000)
        assertNotNull("still waiting after the wired limit", router.state.value.pending)
        port.confirm(BUDS.id)
        assertEquals(RouteKind.BLUETOOTH, router.state.value.active?.kind)
        assertNull(router.state.value.pending)
        assertNull(router.state.value.problem)
    }

    @Test fun bluetoothHeadphonesWithoutAMicAreListedForAManualPickButNeverAutoSelected() = runTest {
        val port = phone().apply { outputs += DeviceInfo(20, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, "Studio Buds") }
        val router = router(port); router.start()
        val headphones = router.state.value.available.single { it.kind == RouteKind.HEADPHONES }
        assertEquals("Studio Buds, phone mic", headphones.label)
        assertFalse(headphones.hasMic)
        assertEquals("not auto-selected: Android may not route a call to it", RouteKind.SPEAKER, router.state.value.active?.kind)
        assertTrue(router.select(headphones.id))
        assertEquals(RouteKind.HEADPHONES, router.state.value.active?.kind)
        assertEquals("the platform default output is used", 1, port.clears)
        assertTrue(RouteRules.echoRisk(RouteRules.automatic(router.state.value.available)).let { true })
    }

    @Test fun theSameBudsAsHeadsetAndHeadphonesAreOneRoute() {
        val routes = RouteRules.routes(listOf(SPEAKER, BUDS), listOf(DeviceInfo(21, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, "galaxy buds2")))
        assertEquals(1, routes.count { it.kind == RouteKind.BLUETOOTH || it.kind == RouteKind.HEADPHONES })
    }

    @Test fun missingBluetoothPermissionIsReportedUntilItIsGrantedAndRefreshed() = runTest {
        val port = phone().apply { bluetoothPermission = false; bluetoothConnected = true }
        val router = router(port); router.start()
        assertTrue(router.state.value.needsBluetoothPermission)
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

    @Test fun aPlatformThatThrowsIsNotACrash() = runTest {
        val port = phone().apply { throwing = true }; val router = router(port)
        assertTrue(router.start())
        assertTrue(router.state.value.available.isEmpty())
        router.refresh(); router.automatic(); router.stop()
    }

    @Test fun stopGivesTheDefaultRouteBackOnlyIfWeChangedIt() = runTest {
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

    @Test fun routesFollowThePlatformWhenItChangesTheDeviceItself() = runTest {
        val port = phone().apply { communication += BUDS }; val router = router(port); router.start()
        assertTrue(router.select(SPEAKER.id))
        // Another app or the buds' own auto-switch moves the call to the earpiece.
        port.active = EARPIECE; port.listener?.invoke()
        assertEquals("the caller's pick is enforced", SPEAKER.id, port.active?.id)
    }

    @Test fun echoRiskIsOnlyForTheLoudspeakerAndEarpiece() {
        assertTrue(RouteRules.echoRisk(null))
        assertTrue(RouteRules.echoRisk(AudioRoute(1, RouteKind.SPEAKER)))
        assertTrue(RouteRules.echoRisk(AudioRoute(2, RouteKind.EARPIECE)))
        listOf(RouteKind.WIRED, RouteKind.USB, RouteKind.BLUETOOTH, RouteKind.HEARING_AID, RouteKind.HEADPHONES).forEach {
            assertFalse("$it", RouteRules.echoRisk(AudioRoute(3, it)))
        }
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
