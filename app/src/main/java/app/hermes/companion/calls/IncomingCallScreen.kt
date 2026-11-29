package app.hermes.companion.calls

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.hermes.companion.design.ActionButton
import app.hermes.companion.design.ActionKind
import app.hermes.companion.design.CompanionColor
import app.hermes.companion.design.CompanionSpace
import app.hermes.companion.design.CompanionType
import app.hermes.companion.design.IdentityAvatar
import app.hermes.companion.design.MaterialSymbol

/** Everything the full-screen call shows. Plain data, so renders and tests drive the same screen as the app. */
data class IncomingCallUi(
    val profile: String,
    val agent: String,
    val reason: String,
    val secondsLeft: Int,
    /** Where call audio will play: "Speaker", "Phone", "Galaxy Buds2". */
    val routeLabel: String,
    val routeSymbol: String,
    val test: Boolean = false,
    /** The microphone isn't allowed yet, so Answer can't start the call. */
    val needsMicrophone: Boolean = false,
    /** Answer was tapped and the call is being set up. */
    val connecting: Boolean = false,
    /** The call is over (expired, answered elsewhere, cancelled): shown instead of the buttons. */
    val endedMessage: String? = null,
    /** The phone is locked: say only that a call is coming. Who is calling and why wait until the user unlocks. */
    val concealed: Boolean = false,
)

/**
 * The incoming call. Studio design: warm stone page, ink Answer, a quiet Decline, the agent's avatar tint, the reason as
 * plain text. It owns no inset: the activity draws edge to edge and this takes the system bars once. The text area scrolls
 * and the two actions stay pinned at the bottom, so large text never pushes Answer off the screen.
 */
@Composable
fun IncomingCallScreen(
    ui: IncomingCallUi,
    onAnswer: () -> Unit,
    onDecline: () -> Unit,
    onAllowMicrophone: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val inset = CompanionSpace.pageInset(LocalConfiguration.current.screenWidthDp.dp)
    Column(modifier.fillMaxSize().background(CompanionColor.Void).safeDrawingPadding().testTag("call.screen")) {
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = inset, vertical = CompanionSpace.Xl),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
        ) {
            Text(if (ui.test && !ui.concealed) "Test call" else "Incoming call", style = CompanionType.Label, color = CompanionColor.TextDim,
                modifier = Modifier.semantics { heading() }.testTag("call.kicker"))
            val shownAgent = if (ui.concealed) "Hermes" else ui.agent
            Box(Modifier.padding(top = CompanionSpace.Xl)) { IdentityAvatar(if (ui.concealed) "hermes" else ui.profile.ifBlank { ui.agent }, shownAgent, size = 96.dp) }
            Text(shownAgent, style = CompanionType.Title, textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = CompanionSpace.Lg).testTag("call.agent"))
            Text(when { ui.concealed -> "Unlock to see who is calling"; ui.test -> "is calling to show you this screen"; else -> "is calling you" },
                style = CompanionType.Secondary, textAlign = TextAlign.Center, modifier = Modifier.padding(top = CompanionSpace.Xs).testTag("call.subtitle"))
            if (ui.reason.isNotBlank() && !ui.test && !ui.concealed) Text(ui.reason, style = CompanionType.Body, textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = CompanionSpace.Xl).fillMaxWidth()
                    .background(CompanionColor.VoidSurface, RoundedCornerShape(CompanionSpace.RadiusCard)).padding(CompanionSpace.Lg)
                    .testTag("call.reason"))
            if (ui.endedMessage == null) {
                Row(Modifier.padding(top = CompanionSpace.Xl).heightIn(min = CompanionSpace.Touch)
                    .background(CompanionColor.VoidSurface, RoundedCornerShape(CompanionSpace.RadiusPill))
                    .padding(horizontal = CompanionSpace.Lg).semantics(mergeDescendants = true) { contentDescription = "Audio plays on ${ui.routeLabel}" }
                    .testTag("call.route"), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Sm)) {
                    MaterialSymbol(ui.routeSymbol, CompanionColor.Text)
                    Text(ui.routeLabel, style = CompanionType.Label)
                }
                Text(if (ui.connecting) "Connecting…" else "Rings for ${ui.secondsLeft} s", style = CompanionType.Caption,
                    modifier = Modifier.padding(top = CompanionSpace.Md).semantics { liveRegion = LiveRegionMode.Polite }.testTag("call.countdown"))
            }
            val message = ui.endedMessage ?: if (ui.needsMicrophone) "Allow microphone access so you can talk when you answer." else null
            if (message != null) Text(message, style = CompanionType.Body, textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = CompanionSpace.Xl).semantics { liveRegion = LiveRegionMode.Polite }.testTag("call.message"))
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = inset).padding(bottom = CompanionSpace.Xl), horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Md)) {
            when {
                ui.endedMessage != null -> ActionButton("Close", onClose, Modifier.weight(1f).testTag("call.close"), ActionKind.PRIMARY)
                else -> {
                    ActionButton("Decline", onDecline, Modifier.weight(1f).testTag("call.decline"), ActionKind.DANGER, enabled = !ui.connecting)
                    if (ui.needsMicrophone) ActionButton("Allow microphone", onAllowMicrophone, Modifier.weight(1f).testTag("call.allow_mic"), ActionKind.PRIMARY)
                    else ActionButton("Answer", onAnswer, Modifier.weight(1f).testTag("call.answer"), ActionKind.PRIMARY, busy = ui.connecting, busyLabel = "Answering")
                }
            }
        }
    }
}
