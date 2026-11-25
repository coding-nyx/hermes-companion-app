package app.hermes.companion.design

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.draw.drawBehind
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.text.TextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Visual weight of an [ActionButton]. One accent, no fills except the primary. */
enum class ActionKind { PRIMARY, GHOST, DANGER }

/** Centers text inside the action's touch target instead of using text as a 48dp spacer. */
@Composable
fun ActionText(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = CompanionType.Label,
    maxLines: Int = Int.MAX_VALUE,
    softWrap: Boolean = true,
    overflow: TextOverflow = TextOverflow.Ellipsis,
) {
    Box(modifier.sizeIn(minWidth = CompanionSpace.Touch, minHeight = CompanionSpace.Touch), contentAlignment = Alignment.Center) {
        Text(text, style = style, maxLines = maxLines, softWrap = softWrap, overflow = overflow)
    }
}

/**
 * Shared action with a 48dp target, wrapping text and an explicit busy state.
 * Primary actions use the accent fill; secondary actions stay unfilled.
 */
@Composable
fun ActionButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    kind: ActionKind = ActionKind.GHOST,
    enabled: Boolean = true,
    busy: Boolean = false,
    busyLabel: String = "…",
) {
    val active = enabled && !busy
    var focused by remember { mutableStateOf(false) }
    val accent = when (kind) {
        ActionKind.PRIMARY, ActionKind.GHOST -> CompanionColor.Action
        ActionKind.DANGER -> CompanionColor.Danger
    }
    val fg = if (!active) CompanionColor.TextMute else if (kind == ActionKind.PRIMARY) CompanionColor.OnAction else accent
    val bg = if (kind == ActionKind.PRIMARY && active) CompanionColor.Action else Color.Transparent
    val shape = LocalCompanionTokens.current.shapes.shape(LocalCompanionTokens.current.shapes.small)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = if (kind == ActionKind.PRIMARY) Arrangement.Center else Arrangement.Start,
        modifier = modifier
            .clip(shape)
            .background(bg)
            .border(if (focused) 2.dp else 1.dp, if (focused) LocalCompanionTokens.current.colors.focus else if (kind == ActionKind.PRIMARY && active) accent else CompanionColor.LineStrong, shape)
            .onFocusChanged { focused = it.isFocused }
            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
            .clickable(enabled = active, role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 12.dp),
    ) {
        if (busy) {
            SignalCursor()
            Spacer(Modifier.width(CompanionSpace.Sm))
        }
        Text(
            text = studioLabel(if (busy) busyLabel else label),
            style = CompanionType.Button.copy(color = fg),
            maxLines = Int.MAX_VALUE,
            softWrap = true,
        )
    }
}

/** Shared section label with optional trailing actions. */
@Composable
fun SectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = CompanionSpace.Xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = studioLabel(title),
            style = CompanionType.Meta,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        trailing?.invoke()
    }
}

/** Weighted label/value row; values use the brighter text color. */
@Composable
fun KeyValueRow(label: String, value: String, modifier: Modifier = Modifier, valueColor: Color = CompanionColor.Text) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = CompanionSpace.Xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = CompanionType.Caption,
            maxLines = 3,
            modifier = Modifier.weight(0.36f),
        )
        Text(
            text = value,
            style = CompanionType.Caption.copy(color = valueColor),
            maxLines = 4,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(0.64f),
        )
    }
}

/** Accessible switch row with a shared label and optional helper text. */
@Composable
fun ToggleRow(
    label: String,
    on: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    hint: String? = null,
    enabled: Boolean = true,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 72.dp)
            .toggleable(value = on, enabled = enabled, role = Role.Switch, onValueChange = { onToggle() })
            .padding(vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = label,
                style = CompanionType.RowTitle,
            )
            if (!hint.isNullOrBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(text = hint, style = CompanionType.Caption)
            }
        }
        Spacer(Modifier.width(CompanionSpace.Md))
        androidx.compose.material3.Switch(checked = on, onCheckedChange = null, enabled = enabled)
    }
}

/**
 * Error / warning banner under the header, with optional actions and wrapping text.
 * Every tab that has no error slot of its own renders host failures here instead of swallowing them.
 */
