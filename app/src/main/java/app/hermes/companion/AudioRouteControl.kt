package app.hermes.companion

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.companion.design.*
import app.hermes.companion.voice.route.AudioRoute
import app.hermes.companion.voice.route.RouteKind
import app.hermes.companion.voice.route.RouteNotice
import app.hermes.companion.voice.route.RouteProblem
import app.hermes.companion.voice.route.RouteState
import kotlinx.coroutines.delay

/** What the call screen can ask of audio routing. [onSelect] with null returns to automatic. */
class AudioRouteActions(
    val onSelect: (Int?) -> Unit = {},
    val onClearNotice: () -> Unit = {},
    /** Ask for the nearby-devices permission, then re-read devices. */
    val onAllowBluetooth: () -> Unit = {},
    /** Android won't ask again (the permission was refused for good): the button opens the app's settings instead. */
    val nearbyBlocked: Boolean = false,
) {
    companion object { val None = AudioRouteActions() }
}

internal fun routeSymbol(kind: RouteKind?): String = when (kind) {
    RouteKind.EARPIECE -> "smartphone"
    RouteKind.WIRED, RouteKind.USB, RouteKind.HEADPHONES -> "headphones"
    RouteKind.BLUETOOTH -> "bluetooth"
    RouteKind.HEARING_AID -> "hearing"
    RouteKind.SPEAKER, null -> "volume_up"
}

/** The word under the call control: short, so a long device name never widens the control row. */
internal fun routeControlLabel(routes: RouteState): String = when (routes.active?.kind) {
    RouteKind.SPEAKER -> "Speaker"
    RouteKind.EARPIECE -> "Phone"
    RouteKind.WIRED, RouteKind.USB -> "Headset"
    RouteKind.BLUETOOTH -> "Bluetooth"
    RouteKind.HEARING_AID -> "Hearing aid"
    RouteKind.HEADPHONES -> "Headphones"
    null -> "Audio"
}

internal fun routeControlDescription(routes: RouteState): String {
    val now = routes.pending?.let { "Switching to ${it.label}" } ?: routes.active?.let { "Audio plays on ${it.label}" } ?: "Audio output"
    return "$now. Choose where call audio plays"
}

private fun spoken(route: AudioRoute?): String = when (route?.kind) {
    RouteKind.SPEAKER -> "the speaker"
    RouteKind.EARPIECE -> "the phone"
    null -> "the phone"
    else -> route.label
}

/** One plain line for a headset that came or went; cleared by the screen after a few seconds. */
internal fun routeNoticeText(routes: RouteState): String? = when (routes.notice) {
    RouteNotice.HEADSET_REMOVED -> "Headset disconnected. Now on ${spoken(routes.active)}."
    RouteNotice.HEADSET_CONNECTED -> routes.active?.let { "Now using ${it.label}." }
    null -> null
}

internal fun routeProblemText(routes: RouteState): String? = when (routes.problem) {
    RouteProblem.SWITCH_FAILED -> "That didn't connect. Audio stays on ${routes.active?.label ?: "this phone"}."
    null -> null
}

internal fun routePendingText(routes: RouteState): String? = routes.pending?.let { "Connecting to ${it.label}…" }

/** What to say about audio right now: a headset that came or went, a switch that failed, or one in progress. */
internal fun routeStatusText(routes: RouteState): String? = routeNoticeText(routes) ?: routeProblemText(routes) ?: routePendingText(routes)

/** Shows a headset notice or a failed switch for a few seconds, then lets it go. */
@Composable
internal fun RouteNoticeEffect(routes: RouteState, actions: AudioRouteActions) {
    LaunchedEffect(routes.notice, routes.problem) {
        if (routes.notice != null || routes.problem != null) { delay(6_000); actions.onClearNotice() }
    }
}

/** One line of the picker. [id] is null for a route this phone does not offer. */
internal data class RouteRow(val id: Int?, val symbol: String, val title: String, val detail: String, val inUse: Boolean, val enabled: Boolean)

/** Phone and Speaker are always listed (greyed with a reason when missing); every other connected route follows. */
internal fun routeRows(routes: RouteState): List<RouteRow> {
    fun row(route: AudioRoute): RouteRow {
        val inUse = routes.active?.id == route.id
        val detail = when {
            routes.pending?.id == route.id -> "Connecting…"
            inUse -> "In use"
            route.kind == RouteKind.EARPIECE -> "Quiet, held to your ear"
            route.kind == RouteKind.SPEAKER -> "Loud, for the room"
            !route.hasMic -> "Plays here, listens with the phone's microphone"
            else -> "Connected"
        }
        return RouteRow(route.id, routeSymbol(route.kind), route.label, detail, inUse, enabled = true)
    }
    fun fixed(kind: RouteKind, title: String): RouteRow {
        val route = routes.available.firstOrNull { it.kind == kind }
        return if (route != null) row(route)
        else RouteRow(null, routeSymbol(kind), title, "Not available on this phone", inUse = false, enabled = false)
    }
    return listOf(fixed(RouteKind.EARPIECE, "Phone"), fixed(RouteKind.SPEAKER, "Speaker")) +
        routes.available.filter { it.kind != RouteKind.EARPIECE && it.kind != RouteKind.SPEAKER }.map(::row)
}

@Composable
internal fun AudioRouteControl(routes: RouteState, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    CallControl(routeSymbol(routes.active?.kind), routeControlLabel(routes), false, onOpen,
        routeControlDescription(routes), modifier)
}

