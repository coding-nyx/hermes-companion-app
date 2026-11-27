package app.hermes.companion.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.hermes.companion.design.CompanionColor
import app.hermes.companion.design.CompanionSpace
import app.hermes.companion.design.GroupedSection
import app.hermes.companion.design.PreferenceRow
import app.hermes.companion.design.StatusStrip
import app.hermes.companion.voice.stt.SpeechModelSize
import app.hermes.companion.voice.stt.SpeechModelStatus

/** Download, progress and removal of the speech model that understands you on this phone. */
@Composable
internal fun SpeechModelSection(
    status: SpeechModelStatus,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onRemove: () -> Unit,
) {
    GroupedSection("Speech on this phone") {
        when (status) {
            SpeechModelStatus.NotInstalled -> PreferenceRow("Download speech model",
                "$SpeechModelSize. Use Wi-Fi if you can. You only do this once.",
                onClick = onDownload, modifier = Modifier.testTag("settings.speech.model.download"))
            is SpeechModelStatus.Downloading -> {
                PreferenceRow("Downloading speech model", "${status.percent}% of $SpeechModelSize", modifier = Modifier.testTag("settings.speech.model.progress"))
                SpeechModelProgress(status)
                PreferenceRow("Cancel download", "It resumes where it stopped if you download again.",
                    onClick = onCancel, modifier = Modifier.testTag("settings.speech.model.cancel"))
            }
            SpeechModelStatus.Ready -> {
                PreferenceRow("Speech model downloaded", "Used when you talk to Hermes. Nothing you say leaves your phone.",
                    modifier = Modifier.testTag("settings.speech.model.ready"))
                PreferenceRow("Remove speech model", "Frees about $SpeechModelSize. You'd download it again to use this phone for speech.",
                    onClick = onRemove, modifier = Modifier.testTag("settings.speech.model.remove"))
            }
            is SpeechModelStatus.Failed -> {
                StatusStrip(status.message, tone = CompanionColor.Warn, modifier = Modifier.padding(horizontal = CompanionSpace.Page).testTag("settings.speech.model.failed"))
                PreferenceRow("Try again", "Download the speech model, $SpeechModelSize.",
                    onClick = onDownload, modifier = Modifier.testTag("settings.speech.model.download"))
            }
        }
    }
}

/** A thin determinate bar in ink, not the accent: the accent is for send, voice and selection. */
@Composable
internal fun SpeechModelProgress(status: SpeechModelStatus.Downloading, modifier: Modifier = Modifier) {
    LinearProgressIndicator(
        progress = { status.percent / 100f },
        color = CompanionColor.Text,
        trackColor = CompanionColor.Line,
        modifier = modifier.fillMaxWidth().padding(horizontal = CompanionSpace.Page, vertical = 8.dp)
            .semantics { contentDescription = "Downloading speech model" }
            .testTag("speech.model.bar"),
    )
}
