package app.hermes.companion

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hermes.companion.design.*
import app.hermes.companion.model.DeviceArm
import app.hermes.companion.model.HudState

internal enum class NavigationDestination(val label: String, val tab: MainTab?) {
    BOTS("Bots", MainTab.BOTS), CHATS("Chats", MainTab.THREADS),
    DEVICE("Device", MainTab.DEVICE), MORE("More", null),
}

internal fun navigationDestination(tab: MainTab, inChat: Boolean): NavigationDestination =
    if (inChat) NavigationDestination.CHATS else
        NavigationDestination.entries.firstOrNull { it.tab == tab } ?: NavigationDestination.MORE

@Composable
internal fun AppNavigationBar(state: CompanionState, inChat: Boolean, onTab: (MainTab) -> Unit,
    onMore: () -> Unit, onVoice: () -> Unit = {}, onDictate: () -> Unit = {}) {
    if (inChat) return
    val selected = navigationDestination(state.tab, false)
    val tokens = LocalCompanionTokens.current
    if (androidx.compose.ui.platform.LocalDensity.current.fontScale >= 1.5f) {
        Column(Modifier.fillMaxWidth().background(CompanionColor.VoidElevated).navigationBarsPadding()
            .selectableGroup().testTag("navigation.bar")) {
            HorizontalDivider(color = CompanionColor.CardBorder)
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                NavigationDestination.entries.take(2).forEach { NavigationItem(state, it, selected, onTab, onMore, Modifier.weight(1f)) }
                VoiceNavigationAction(state.isVoiceStreamActive, onVoice, Modifier.weight(1f), onDictate = onDictate,
                    resume = state.voiceCallPhase == app.hermes.companion.model.NativeCallPhase.FAILED && state.openSession != null)
            }
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                NavigationDestination.entries.drop(2).forEach { NavigationItem(state, it, selected, onTab, onMore, Modifier.weight(1f)) }
            }
        }
        return
    }
    val shape = tokens.shapes.shape(tokens.shapes.large)
    val chrome = if (tokens.brandSignature == BrandSignature.SIGNAL) Modifier.clip(shape).border(1.dp, CompanionColor.Line, shape) else Modifier
    Box(Modifier.fillMaxWidth().background(CompanionColor.VoidElevated).navigationBarsPadding()) {
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).then(chrome).background(CompanionColor.VoidElevated)
            .padding(horizontal = 4.dp).selectableGroup().testTag("navigation.bar"),
            verticalAlignment = Alignment.CenterVertically) {
            NavigationDestination.entries.take(2).forEach { destination ->
                NavigationItem(state, destination, selected, onTab, onMore, Modifier.weight(1f))
            }
            VoiceNavigationAction(state.isVoiceStreamActive, onVoice, Modifier.weight(1f), onDictate = onDictate,
                resume = state.voiceCallPhase == app.hermes.companion.model.NativeCallPhase.FAILED && state.openSession != null)
            NavigationDestination.entries.drop(2).forEach { destination ->
                NavigationItem(state, destination, selected, onTab, onMore, Modifier.weight(1f))
            }
        }
        HorizontalDivider(Modifier.align(Alignment.TopCenter), color = CompanionColor.CardBorder)
    }
}

@Composable
private fun NavigationItem(state: CompanionState, destination: NavigationDestination, selected: NavigationDestination,
    onTab: (MainTab) -> Unit, onMore: () -> Unit, modifier: Modifier, showLabel: Boolean = true) {
    val active = destination == selected
    val color = if (active) CompanionColor.Text else CompanionColor.TextDim
    val status = navigationStatus(state, destination)
    Column(modifier.fillMaxHeight().heightIn(min = 64.dp).clip(LocalCompanionTokens.current.shapes.shape(LocalCompanionTokens.current.shapes.small))
        .background(Color.Transparent)
        .testTag(destination.tab?.let { "nav.${it.name.lowercase()}" } ?: "nav.more")
        .selectable(active, role = Role.Tab, onClick = { destination.tab?.let(onTab) ?: onMore() })
        .semantics { contentDescription = destination.label; if (status != null) stateDescription = status },
        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        NavigationIconSlot(active, status != null, if (destination == NavigationDestination.CHATS || destination == NavigationDestination.MORE) CompanionColor.Signal else CompanionColor.Warn) { NavigationIcon(destination, color) }
        NavigationLabel(destination.label, color, showLabel, active)
    }
}