@Composable
private fun RouteRowItem(row: RouteRow, onPick: () -> Unit) {
    val tint = if (row.enabled) CompanionColor.Text else CompanionColor.TextDim
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp)
        .selectable(selected = row.inUse, enabled = row.enabled, role = Role.RadioButton, onClick = onPick)
        .semantics(mergeDescendants = true) {
            contentDescription = "${row.title}. ${row.detail}"
            stateDescription = when { row.inUse -> "In use"; !row.enabled -> "Not available"; else -> "Not in use" }
        }
        .padding(vertical = 4.dp).testTag("voice.route.row.${row.id ?: row.title.lowercase()}"),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        MaterialSymbol(row.symbol, tint)
        Column(Modifier.weight(1f)) {
            Text(row.title, style = CompanionType.Label.copy(color = tint), maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(row.detail, style = CompanionType.Meta, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (row.inUse) MaterialSymbol("check", CompanionColor.Text)
    }
}

/**
 * The route picker's content. Hosted by a bottom sheet on chat screens and an overlay on the voice screen.
 * After a pick it stays open while the switch is in progress and closes once the route is in use (or the
 * switch failed, which it shows), so the caller sees the outcome.
 */
@Composable
internal fun AudioRoutePanel(routes: RouteState, actions: AudioRouteActions, onDone: () -> Unit, modifier: Modifier = Modifier) {
    var picked by remember { mutableStateOf<Int?>(null) }
    var choosing by remember { mutableStateOf(false) }
    var settled by remember { mutableStateOf(false) }
    if (choosing) {
        // Give the router a moment to report "connecting" before deciding the pick has already finished.
        LaunchedEffect(Unit) { delay(250); settled = true }
        LaunchedEffect(Unit) { delay(8_000); onDone() }
        LaunchedEffect(settled, routes.pending, routes.active, routes.problem) {
            if (settled && routes.pending == null && (routes.problem != null || picked == null || routes.active?.id == picked)) onDone()
        }
    }
    fun choose(id: Int?) { picked = id; choosing = true; actions.onSelect(id) }
    Column(modifier.fillMaxWidth().testTag("voice.route.panel"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SheetHeading("Call audio", onDone, closeModifier = Modifier.testTag("voice.route.close"))
        Text("Hermes plays through the one you pick and listens with its microphone.", style = CompanionType.Secondary)
        routeProblemText(routes)?.let { problem ->
            StatusStrip(problem, tone = CompanionColor.Warn,
                modifier = Modifier.testTag("voice.route.problem").semantics { liveRegion = LiveRegionMode.Polite })
        }
        Column(Modifier.fillMaxWidth()) {
            routeRows(routes).forEach { row -> RouteRowItem(row) { row.id?.let(::choose) } }
        }
        if (routes.needsBluetoothPermission) {
            Text(if (actions.nearbyBlocked) "Nearby devices is turned off for Hermes Deck. Turn it on in Settings to use a Bluetooth headset."
                else "Allow nearby devices so Hermes can use a Bluetooth headset.",
                style = CompanionType.Secondary, modifier = Modifier.padding(top = 4.dp))
            ActionButton(if (actions.nearbyBlocked) "Open settings" else "Allow nearby devices", actions.onAllowBluetooth,
                kind = ActionKind.PRIMARY, modifier = Modifier.fillMaxWidth().testTag("voice.route.allow"))
        }
        if (routes.automatic) Text("Automatic: a connected headset, otherwise the speaker.", style = CompanionType.Meta)
        else ActionButton("Choose automatically", { choose(null) }, kind = ActionKind.TERTIARY,
            modifier = Modifier.fillMaxWidth().testTag("voice.route.auto"))
    }
}

/** The picker as a sheet, for the dock on chat screens. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AudioRouteSheet(routes: RouteState, actions: AudioRouteActions, onDismiss: () -> Unit) {
    CompanionSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = CompanionColor.SurfaceElevated, contentColor = CompanionColor.Text) {
        AudioRoutePanel(routes, actions, onDismiss, Modifier.verticalScroll(rememberScrollState()).padding(start = 24.dp, end = 24.dp, bottom = 24.dp))
    }
}

/**
 * The picker drawn inside the voice screen (it is not a dialog, so it follows the same insets as the controls).
 * The scrim and the panel use pointer input rather than `clickable`, which would merge every row into one
 * accessibility node.
 */
@Composable
internal fun AudioRouteOverlay(routes: RouteState, actions: AudioRouteActions, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    BackHandler(onBack = onDismiss)
    val sheetRadius = LocalCompanionTokens.current.shapes.extraLarge
    Box(modifier.fillMaxSize().semantics { isTraversalGroup = true }) {
        Box(Modifier.fillMaxSize().background(LocalCompanionTokens.current.colors.scrim)
            .pointerInput(Unit) { detectTapGestures { onDismiss() } }.testTag("voice.route.scrim"))
        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth()
            .background(CompanionColor.SurfaceElevated, RoundedCornerShape(topStart = sheetRadius, topEnd = sheetRadius))
            .pointerInput(Unit) { detectTapGestures { } }
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
            .heightIn(max = 560.dp).verticalScroll(rememberScrollState())
            .padding(start = 24.dp, end = 24.dp, top = 16.dp, bottom = 24.dp)) {
            AudioRoutePanel(routes, actions, onDismiss)
        }
    }
}
