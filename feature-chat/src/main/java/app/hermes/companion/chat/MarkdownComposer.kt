package app.hermes.companion.chat

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.material3.IconButton
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hermes.companion.design.LocalCompanionTokens
import app.hermes.companion.design.ActionButton
import app.hermes.companion.design.CompanionColor
import app.hermes.companion.design.CompanionSpace
import app.hermes.companion.design.CompanionType
import app.hermes.companion.design.Hairline
import app.hermes.companion.domain.MarkdownWrap

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MarkdownComposer(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    onSend: () -> Unit = {},
    onOpenModelSettings: (() -> Unit)? = null,
    modelSettingsEnabled: Boolean = true,
    leadingControls: (@Composable () -> Unit)? = null,
    trailingControls: (@Composable () -> Unit)? = null,
    compactLayout: Boolean = false,
    onOpenReasoningSettings: (() -> Unit)? = onOpenModelSettings,
    onExpand: (() -> Unit)? = null,
    expanded: Boolean = false,
    tagPrefix: String = "chat",
    onEditingChange: (Boolean) -> Unit = {},
    placeholder: String = "Message…",
    editingControls: (@Composable () -> Unit)? = null,
    bottomControls: (@Composable () -> Unit)? = null,
    /** The model the next turn uses, so the chip says what it controls instead of a generic label. */
    modelLabel: String = "",
    /** The reasoning effort the next turn uses; blank keeps the generic label. */
    reasoningLabel: String = "",
) {
    var field by remember { mutableStateOf(TextFieldValue(value, TextRange(value.length))) }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(value) {
        if (value != field.text) field = TextFieldValue(value, TextRange(value.length))
    }
    fun format(transform: (MarkdownWrap.Edit) -> MarkdownWrap.Edit) {
        val out = transform(MarkdownWrap.Edit(field.text, field.selection.start, field.selection.end))
        field = TextFieldValue(out.text, TextRange(out.selectionStart, out.selectionEnd))
        onValueChange(out.text)
    }
    var focused by remember { mutableStateOf(false) }
    var formatting by remember { mutableStateOf(false) }
    var controls by remember { mutableStateOf(false) }
    var hadKeyboard by remember { mutableStateOf(false) }
    val imeVisible = WindowInsets.isImeVisible
    LaunchedEffect(imeVisible) {
        if (imeVisible && focused) hadKeyboard = true
        else if (!imeVisible && hadKeyboard && !expanded && !formatting && !controls) { hadKeyboard = false; focusManager.clearFocus() }
    }
    val markerColor = CompanionColor.TextMute
    val codeColor = CompanionColor.Text
    val monoFamily = CompanionType.Mono.fontFamily
    val markdownVisual = remember(markerColor, codeColor, monoFamily) { MarkdownVisual(markerColor, codeColor, monoFamily) }
    val editing = focused || expanded || formatting || controls
    LaunchedEffect(editing) { onEditingChange(editing) }
    val floating = !expanded
    val tokens = LocalCompanionTokens.current
    val shape = tokens.shapes.shape(if (floating) tokens.shapes.extraLarge else tokens.shapes.medium)
    val borderColor = if (focused) CompanionColor.LineStrong else CompanionColor.CardBorder
    // The composer floats: the chat background shows around it, and insets apply outside the card.
    Column(modifier.fillMaxWidth().testTag("$tagPrefix.composer")
        .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars))) {
      Column(Modifier.fillMaxWidth()
          .then(if (floating) Modifier.padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 8.dp) else Modifier)
          .clip(shape)
          .background(if (floating) CompanionColor.SurfaceElevated else CompanionColor.VoidSurface)
          .then(if (floating) Modifier.border(CompanionSpace.Hairline, borderColor, shape) else Modifier)
          .padding(start = if (floating) 4.dp else 0.dp, end = 4.dp, top = 4.dp, bottom = 4.dp)) {
        // The field keeps its slot in every state, so focus survives the switch to the editing layout.
        Row(Modifier.fillMaxWidth(), verticalAlignment = if (compactLayout || !editing) Alignment.CenterVertically else Alignment.Bottom) {
            if (compactLayout) leadingControls?.invoke()
            BasicTextField(
                value = field,
                onValueChange = { field = it; onValueChange(it.text) },
                modifier = Modifier.weight(1f)
                    .heightIn(min = if (expanded) 144.dp else 48.dp, max = if (expanded) 480.dp else if (compactLayout) 48.dp else if (editing) 144.dp else androidx.compose.ui.unit.Dp.Infinity)
                    .onFocusChanged { focused = it.isFocused }
                    .onPreviewKeyEvent { ev ->
                        val enter = ev.key == Key.Enter || ev.key == Key.NumPadEnter
                        if (enter && ev.type == KeyEventType.KeyDown && (ev.isShiftPressed || ev.isCtrlPressed)) {
                            if (field.text.isNotBlank()) onSend()
                            true
                        } else false
                    }
                    .testTag("$tagPrefix.draft"),
                textStyle = CompanionType.Composer,
                cursorBrush = SolidColor(CompanionColor.Text),
                singleLine = !editing || compactLayout,
                minLines = 1,
                maxLines = if (expanded) 30 else if (compactLayout) 1 else if (editing) 6 else 1,
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences,
                    keyboardType = KeyboardType.Text, imeAction = ImeAction.Default),
                visualTransformation = markdownVisual,
                decorationBox = { inner ->
                    Box(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), contentAlignment = if (expanded) Alignment.TopStart else Alignment.CenterStart) {
                        if (field.text.isEmpty()) Text(placeholder, style = CompanionType.Composer.copy(color = CompanionColor.TextMute), maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        inner()
                    }
                },
            )

            if (compactLayout && editing) {
                editingControls?.invoke()
                FormattingMenu(formatting, { formatting = it }, tagPrefix, ::format)
                ConversationMenu(controls, { controls = it }, tagPrefix, onOpenModelSettings, onOpenReasoningSettings, onExpand,
                    modelSettingsEnabled) { focusManager.clearFocus(); keyboard?.hide() }
            }
            // Idle: one line with dictation and send beside the field. Editing moves them below it.
            if (compactLayout || !editing && !expanded) trailingControls?.invoke()
        }
        // Formatting belongs to the active editor; the idle composer is a single line.
        if (editing && !compactLayout) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp).testTag("$tagPrefix.tools"), verticalAlignment = Alignment.CenterVertically) {
                editingControls?.invoke()
                FormattingMenu(formatting, { formatting = it }, tagPrefix, ::format)
                ConversationMenu(controls, { controls = it }, tagPrefix, onOpenModelSettings, onOpenReasoningSettings, onExpand,
                    modelSettingsEnabled) { focusManager.clearFocus(); keyboard?.hide() }
            }
            FlowRow(Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                leadingControls?.invoke()
                if (onOpenModelSettings != null) ComposerSettingsChip(modelLabel.ifBlank { "Model" }, {
                    focusManager.clearFocus(); keyboard?.hide(); onOpenModelSettings()
                }, enabled = modelSettingsEnabled, modifier = Modifier.testTag("$tagPrefix.model.chip"))
                if (onOpenReasoningSettings != null) ComposerSettingsChip(reasoningLabel.ifBlank { "Reasoning" }, {
                    focusManager.clearFocus(); keyboard?.hide(); onOpenReasoningSettings()
                }, enabled = modelSettingsEnabled, modifier = Modifier.testTag("$tagPrefix.reasoning.chip"))
                // Dictation and send stay together at the trailing edge, even when large text wraps the row.
                Row(Modifier.weight(1f), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                    trailingControls?.invoke()
                }
            }
        }
      }
      // Below the card, never inside it: a dock is its own surface.
      bottomControls?.invoke()
    }
}

