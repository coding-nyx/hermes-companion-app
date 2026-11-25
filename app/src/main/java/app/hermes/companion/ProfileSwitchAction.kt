package app.hermes.companion

import androidx.compose.foundation.layout.size
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.hermes.companion.design.CompanionColor
import app.hermes.companion.design.StudioSymbol

/** Always visible, rather than hidden in page options; an icon like the toolbar actions beside it. */
@Composable
internal fun ProfileSwitchAction(onClick: () -> Unit, enabled: Boolean) {
    IconButton(onClick = onClick, enabled = enabled,
        modifier = Modifier.size(48.dp).testTag("context.agent")
            .semantics { contentDescription = "Switch agent profile" }) {
        StudioSymbol("smart_toy", color = if (enabled) CompanionColor.Text else CompanionColor.TextMute)
    }
}
