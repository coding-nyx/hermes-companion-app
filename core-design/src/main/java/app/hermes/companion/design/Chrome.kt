package app.hermes.companion.design

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
fun Hairline(modifier: Modifier = Modifier) {
    HorizontalDivider(
        modifier = modifier,
        thickness = CompanionSpace.Hairline,
        color = CompanionColor.Line,
    )
}

@Composable
fun ProfileGlyph(
    code: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
) {
    val fg = if (selected) CompanionColor.Ink else CompanionColor.TextMute
    Box(
        modifier = modifier
            .size(if (onClick != null) 48.dp else 40.dp)
            .background(if (selected) CompanionColor.VoidSurface else CompanionColor.VoidSurface, androidx.compose.foundation.shape.CircleShape)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = code, style = CompanionType.Caption.copy(color = fg))
    }
}

@Composable
fun HudDot(label: String, on: Boolean, degraded: Boolean = false, modifier: Modifier = Modifier) {
    val color = when {
        degraded -> CompanionColor.Warn
        on -> CompanionColor.Success
        else -> CompanionColor.TextMute
    }
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        if (on || degraded) {
            MaterialSymbol(if (degraded) "warning" else "check_circle", color = color, size = 16.dp)
            Spacer(Modifier.width(4.dp))
        }
        Text(text = studioLabel(label), style = CompanionType.Caption.copy(color = color))
    }
}

@Composable
fun MachineChip(label: String, modifier: Modifier = Modifier) {
    Text(
        text = studioLabel(label),
        style = CompanionType.Caption.copy(color = CompanionColor.TextDim),
        modifier = modifier
            .padding(horizontal = 4.dp, vertical = 2.dp),
    )
}

@Composable
fun SignalRow(label: String, value: String, modifier: Modifier = Modifier) {
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        Text(text = label, style = CompanionType.Caption)
        Spacer(Modifier.width(CompanionSpace.Sm))
        Text(text = value, style = CompanionType.Caption.copy(color = CompanionColor.Text))
    }
}