@Composable
private fun FormattingMenu(open: Boolean, onOpen: (Boolean) -> Unit, tagPrefix: String,
    format: ((MarkdownWrap.Edit) -> MarkdownWrap.Edit) -> Unit) {
    Box {
        IconButton(onClick = { onOpen(true) }, modifier = Modifier.size(48.dp).testTag("$tagPrefix.format")
            .semantics { contentDescription = "Text formatting" }) {
            ComposerActionIcon(ComposerIcon.CODE, CompanionColor.TextDim)
        }
        DropdownMenu(open, { onOpen(false) }, containerColor = CompanionColor.VoidElevated) {
            listOf("Bold" to "bold", "Italic" to "italic", "Inline code" to "code", "Bullet list" to "list").forEach { (label, key) ->
                DropdownMenuItem(text = { Text(label) }, modifier = Modifier.testTag("$tagPrefix.fmt.$key"), onClick = {
                    onOpen(false)
                    format(when (key) { "bold" -> MarkdownWrap::bold; "italic" -> MarkdownWrap::italic; "code" -> MarkdownWrap::code; else -> MarkdownWrap::bullet })
                })
            }
        }
    }
}

@Composable
private fun ConversationMenu(open: Boolean, onOpen: (Boolean) -> Unit, tagPrefix: String,
    onOpenModelSettings: (() -> Unit)?, onOpenReasoningSettings: (() -> Unit)?, onExpand: (() -> Unit)?,
    modelSettingsEnabled: Boolean, dismissKeyboard: () -> Unit) {
    if (onOpenModelSettings == null && onExpand == null) return
    Box {
        IconButton(onClick = { onOpen(true) }, modifier = Modifier.size(48.dp).testTag("$tagPrefix.controls")
            .semantics { contentDescription = "Conversation controls" }) {
            ComposerActionIcon(ComposerIcon.SETTINGS, CompanionColor.TextDim)
        }
        DropdownMenu(open, { onOpen(false) }, containerColor = CompanionColor.VoidElevated) {
            if (onOpenModelSettings != null) DropdownMenuItem(text = { Text("Model") },
                enabled = modelSettingsEnabled, modifier = Modifier.testTag("$tagPrefix.model.settings"), onClick = {
                    onOpen(false); dismissKeyboard(); onOpenModelSettings()
                })
            if (onOpenReasoningSettings != null) DropdownMenuItem(text = { Text("Reasoning") },
                enabled = modelSettingsEnabled, modifier = Modifier.testTag("$tagPrefix.reasoning.settings"), onClick = {
                    onOpen(false); dismissKeyboard(); onOpenReasoningSettings()
                })
            if (onExpand != null) DropdownMenuItem(text = { Text("Expand draft") },
                modifier = Modifier.testTag("$tagPrefix.expand"), onClick = {
                    onOpen(false); dismissKeyboard(); onExpand()
                })
        }
    }
}