/** Unread or armed state for a destination. Announced as state, drawn as a ringed badge, never colour alone. */
internal fun navigationStatus(state: CompanionState, destination: NavigationDestination): String? = when (destination) {
    NavigationDestination.CHATS -> if (state.visibleSessions.any { it.unread } || state.unreadRooms.isNotEmpty()) "Unread conversations" else null
    NavigationDestination.DEVICE -> when {
        state.externalHands && !state.externalHandsReachable -> "Hands unavailable"
        state.externalHandsArmed || state.arm != DeviceArm.DISARMED -> "Hands control on"
        else -> null
    }
    // A host is behind on Hermes: announced as state, drawn as the same ringed badge, never colour alone.
    NavigationDestination.MORE -> if (state.hostUpdates.values.any { it.offersUpdateBadge() }) "Hermes update available" else null
    else -> null
}

/** The selected destination sits on an accent wash pill; colour is never the only selection cue. */
@Composable
private fun NavigationIconSlot(active: Boolean, dot: Boolean = false, dotColor: Color = CompanionColor.Signal, content: @Composable () -> Unit) {
    val tokens = LocalCompanionTokens.current
    Box(Modifier.width(52.dp).height(32.dp)) {
        Box(Modifier.matchParentSize()
            .clip(tokens.shapes.shape(tokens.shapes.pill))
            .background(if (active) tokens.colors.accentContainer else Color.Transparent)
            .testTag(if (active) "nav.indicator" else "nav.slot"), contentAlignment = Alignment.Center) {
            content()
        }
        // A 10dp badge with a background-coloured ring stays distinct from the icon in every theme.
        if (dot) Box(Modifier.align(Alignment.TopEnd).padding(top = 2.dp, end = CompanionSpace.Sm).size(10.dp)
            .background(CompanionColor.VoidElevated, CircleShape).padding(2.dp).background(dotColor, CircleShape)
            .testTag("nav.badge"))
    }
}

