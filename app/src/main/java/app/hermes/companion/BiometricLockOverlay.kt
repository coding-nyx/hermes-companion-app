package app.hermes.companion

import app.hermes.companion.design.*

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/** Full-screen app lock: brand mark, one plain title and a single primary Unlock action. */
@Composable
fun BiometricLockOverlay(onUnlock: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(CompanionColor.Void)
            // Swallow taps so nothing behind the lock can be reached.
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = {})
            .padding(horizontal = CompanionSpace.Page)
            .testTag("lock.overlay"),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier.widthIn(max = 360.dp).fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(CompanionSpace.Md),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Sm)) {
                DeckMark(size = 32.dp)
                Text("Hermes Deck", style = CompanionType.TitleSmall)
            }
            Spacer(Modifier.height(CompanionSpace.Lg))
            MaterialSymbol("lock", CompanionColor.Text)
            Text(text = "Unlock Hermes Deck", style = CompanionType.Title, textAlign = TextAlign.Center,
                modifier = Modifier.testTag("lock.status").semantics { heading() })
            Text(
                text = "Use your fingerprint, face or phone PIN to continue.",
                style = CompanionType.Body.copy(color = CompanionColor.TextDim),
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(CompanionSpace.Sm))
            ActionButton("Unlock", onUnlock, kind = ActionKind.PRIMARY,
                modifier = Modifier.fillMaxWidth().testTag("lock.unlock"))
        }
    }
}