/** A tonal 32 dp pill inside a complete 48 dp target; the label is the current value. */
@Composable
private fun ComposerSettingsChip(label: String, onClick: () -> Unit, enabled: Boolean, modifier: Modifier = Modifier) {
    val shape = LocalCompanionTokens.current.shapes.shape(LocalCompanionTokens.current.shapes.pill)
    Box(modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick), contentAlignment = Alignment.Center) {
        Row(Modifier.widthIn(max = 148.dp).clip(shape).background(CompanionColor.VoidSurface).heightIn(min = 32.dp)
            .padding(start = CompanionSpace.Md, end = CompanionSpace.Xs), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(label, style = CompanionType.Meta.copy(fontWeight = FontWeight.Medium),
                color = if (enabled) CompanionColor.Text else CompanionColor.TextMute, maxLines = 1, softWrap = false,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            app.hermes.companion.design.StudioSymbol("expand_more", if (enabled) CompanionColor.TextDim else CompanionColor.TextMute,
                size = 16.dp)
        }
    }
}

private class MarkdownVisual(private val markerColor: Color, private val codeColor: Color, private val monoFamily: FontFamily?) : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        return TransformedText(annotateMarkdown(text.text, markerColor, codeColor, monoFamily), OffsetMapping.Identity)
    }
}

internal fun annotateMarkdown(text: String, markerColor: Color, codeColor: Color, monoFamily: FontFamily? = FontFamily.Monospace): AnnotatedString {
    val builder = AnnotatedString.Builder(text)
    val occupied = BooleanArray(text.length)
    fun take(regex: Regex, inner: SpanStyle, marker: Int) {
        regex.findAll(text).forEach { match ->
            val range = match.range
            if (range.any { occupied.getOrElse(it) { true } }) return@forEach
            range.forEach { occupied[it] = true }
            val innerStart = range.first + marker
            val innerEnd = range.last + 1 - marker
            if (innerStart < innerEnd) builder.addStyle(inner, innerStart, innerEnd)
            builder.addStyle(SpanStyle(color = markerColor), range.first, innerStart)
            builder.addStyle(SpanStyle(color = markerColor), innerEnd, range.last + 1)
        }
    }
    take(Regex("`([^`]+)`"), SpanStyle(fontFamily = monoFamily, color = codeColor), 1)
    take(Regex("""\*\*(.+?)\*\*"""), SpanStyle(fontWeight = FontWeight.Bold), 2)
    take(
        Regex("""(?<!\*)\*(?!\*)(.+?)(?<!\*)\*(?!\*)"""),
        SpanStyle(fontStyle = FontStyle.Italic),
        1,
    )
    return builder.toAnnotatedString()
}
