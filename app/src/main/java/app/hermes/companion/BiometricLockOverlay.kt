package app.hermes.companion

import app.hermes.companion.design.*

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import app.hermes.companion.design.CompanionColor
import app.hermes.companion.design.CompanionSpace
import app.hermes.companion.design.CompanionType

@Composable
fun BiometricLockOverlay(onUnlock: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(CompanionColor.Void)
            .heightIn(min = 48.dp).clickable(onClick = {})
            .testTag("lock.overlay"),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(CompanionSpace.Lg),
        ) {
            MaterialSymbol("lock", CompanionColor.Text, Modifier.padding(8.dp))
            Text(text = "Unlock Companion", style = CompanionType.Title, modifier = Modifier.testTag("lock.status"))
            Text(
                text = "Use biometrics or your device PIN",
                style = CompanionType.Caption.copy(color = CompanionColor.TextMute),
            )
            ActionText(
                text = "Unlock",
                style = CompanionType.Caption.copy(color = CompanionColor.Text),
                modifier = Modifier
                    .testTag("lock.unlock")

                    .heightIn(min = 48.dp).clickable(onClick = onUnlock)
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            )
        }
    }
}
