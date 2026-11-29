package app.hermes.companion.voice

import app.hermes.companion.*
import app.hermes.companion.voice.route.AudioRoute
import app.hermes.companion.voice.route.RouteKind
import app.hermes.companion.voice.route.RouteNotice
import app.hermes.companion.voice.route.RouteState
import org.junit.Assert.*
import org.junit.Test

class AudioRouteRowsTest {
    private val phone = AudioRoute(1, RouteKind.EARPIECE)
    private val speaker = AudioRoute(2, RouteKind.SPEAKER)
    private val buds = AudioRoute(3, RouteKind.BLUETOOTH, "Galaxy Buds2")
    private val studio = AudioRoute(5, RouteKind.HEADPHONES, "Studio Buds", hasMic = false, viaCommunicationDevice = false)

    @Test fun phoneAndSpeakerAreAlwaysListedFirstAndGreyedWhenMissing() {
        val rows = routeRows(RouteState(available = listOf(speaker), active = speaker))
        assertEquals(listOf("Phone", "Speaker"), rows.map { it.title })
        assertFalse(rows[0].enabled); assertNull(rows[0].id)
        assertEquals("Not available on this phone", rows[0].detail)
        assertTrue(rows[1].enabled && rows[1].inUse)
        assertEquals("In use", rows[1].detail)
    }

    @Test fun headsetsFollowAndOnlyTheActiveRouteIsInUse() {
        val rows = routeRows(RouteState(available = listOf(phone, speaker, buds, studio), active = buds))
        assertEquals(listOf("Phone", "Speaker", "Galaxy Buds2", "Studio Buds, phone mic"), rows.map { it.title })
        assertEquals(listOf(false, false, true, false), rows.map { it.inUse })
        assertEquals("Plays here, listens with the phone's microphone", rows[3].detail)
    }

    @Test fun aSwitchInProgressSaysConnecting() {
        val rows = routeRows(RouteState(available = listOf(phone, speaker, buds), active = speaker, pending = buds))
        assertEquals("Connecting…", rows.single { it.id == 3 }.detail)
        assertTrue(rows.single { it.id == 2 }.inUse)
    }

    @Test fun noRoutesYetStillShowsTwoDisabledRows() {
        val rows = routeRows(RouteState())
        assertEquals(2, rows.size); assertTrue(rows.none { it.enabled })
    }

    @Test fun controlLabelsAreShortAndNeverUseTheDeviceName() {
        fun label(kind: RouteKind, name: String = "A very long Bluetooth device name") =
            routeControlLabel(RouteState(active = AudioRoute(1, kind, name)))
        assertEquals("Speaker", label(RouteKind.SPEAKER)); assertEquals("Phone", label(RouteKind.EARPIECE))
        assertEquals("Headset", label(RouteKind.WIRED)); assertEquals("Headset", label(RouteKind.USB))
        assertEquals("Bluetooth", label(RouteKind.BLUETOOTH)); assertEquals("Hearing aid", label(RouteKind.HEARING_AID))
        assertEquals("Headphones", label(RouteKind.HEADPHONES)); assertEquals("Audio", routeControlLabel(RouteState()))
    }

    @Test fun theControlDescriptionNamesTheDeviceAndSaysItChanges() {
        val now = routeControlDescription(RouteState(available = listOf(buds), active = buds))
        assertEquals("Audio plays on Galaxy Buds2. Choose where call audio plays", now)
        val switching = routeControlDescription(RouteState(active = speaker, pending = buds))
        assertTrue(switching.startsWith("Switching to Galaxy Buds2"))
    }

    @Test fun noticesAreOnePlainSentence() {
        assertEquals("Headset disconnected. Now on the speaker.",
            routeNoticeText(RouteState(active = speaker, notice = RouteNotice.HEADSET_REMOVED)))
        assertEquals("Headset disconnected. Now on the phone.",
            routeNoticeText(RouteState(active = phone, notice = RouteNotice.HEADSET_REMOVED)))
        assertEquals("Now using Galaxy Buds2.", routeNoticeText(RouteState(active = buds, notice = RouteNotice.HEADSET_CONNECTED)))
        assertNull(routeNoticeText(RouteState(active = speaker)))
    }

    @Test fun symbolsMatchTheRoute() {
        assertEquals("volume_up", routeSymbol(RouteKind.SPEAKER)); assertEquals("smartphone", routeSymbol(RouteKind.EARPIECE))
        assertEquals("bluetooth", routeSymbol(RouteKind.BLUETOOTH)); assertEquals("hearing", routeSymbol(RouteKind.HEARING_AID))
        assertEquals("headphones", routeSymbol(RouteKind.WIRED)); assertEquals("headphones", routeSymbol(RouteKind.HEADPHONES))
        assertEquals("volume_up", routeSymbol(null))
    }

    @Test fun statusSaysWhatIsHappeningInOrderOfImportance() {
        val failed = RouteState(active = speaker, pending = buds, problem = app.hermes.companion.voice.route.RouteProblem.SWITCH_FAILED)
        assertEquals("That didn't connect. Audio stays on Speaker.", routeStatusText(failed))
        assertEquals("Connecting to Galaxy Buds2…", routeStatusText(RouteState(active = speaker, pending = buds)))
        val both = RouteState(active = buds, notice = RouteNotice.HEADSET_CONNECTED, problem = app.hermes.companion.voice.route.RouteProblem.SWITCH_FAILED)
        assertEquals("a headset notice wins", "Now using Galaxy Buds2.", routeStatusText(both))
        assertNull(routeStatusText(RouteState(active = speaker)))
    }
}