@Composable
private fun NavigationLabel(label: String, color: Color, visible: Boolean, active: Boolean = false) {
    if (visible) Text(label, style = MaterialTheme.typography.labelMedium.copy(
        fontSize = 12.sp, lineHeight = 16.sp, letterSpacing = 0.sp,
        fontWeight = if (active) androidx.compose.ui.text.font.FontWeight.SemiBold else androidx.compose.ui.text.font.FontWeight.Medium), color = color,
        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        maxLines = 1,
        softWrap = false,
        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        modifier = Modifier.padding(top = 2.dp, bottom = CompanionSpace.Xs, start = 2.dp, end = 2.dp))
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun VoiceNavigationAction(active: Boolean, onClick: () -> Unit, modifier: Modifier, showLabel: Boolean = true, onDictate: () -> Unit = {}, resume: Boolean = false) {
    val color = if (active) CompanionColor.Signal else CompanionColor.TextDim
    Column(modifier.fillMaxHeight().heightIn(min = 64.dp).clip(LocalCompanionTokens.current.shapes.shape(LocalCompanionTokens.current.shapes.small))
        .background(Color.Transparent)
        .combinedClickable(role = Role.Button, onClick = onClick, onLongClick = onDictate, onLongClickLabel = "Dictate message")
        .testTag("nav.voice").semantics { contentDescription = if (active) "Open voice controls" else if (resume) "Resume voice conversation" else "Start voice conversation" },
        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        VoiceNavigationGlyph(active)
        NavigationLabel(if (resume) "Resume" else "Voice", color, showLabel, active)
    }
}


/** A centre action with ink fill, while its label and touch slot align with every destination. */
@Composable
private fun VoiceNavigationGlyph(active: Boolean) {
    val tokens = LocalCompanionTokens.current
    Box(Modifier.width(52.dp).height(32.dp)
        .clip(tokens.shapes.shape(tokens.shapes.medium))
        .background(if (active) tokens.colors.accent else tokens.colors.ink)
        .testTag("nav.voice.surface"), contentAlignment = Alignment.Center) {
        VoiceControlIcon(VoiceControlGlyph.WAVE, if (active) tokens.colors.onAccent else tokens.colors.onInk)
    }
}

@Composable
private fun NavigationIcon(destination: NavigationDestination, color: Color) {
    if (destination == NavigationDestination.BOTS || LocalCompanionTokens.current.brandSignature != BrandSignature.SIGNAL) {
        MaterialSymbol(when (destination) {
            NavigationDestination.BOTS -> "smart_toy"
            NavigationDestination.CHATS -> "chat_bubble"
            NavigationDestination.DEVICE -> "smartphone"
            else -> "more_horiz"
        }, color)
        return
    }
    Canvas(Modifier.size(24.dp)) {
        withTransform({ scale(size.width / 24f, size.height / 24f, Offset.Zero) }) {
            val stroke = Stroke(1.8f, cap = StrokeCap.Round)
            when (destination) {
                NavigationDestination.CHATS -> {
                    val bubble = Path().apply {
                        moveTo(4f, 3f); lineTo(20f, 3f); quadraticTo(22f, 3f, 22f, 5f)
                        lineTo(22f, 16f); quadraticTo(22f, 18f, 20f, 18f)
                        lineTo(9f, 18f); lineTo(3f, 22f); lineTo(3f, 18f)
                        quadraticTo(2f, 18f, 2f, 16f); lineTo(2f, 5f)
                        quadraticTo(2f, 3f, 4f, 3f); close()
                    }
                    drawPath(bubble, color, style = stroke)
                    drawLine(color, Offset(7f, 8f), Offset(17f, 8f), 1.8f, StrokeCap.Round)
                    drawLine(color, Offset(7f, 13f), Offset(14f, 13f), 1.8f, StrokeCap.Round)
                }
                NavigationDestination.BOTS -> Unit
                NavigationDestination.DEVICE -> {
                    drawRoundRect(color, Offset(6f, 2f), Size(12f, 20f), CornerRadius(3f), style = stroke)
                    drawLine(color, Offset(10f, 18f), Offset(14f, 18f), 1.8f, StrokeCap.Round)
                }
                NavigationDestination.MORE -> listOf(5f, 12f, 19f).forEach { drawCircle(color, 1.7f, Offset(it, 12f)) }
            }
        }
    }
}

/** Wide phone/tablet layouts keep the same destinations in a labelled rail. */
@Composable
internal fun AppNavigationRail(state: CompanionState, onTab: (MainTab) -> Unit, onMore: () -> Unit, onVoice: () -> Unit) {
    Row(Modifier.fillMaxHeight().background(CompanionColor.VoidElevated)) {
        Column(Modifier.width(104.dp).fillMaxHeight().selectableGroup()
            .testTag("navigation.rail"), horizontalAlignment = Alignment.CenterHorizontally) {
            NavigationDestination.entries.take(2).forEach { RailDestination(state, it, onTab, onMore) }
            Column(Modifier.fillMaxWidth().heightIn(min = 72.dp).clickable(role = Role.Button, onClick = onVoice)
                .testTag("nav.voice").semantics { contentDescription = "Open voice controls" }
                .padding(CompanionSpace.Sm), horizontalAlignment = Alignment.CenterHorizontally) {
                VoiceNavigationGlyph(state.isVoiceStreamActive)
                NavigationLabel("Voice", CompanionColor.TextDim, true)
            }
            NavigationDestination.entries.drop(2).forEach { RailDestination(state, it, onTab, onMore) }
        }
        VerticalDivider(color = CompanionColor.CardBorder)
    }
}

@Composable
private fun RailDestination(state: CompanionState, destination: NavigationDestination, onTab: (MainTab) -> Unit, onMore: () -> Unit) {
    val active = navigationDestination(state.tab, false) == destination
    val color = if (active) CompanionColor.Text else CompanionColor.TextDim
    Column(Modifier.fillMaxWidth().heightIn(min = 72.dp)
        .testTag(destination.tab?.let { "nav.${it.name.lowercase()}" } ?: "nav.more")
        .selectable(active, role = Role.Tab, onClick = { destination.tab?.let(onTab) ?: onMore() })
        .semantics { contentDescription = destination.label
            navigationStatus(state, destination)?.let { stateDescription = it }
        }
        .padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        val status = navigationStatus(state, destination)
        NavigationIconSlot(active, status != null, if (destination == NavigationDestination.CHATS || destination == NavigationDestination.MORE) CompanionColor.Signal else CompanionColor.Warn) { NavigationIcon(destination, color) }
        NavigationLabel(destination.label, color, true, active)
    }
}

internal data class MoreDestination(val tab: MainTab, val label: String, val description: String)
/**
 * Tools first; host setup sits with Appearance and Settings below. Profiles are not listed: the
 * Bots tab and the header agent chip pick them, and the agent sheet links to every profile.
 */
internal val moreDestinations = listOf(
    MoreDestination(MainTab.REMINDERS, "Schedules", "Scheduled jobs and reminders"),
    MoreDestination(MainTab.CONSOLE, "Coding sessions", "Terminals and coding agents"),
    MoreDestination(MainTab.REVIEW, "Code review", "Changes, files and commits"),
)
internal val hostsDestination = MoreDestination(MainTab.GATEWAY, "Hermes hosts", "Paired computers and alerts")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NavigationMoreSheet(state: CompanionState, onTab: (MainTab) -> Unit, onSettings: () -> Unit, onDismiss: () -> Unit, onAppearance: () -> Unit = {}, onConnections: () -> Unit = {},
    modifier: Modifier = Modifier, connectionsModifier: Modifier = Modifier) {
    CompanionSheet(onDismissRequest = onDismiss, dragHandle = null, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = CompanionColor.SurfaceElevated, contentColor = CompanionColor.Text,
        shape = LocalCompanionTokens.current.shapes.shape(LocalCompanionTokens.current.shapes.extraLarge).copy(
            bottomStart = androidx.compose.foundation.shape.CornerSize(0.dp), bottomEnd = androidx.compose.foundation.shape.CornerSize(0.dp)),
        scrimColor = LocalCompanionTokens.current.colors.scrim) {
        Box(modifier) { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(bottom = 24.dp).testTag("navigation.more")) {
            app.hermes.companion.design.SheetHeading("More", onDismiss, modifier = Modifier.padding(horizontal = CompanionSpace.Page))
            @Composable fun DestinationRow(item: MoreDestination) {
                val selected = state.tab == item.tab && state.openSessionId == null && !state.inRoom
                val behind = item.tab == MainTab.GATEWAY && state.hostUpdates.values.any { it.offersUpdateBadge() }
                MoreRow(item.label, item.description, "nav.${item.tab.name.lowercase()}", selected, trailing = if (behind) "Update available" else "") { onDismiss(); onTab(item.tab) }
            }
            MoreGroup("Workspace")
            DestinationRow(hostsDestination)
            // Distinct from Hermes hosts: this opens the multi-runtime connection switcher (Hermes, OpenClaw, Codync).
            Box(connectionsModifier) {
                MoreRow("Connections", "Switch or add Hermes, OpenClaw or Codync", "nav.connections", false) { onDismiss(); onConnections() }
            }
            DestinationRow(moreDestinations.first())
            MoreGroup("Developer")
            moreDestinations.drop(1).forEach { DestinationRow(it) }
            MoreGroup("Deck")
            MoreRow("Appearance", "System, light or dark", "nav.appearance", false) { onDismiss(); onAppearance() }
            MoreRow("Settings", "Voice, calls, alerts and app lock", "nav.settings", false) { onDismiss(); onSettings() }
        } }
    }
}