@Composable
fun StatusStrip(
    text: String,
    modifier: Modifier = Modifier,
    tone: Color = CompanionColor.Danger,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    secondaryActionLabel: String? = null,
    onSecondaryAction: (() -> Unit)? = null,
) {
    val shape = RoundedCornerShape(CompanionSpace.RadiusSmall)
    // Two actions get their own line so long notices and large text can reflow.
    if (secondaryActionLabel != null && onSecondaryAction != null) {
        Column(modifier.fillMaxWidth().clip(shape)
            .drawBehind { drawLine(tone, Offset(0f, 0f), Offset(0f, size.height), 2.dp.toPx()) }
            .padding(horizontal = CompanionSpace.Lg, vertical = CompanionSpace.Sm)) {
            Text(text, style = CompanionType.Caption.copy(color = tone))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Md)) {
                if (actionLabel != null && onAction != null) {
                    StatusStripAction(actionLabel, onAction, Modifier.weight(1f))
                }
                StatusStripAction(secondaryActionLabel, onSecondaryAction, Modifier.weight(1f))
            }
        }
        return
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .drawBehind { drawLine(tone, Offset(0f, 0f), Offset(0f, size.height), 2.dp.toPx()) }
            .padding(horizontal = CompanionSpace.Lg, vertical = CompanionSpace.Sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Md),
    ) {
        Text(
            text = text,
            style = CompanionType.Caption.copy(color = tone),
            modifier = Modifier.weight(1f),
        )
        if (actionLabel != null && onAction != null) {
            StatusStripAction(actionLabel, onAction)
        }
    }
}

@Composable
private fun StatusStripAction(label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Text(label, style = CompanionType.Caption.copy(color = CompanionColor.TextDim),
        modifier = modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = 12.dp, horizontal = 4.dp))
}

/**
 * Full-body pane while the operator connection is being rebuilt (host switch, reconnect with creds).
 * Replaces the stale tab content so the previous host's threads are never shown under a new host name.
 */
@Composable
fun SwitchingPane(
    hostName: String,
    origin: String,
    modifier: Modifier = Modifier,
    label: String = "Switching host",
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(CompanionColor.Void)
            .testTag("shell.switching"),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        RobotMark(size = 44.dp, awake = true)
        Spacer(Modifier.height(CompanionSpace.Lg))
        Text(
            text = "Switching to ${hostName.ifBlank { origin.substringAfter("://") }}…",
            style = CompanionType.Body,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        FetchPane(
            label = label,
            hint = null,
            scanning = true,
        )
    }
}

/**
 * The companion's face: rounded head, two signal eyes, antenna. Same geometry as the launcher icon
 * so the connect and boot screens carry the identity. [awake] lights the eyes; asleep is dim.
 */
@Composable
fun RobotMark(modifier: Modifier = Modifier, size: Dp = 56.dp, awake: Boolean = true, color: Color = CompanionColor.Ink) {
    val eye = if (awake) color else CompanionColor.TextMute
    Canvas(modifier.size(size).semantics { contentDescription = "Companion icon, placeholder" }) {
        val w = this.size.width
        val h = this.size.height
        val stroke = Stroke(width = w * 0.045f)
        // Antenna
        drawLine(color, Offset(w * 0.5f, h * 0.06f), Offset(w * 0.5f, h * 0.2f), strokeWidth = stroke.width)
        drawCircle(color, radius = w * 0.045f, center = Offset(w * 0.5f, h * 0.06f))
        // Head
        drawRoundRect(
            color = color,
            topLeft = Offset(w * 0.14f, h * 0.2f),
            size = Size(w * 0.72f, h * 0.66f),
            cornerRadius = CornerRadius(w * 0.12f),
            style = stroke,
        )
        // Ears
        drawRect(color, Offset(w * 0.04f, h * 0.44f), Size(w * 0.1f, h * 0.18f), style = stroke)
        drawRect(color, Offset(w * 0.86f, h * 0.44f), Size(w * 0.1f, h * 0.18f), style = stroke)
        // Eyes
        drawRoundRect(eye, Offset(w * 0.28f, h * 0.4f), Size(w * 0.14f, h * 0.16f), CornerRadius(w * 0.02f))
        drawRoundRect(eye, Offset(w * 0.58f, h * 0.4f), Size(w * 0.14f, h * 0.16f), CornerRadius(w * 0.02f))
        // Mouth
        drawLine(color, Offset(w * 0.34f, h * 0.7f), Offset(w * 0.66f, h * 0.7f), strokeWidth = stroke.width)
        drawLine(color, Offset(w * 0.44f, h * 0.7f), Offset(w * 0.44f, h * 0.76f), strokeWidth = stroke.width)
        drawLine(color, Offset(w * 0.56f, h * 0.7f), Offset(w * 0.56f, h * 0.76f), strokeWidth = stroke.width)
    }
}
