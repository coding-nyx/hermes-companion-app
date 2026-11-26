package app.hermes.companion.profiles

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.companion.design.CompanionColor
import app.hermes.companion.design.CompanionSpace
import app.hermes.companion.design.CompanionType
import app.hermes.companion.design.FetchPane
import app.hermes.companion.design.FetchRow
import app.hermes.companion.design.Hairline
import app.hermes.companion.design.LiveDot
import app.hermes.companion.design.ProfileGlyph
import app.hermes.companion.model.ProfileRef

/**
 * Every agent on the host as a flat row: avatar, name, model and chats, a check on the current one.
 * Tapping a row switches; explicit loading text communicates a pending switch without blinking.
 */
@Composable
fun ProfilesScreen(
    profiles: List<ProfileRef>,
    activeId: String?,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    /** Thread list for the active profile in flight (profile switch). */
    switching: Boolean = false,
    hostName: String = "",
    /** Opens the host dashboard, where profiles are created. */
    onOpenDashboard: (() -> Unit)? = null,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(CompanionColor.Void)
            .testTag("profiles.list"),
    ) {
        if (switching) {
            FetchRow(label = "Switching profile…", modifier = Modifier.testTag("profiles.switching"))
        }
        if (profiles.isEmpty()) {
            FetchPane(
                label = "No agent profiles yet",
                hint = "Agent profiles are created in the Hermes dashboard" +
                    (if (hostName.isBlank()) "" else " on $hostName") + ". Add one there and it will appear here.",
                actionLabel = if (onOpenDashboard != null) "Open Hermes dashboard" else null,
                onAction = onOpenDashboard,
                modifier = Modifier
                    .weight(1f)
                    .testTag("profiles.empty"),
            )
            return
        }
        LazyColumn(Modifier.weight(1f), contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 16.dp)) {
            item {
                Text("Each agent keeps its own chats.", style = CompanionType.Secondary, color = CompanionColor.TextDim,
                    modifier = Modifier.padding(horizontal = CompanionSpace.Page, vertical = 12.dp))
            }
            itemsIndexed(profiles, key = { _, it -> it.id }) { index, profile ->
                ProfileChoice(profile = profile, selected = profile.id == activeId,
                    enabled = !switching, switching = switching, divider = index > 0,
                    onSelect = { onSelect(profile.id) },
                    modifier = Modifier.testTag("profiles.row.${profile.id}"))
            }
        }
    }
}
