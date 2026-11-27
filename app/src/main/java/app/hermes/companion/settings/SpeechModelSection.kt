package app.hermes.companion.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.hermes.companion.design.ActionButton
import app.hermes.companion.design.ActionKind
import app.hermes.companion.design.CompanionColor
import app.hermes.companion.design.CompanionSpace
import app.hermes.companion.design.CompanionType
import app.hermes.companion.design.GroupedSection
import app.hermes.companion.design.PreferenceRow
import app.hermes.companion.design.StatusStrip
import app.hermes.companion.voice.stt.SpeechModelSize
import app.hermes.companion.voice.stt.SpeechModelStatus

/** Download, progress and removal of the speech model that understands you on this phone. */
@Composable
internal fun SpeechModelSection(status: SpeechModelStatus, actions: SpeechModelActions, inUse: Boolean = true) {
    GroupedSection("Speech on this phone") {
        when (status) {
            SpeechModelStatus.NotInstalled -> PreferenceRow("Download speech model",
                "$SpeechModelSize. Use Wi-Fi if you can. You only do this once.",
                onClick = actions.download, modifier = Modifier.testTag("settings.speech.model.download"))
            SpeechModelStatus.ConfirmMobileData -> MobileDataConfirm(actions, "settings.speech.model")
            is SpeechModelStatus.Downloading -> {
                PreferenceRow("Downloading speech model", "${status.percent}% of $SpeechModelSize", modifier = Modifier.testTag("settings.speech.model.progress"))
                SpeechModelProgress(status)
                PreferenceRow("Cancel download", "It resumes where it stopped if you download again.",
                    onClick = actions.cancel, modifier = Modifier.testTag("settings.speech.model.cancel"))
            }
            SpeechModelStatus.Ready -> {
                // The privacy line is a promise about the phone choice, so it is only made while that choice is on.
                PreferenceRow("Speech model downloaded",
                    if (inUse) "Used when you talk to Hermes. Your voice stays on your phone; only the words go to Hermes."
                    else "Choose On this phone to use it.",
                    modifier = Modifier.testTag("settings.speech.model.ready"))
                PreferenceRow("Remove speech model", "Frees about $SpeechModelSize. You'd download it again to use this phone for speech.",
                    onClick = actions.remove, modifier = Modifier.testTag("settings.speech.model.remove"))
            }
            is SpeechModelStatus.Failed -> {
                StatusStrip(status.message, tone = CompanionColor.Warn, modifier = Modifier.padding(horizontal = CompanionSpace.Page).testTag("settings.speech.model.failed"))
                PreferenceRow("Try again", "Download the speech model, $SpeechModelSize.",
                    onClick = actions.download, modifier = Modifier.testTag("settings.speech.model.download"))
            }
        }
    }
}

/** "You're on mobile data": nothing downloads until the person says so. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MobileDataConfirm(actions: SpeechModelActions, tag: String, modifier: Modifier = Modifier,
    /** The Settings list indents its content; a sheet or dialog that already has its own margin passes zero. */
    inset: Dp = CompanionSpace.Page) {
    Column(modifier.fillMaxWidth().padding(horizontal = inset, vertical = 8.dp).testTag("$tag.mobile"),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("You're on mobile data. Download $SpeechModelSize anyway?", style = CompanionType.Body)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ActionButton("Download", actions.confirmMobileData, kind = ActionKind.PRIMARY, modifier = Modifier.testTag("$tag.mobile.download"))
            ActionButton("Wait for Wi-Fi", actions.waitForWifi, modifier = Modifier.testTag("$tag.mobile.wait"))
        }
    }
}

/**
 * A thin determinate bar in ink, not the accent: the accent is for send, voice and selection.
 * TalkBack hears the percentage every ten percent, not on every byte.
 */
@Composable
internal fun SpeechModelProgress(status: SpeechModelStatus.Downloading, modifier: Modifier = Modifier, inset: Dp = CompanionSpace.Page) {
    val spoken = status.percent / 10 * 10
    LinearProgressIndicator(
        progress = { status.percent / 100f },
        color = CompanionColor.Text,
        trackColor = CompanionColor.Line,
        modifier = modifier.fillMaxWidth().padding(horizontal = inset, vertical = 8.dp)
            .testTag("speech.model.bar")
            // The state text only changes at each tenth, and a polite live region announces each change.
            .clearAndSetSemantics {
                contentDescription = "Downloading speech model"
                stateDescription = "$spoken percent"
                liveRegion = LiveRegionMode.Polite
            },
    )
}

/**
 * Everything someone needs when the speech model is missing: why, the size, the privacy line, and the action for
 * wherever the download has got to. Used by the voice start sheet and by the dialog that dictation raises.
 * [tag] prefixes the test tags so each place keeps its own.
 */
@Composable
internal fun SpeechModelNeeded(status: SpeechModelStatus, actions: SpeechModelActions, tag: String) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.testTag("$tag.model")) {
        Text("Hermes needs a speech model on this phone to understand you. It's $SpeechModelSize, so use Wi-Fi if you can. " +
            "You only do this once. Your voice stays on your phone; only the words go to Hermes.", style = CompanionType.Body)
        when (status) {
            SpeechModelStatus.ConfirmMobileData -> MobileDataConfirm(actions, tag, inset = 0.dp)
            is SpeechModelStatus.Downloading -> {
                Text("Downloading speech model… ${status.percent}%", style = CompanionType.Secondary)
                SpeechModelProgress(status, inset = 0.dp)
                ActionButton("Cancel download", actions.cancel, modifier = Modifier.fillMaxWidth().testTag("$tag.model.cancel"))
            }
            else -> {
                if (status is SpeechModelStatus.Failed) StatusStrip(status.message, tone = CompanionColor.Warn)
                ActionButton("Download speech model", actions.download, kind = ActionKind.PRIMARY,
                    modifier = Modifier.fillMaxWidth().testTag("$tag.download"))
            }
        }
    }
}

/** Raised by dictation and by voice starts that cannot go ahead without the model. Closes itself once it is downloaded. */
@Composable
internal fun SpeechModelDialog(status: SpeechModelStatus, actions: SpeechModelActions, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = CompanionColor.VoidElevated,
        title = { Text("Download the speech model?") },
        text = { SpeechModelNeeded(status, actions, "speech.prompt") },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss, modifier = Modifier.testTag("speech.prompt.dismiss")) {
            Text(if (status is SpeechModelStatus.Downloading) "Hide" else "Not now") } },
        modifier = Modifier.testTag("speech.prompt"),
    )
}