@Composable
private fun MoreGroup(title: String) {
    Text(title, style = CompanionType.Meta, color = CompanionColor.TextDim,
        modifier = Modifier.fillMaxWidth().semantics { heading() }.padding(start = CompanionSpace.Page, end = CompanionSpace.Page, top = 16.dp, bottom = 4.dp))
}

@Composable
private fun MoreRow(label: String, description: String, tag: String, selected: Boolean, trailing: String = "", onClick: () -> Unit) {
    val large = androidx.compose.ui.platform.LocalDensity.current.fontScale >= 1.3f
    val icon = when (tag) {
        "nav.appearance" -> "palette"
        "nav.gateway" -> "computer"
        "nav.connections" -> "hub"
        "nav.review" -> "difference"
        "nav.reminders" -> "schedule"
        "nav.console" -> "terminal"
        else -> "settings"
    }
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag(tag)
        .clickable(role = Role.Button, onClick = onClick).padding(horizontal = CompanionSpace.Page, vertical = CompanionSpace.Sm),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Md)) {
        MaterialSymbol(icon, CompanionColor.TextDim)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(label, style = CompanionType.Button, maxLines = if (large) 2 else 1, softWrap = large,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            Text(description, style = CompanionType.Meta, maxLines = if (large) 3 else 2,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        }
        if (tag == "nav.appearance") Text(
            app.hermes.companion.settings.LocalAppearancePreferences.current.mode.wireValue.replaceFirstChar { it.titlecase() },
            style = CompanionType.Meta,
            maxLines = 1,
            softWrap = false,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
        else if (trailing.isNotBlank()) Text(
            trailing,
            style = CompanionType.Meta,
            color = CompanionColor.Text,
            maxLines = 1,
            softWrap = false,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 128.dp).testTag("$tag.trailing"),
        )
        else if (selected) MaterialSymbol("check", CompanionColor.Text)
    }
}
