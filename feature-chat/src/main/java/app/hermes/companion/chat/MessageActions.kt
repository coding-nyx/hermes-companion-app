package app.hermes.companion.chat

import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import app.hermes.companion.design.CompanionColor
import app.hermes.companion.design.CompanionSpace
import app.hermes.companion.design.CompanionType
import app.hermes.companion.design.SheetHeading
import app.hermes.companion.model.ChatMessage
import app.hermes.companion.model.MessageRole

/**
 * Long-press on a message body opens its actions. Taps still reach links, code copy and media
 * inside the body; TalkBack reaches the same sheet through the long-click action.
 */
internal fun Modifier.messageActions(message: ChatMessage, onActions: (ChatMessage) -> Unit): Modifier = composed {
    val haptics = LocalHapticFeedback.current
    val current by rememberUpdatedState(message)
    val open by rememberUpdatedState(onActions)
    this
        .pointerInput(Unit) {
            detectTapGestures(onLongPress = {
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                open(current)
            })
        }
        .semantics { onLongClick(label = "Message actions") { open(current); true } }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MessageActionsSheet(
    message: ChatMessage,
    onDismiss: () -> Unit,
    onSelectText: () -> Unit,
    onEdit: (() -> Unit)?,
    onRegenerate: (() -> Unit)?,
    /** Finished replies only; null hides the row. [readingAloud] turns it into Stop. */
    onReadAloud: (() -> Unit)? = null,
    readingAloud: Boolean = false,
) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val hasText = message.text.isNotBlank()
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = CompanionColor.Void,
        contentColor = CompanionColor.Text,
    ) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = CompanionSpace.Md).testTag("chat.actions")) {
            SheetHeading(if (message.role == MessageRole.USER) "Your message" else "Answer", onDismiss,
                modifier = Modifier.padding(horizontal = CompanionSpace.Page), closeModifier = Modifier.testTag("chat.actions.close"))
            if (hasText) {
                MessageActionRow("Copy", "chat.actions.copy") {
                    clipboard.setText(AnnotatedString(message.text))
                    onDismiss()
                }
                MessageActionRow("Select text", "chat.actions.select", onSelectText)
                MessageActionRow("Share", "chat.actions.share") {
                    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, message.text)
                    val chooser = Intent.createChooser(send, null)
                    if (context !is android.app.Activity) chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { context.startActivity(chooser) }
                    onDismiss()
                }
            }
            onReadAloud?.let {
                MessageActionRow(if (readingAloud) "Stop reading aloud" else "Read aloud", "chat.actions.read") { it(); onDismiss() }
            }
            onEdit?.let { MessageActionRow("Edit and resend", "chat.actions.edit", it) }
            onRegenerate?.let { MessageActionRow("Regenerate", "chat.actions.regenerate", it) }
        }
    }
}

@Composable
private fun MessageActionRow(label: String, tag: String, onClick: () -> Unit) {
    Text(
        label,
        style = CompanionType.Body,
        color = CompanionColor.Text,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = CompanionSpace.Page, vertical = 16.dp)
            .testTag(tag),
    )
    HorizontalDivider(color = CompanionColor.Line, modifier = Modifier.padding(horizontal = CompanionSpace.Page))
}

/** Plain text inside a selection container, so part of an answer can be copied. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SelectTextSheet(text: String, onDismiss: () -> Unit) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = CompanionColor.Void,
        contentColor = CompanionColor.Text,
    ) {
        Column(
            Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = CompanionSpace.Page)
                .padding(bottom = CompanionSpace.Lg).testTag("chat.select"),
            verticalArrangement = Arrangement.spacedBy(CompanionSpace.Sm),
        ) {
            SheetHeading("Select text", onDismiss, closeModifier = Modifier.testTag("chat.select.close"))
            Text("Press and hold to select part of the message.", style = CompanionType.Caption)
            SelectionContainer(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState())) {
                Text(text, style = CompanionType.Body, color = CompanionColor.Text, modifier = Modifier.testTag("chat.select.text"))
            }
        }
    }
}
