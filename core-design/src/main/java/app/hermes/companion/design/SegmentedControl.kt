package app.hermes.companion.design

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * A choice among a few peers (Connect runtime, Hands tabs): a tonal track with the selected
 * segment raised. No radio dots. At 1.3x text and above it becomes a vertical list with a
 * trailing check, so long labels never wrap mid-word.
 */
@Composable
fun SegmentedControl(
    options: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    /** Semantics role of each option; tabs pass [Role.Tab]. */
    role: Role = Role.RadioButton,
    enabled: Boolean = true,
    /** Stable per-option test tags; defaults to `segmented.<index>`. */
    optionTags: List<String>? = null,
) {
    val palette = LocalCompanionTokens.current.colors
    val track = RoundedCornerShape(12.dp)
    val segment = RoundedCornerShape(9.dp)
    val stacked = LocalDensity.current.fontScale >= 1.3f
    val base = modifier.fillMaxWidth().clip(track).background(palette.surfaceMuted).padding(4.dp)
        .selectableGroup().testTag("segmented")
    @Composable
    fun Label(text: String, on: Boolean, modifier: Modifier) = Text(text, modifier = modifier,
        style = CompanionType.Label.copy(color = if (on) palette.textPrimary else palette.textSecondary,
            fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium),
        textAlign = if (stacked) TextAlign.Start else TextAlign.Center,
        maxLines = if (stacked) Int.MAX_VALUE else 1, overflow = TextOverflow.Ellipsis)

    fun Modifier.option(index: Int, on: Boolean) = this
        .heightIn(min = 48.dp)
        .clip(segment)
        .then(if (on) Modifier.background(palette.surface).border(1.dp, palette.border, segment) else Modifier)
        .selectable(selected = on, enabled = enabled, role = role, onClick = { onSelect(index) })
        .testTag(optionTags?.getOrNull(index) ?: "segmented.$index")

    if (stacked) {
        Column(base, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            options.forEachIndexed { index, text ->
                val on = index == selected
                Row(Modifier.fillMaxWidth().option(index, on).padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Label(text, on, Modifier.weight(1f))
                    if (on) MaterialSymbol("check", palette.textPrimary, size = 20.dp)
                }
            }
        }
    } else {
        Row(base) {
            options.forEachIndexed { index, text ->
                val on = index == selected
                Box(Modifier.weight(1f).option(index, on).padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
                    Label(text, on, Modifier)
                }
            }
        }
    }
}
