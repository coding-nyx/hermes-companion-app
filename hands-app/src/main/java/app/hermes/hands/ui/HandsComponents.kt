package app.hermes.hands.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.companion.design.CompanionColor
import app.hermes.companion.design.CompanionType
import app.hermes.companion.design.LocalCompanionTokens

/** What a status dot means. Off is neutral, never alarming. */
enum class StatusTone { NEUTRAL, ACTIVE, WARNING, DANGER }

/** Dot plus a word, as in Companion's connection status; colour is never the only signal. */
@Composable
fun StatusChip(text: String, tone: StatusTone = StatusTone.NEUTRAL, modifier: Modifier = Modifier) {
    val tokens = LocalCompanionTokens.current
    val dot = when (tone) {
        StatusTone.ACTIVE -> CompanionColor.Success
        StatusTone.WARNING -> CompanionColor.Warn
        StatusTone.DANGER -> CompanionColor.Danger
        StatusTone.NEUTRAL -> CompanionColor.TextMute
    }
    Row(
        modifier
            .clip(tokens.shapes.shape(tokens.shapes.pill))
            .background(CompanionColor.VoidSurface)
            .padding(start = 8.dp, end = 10.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            Modifier.size(8.dp).background(dot, CircleShape)
                .then(if (tone == StatusTone.NEUTRAL) Modifier.border(1.dp, CompanionColor.LineStrong, CircleShape) else Modifier),
        )
        Text(text, style = CompanionType.Caption.copy(color = CompanionColor.Text), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** A labelled status; [titled] makes the label the row's title. The chip moves under its label at large text. */
@Composable
fun ProtocolStatus(label: String, value: String, tone: StatusTone = StatusTone.NEUTRAL, modifier: Modifier = Modifier, titled: Boolean = false) {
    val labelStyle = if (titled) CompanionType.RowTitle else CompanionType.Secondary
    if (LocalDensity.current.fontScale >= 1.4f) {
        Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(label, style = labelStyle)
            StatusChip(value, tone)
        }
    } else {
        Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = labelStyle, modifier = Modifier.weight(1f).padding(end = 8.dp))
            StatusChip(value, tone)
        }
    }
}

/** A flat titled section separated by a hairline, as on Companion's settings pages. */
@Composable
fun HandsSection(
    title: String,
    modifier: Modifier = Modifier,
    divider: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(vertical = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, style = CompanionType.TitleSmall)
            content()
        }
        if (divider) HorizontalDivider(color = CompanionColor.Line)
    }
}

/** A quiet well for codes, addresses and requester details. */
@Composable
fun InsetWell(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val tokens = LocalCompanionTokens.current
    Column(
        modifier.fillMaxWidth()
            .clip(tokens.shapes.shape(tokens.shapes.medium))
            .background(CompanionColor.VoidSurface)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        content = content,
    )
}

/** Opaque surface for dialogs, so content is legible over the scrim. */
@Composable
fun ModalSurface(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val tokens = LocalCompanionTokens.current
    val shape = tokens.shapes.shape(tokens.shapes.large)
    Column(
        modifier.clip(shape)
            .background(CompanionColor.VoidElevated)
            .border(1.dp, CompanionColor.Line, shape)
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        content = content,
    )
}

/** Page tabs with equal 48dp targets; large text or narrow screens wrap them into two rows. */
@Composable
fun SegmentedTabs(
    items: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalCompanionTokens.current
    BoxWithConstraints(
        modifier.fillMaxWidth()
            .clip(tokens.shapes.shape(tokens.shapes.medium))
            .background(CompanionColor.VoidSurface)
            .padding(4.dp),
    ) {
        val compactGrid = LocalDensity.current.fontScale >= 1.5f || maxWidth < 250.dp
        val columns = if (compactGrid) 2 else items.size.coerceAtLeast(1)
        val itemShape = tokens.shapes.shape(tokens.shapes.small)
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            items.withIndex().chunked(columns).forEach { row ->
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    row.forEach { item ->
                        val selected = selectedIndex == item.index
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .defaultMinSize(minHeight = 48.dp)
                                .clip(itemShape)
                                .background(if (selected) CompanionColor.VoidElevated else Color.Transparent)
                                .then(if (selected) Modifier.border(1.dp, CompanionColor.Line, itemShape) else Modifier)
                                .clickable(role = Role.Tab, onClick = { onSelect(item.index) })
                                .testTag("hands.tab.${item.value.lowercase()}")
                                .padding(horizontal = 6.dp, vertical = 8.dp),
                        ) {
                            Text(
                                item.value,
                                style = CompanionType.Label.copy(
                                    color = if (selected) CompanionColor.Text else CompanionColor.TextDim,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                ),
                                maxLines = if (compactGrid) 2 else 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** One option in a single-choice list. The accent marks the selection. */
@Composable
fun ChoiceRow(
    title: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    detail: String? = null,
    value: String? = null,
) {
    val tokens = LocalCompanionTokens.current
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(tokens.shapes.shape(tokens.shapes.small))
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(
            selected, null,
            colors = RadioButtonDefaults.colors(selectedColor = CompanionColor.Accent, unselectedColor = CompanionColor.LineStrong),
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = CompanionType.RowTitle)
            if (!detail.isNullOrBlank()) Text(detail, style = CompanionType.Caption)
        }
        if (!value.isNullOrBlank()) Text(value, style = CompanionType.Caption)
    }
}
