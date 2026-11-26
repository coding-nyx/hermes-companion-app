package app.hermes.companion.profiles

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import app.hermes.companion.design.*
import app.hermes.companion.model.ProfileRef

/**
 * Same host-scoped agent choice in the quick switcher and the full profile list: a flat roster row
 * (avatar, name, model and chats) with a trailing check on the current agent, like every other list.
 */
@Composable
internal fun ProfileChoice(
    profile: ProfileRef,
    selected: Boolean,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    switching: Boolean = false,
    /** Hairline above the row, inset to the text; never above the first row. */
    divider: Boolean = false,
) {
    val line = CompanionColor.Line
    Row(
        modifier.fillMaxWidth().heightIn(min = 72.dp)
            .drawBehind { if (divider) drawLine(line, Offset(72.dp.toPx(), 0f), Offset(size.width, 0f), 1.dp.toPx()) }
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onSelect)
            .semantics { stateDescription = if (selected) "Current agent profile" else "Available agent profile" }
            .padding(horizontal = CompanionSpace.Page, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        app.hermes.companion.design.IdentityAvatar(profile.id, profile.displayName)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(profile.displayName, style = CompanionType.RowTitle, color = CompanionColor.Text,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            // Model and history only; internal ids and zero counts are noise here.
            val detail = buildList {
                if (selected && switching) add("Switching…")
                if (profile.model.isNotBlank()) add(profile.model.substringAfterLast("/"))
                if (profile.sessionCount > 0) add(if (profile.sessionCount == 1) "1 chat" else "${profile.sessionCount} chats")
            }.joinToString(" · ")
            if (detail.isNotBlank()) Text(detail, style = CompanionType.Secondary, color = CompanionColor.TextDim,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (selected) ControlIcon(ControlGlyph.CHECK, color = CompanionColor.Text)
    }
}
