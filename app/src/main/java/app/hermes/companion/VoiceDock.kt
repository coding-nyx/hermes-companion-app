package app.hermes.companion

import androidx.activity.compose.BackHandler
import app.hermes.companion.voice.OFFLINE_REPLY_NOTICE
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.companion.design.*

internal enum class VoiceControlGlyph { WAVE, MIC, MUTED, END, SPEAKER, AUTO }

@Composable
internal fun VoiceControlIcon(glyph: VoiceControlGlyph, color: Color, modifier: Modifier = Modifier) {
    if (LocalCompanionTokens.current.brandSignature != BrandSignature.SIGNAL) {
        MaterialSymbol(when (glyph) {
            VoiceControlGlyph.WAVE -> "graphic_eq"
            VoiceControlGlyph.MIC -> "mic"
            VoiceControlGlyph.MUTED -> "mic_off"
            VoiceControlGlyph.END -> "call_end"
            VoiceControlGlyph.SPEAKER -> "volume_up"
            VoiceControlGlyph.AUTO -> "volume_off"
        }, color, modifier, filled = glyph == VoiceControlGlyph.MIC)
        return
    }
    Canvas(modifier.size(24.dp)) {
        val u = size.minDimension / 24f
        fun line(x: Float, y: Float, x2: Float, y2: Float) = drawLine(color, Offset(x*u,y*u), Offset(x2*u,y2*u), 1.8f*u, StrokeCap.Round)
        val stroke = Stroke(1.8f*u, cap = StrokeCap.Round)
        when (glyph) {
            VoiceControlGlyph.WAVE -> listOf(4f to 5f, 8f to 9f, 12f to 13f, 16f to 8f, 20f to 4f).forEach { (x,h) -> line(x,12f-h/2,x,12f+h/2) }
            VoiceControlGlyph.MIC, VoiceControlGlyph.MUTED -> {
                drawRoundRect(color, Offset(9*u,2*u), Size(6*u,12*u), androidx.compose.ui.geometry.CornerRadius(3*u), style = stroke)
                drawArc(color, 0f, 180f, false, Offset(6*u,6*u), Size(12*u,12*u), style = stroke)
                line(12f,18f,12f,22f); line(9f,22f,15f,22f)
                if (glyph == VoiceControlGlyph.MUTED) line(3f,3f,21f,21f)
            }
            VoiceControlGlyph.END -> { line(5f,5f,19f,19f); line(19f,5f,5f,19f) }
            VoiceControlGlyph.SPEAKER -> {
                val path = androidx.compose.ui.graphics.Path().apply { moveTo(3*u,9*u); lineTo(7*u,9*u); lineTo(12*u,4*u); lineTo(12*u,20*u); lineTo(7*u,15*u); lineTo(3*u,15*u); close() }
                drawPath(path,color,style=stroke); drawArc(color,-60f,120f,false,Offset(10*u,3*u),Size(12*u,18*u),style=stroke)
            }
            VoiceControlGlyph.AUTO -> { drawArc(color,180f,180f,false,Offset(4*u,3*u),Size(16*u,18*u),style=stroke); line(4f,12f,4f,20f); line(20f,12f,20f,20f) }
        }
    }
}

internal fun voiceStageLabel(state: CompanionState): String = if (state.isVoiceStreamActive && state.voiceCallPhase == app.hermes.companion.model.NativeCallPhase.CONNECTING) "Connecting voice…" else if (state.approval != null) "Approval needed" else when (state.voiceStreamState) {
    VoiceStreamState.IDLE -> "Voice ended"
    VoiceStreamState.LISTENING -> if (!state.voiceMicrophoneReady) "Preparing microphone…" else if (state.voiceHearing) "Hearing you…" else "Listening"
    VoiceStreamState.TRANSCRIBING -> "Understanding…"
    VoiceStreamState.THINKING -> "Waiting for Hermes"
    VoiceStreamState.SPEAKING -> "Speaking"
    VoiceStreamState.MUTED -> "Microphone muted"
}.let { if (state.voiceMicrophoneMuted && state.voiceStreamState != VoiceStreamState.MUTED) "$it · Mic muted" else it }

/** A failed turn is shown where the caller is already looking, until they speak again. */
internal fun voiceDockNotice(state: CompanionState): String? =
    state.voiceTurnNotice.takeIf { it.isNotBlank() && !state.voiceHearing &&
        (state.voiceStreamState == VoiceStreamState.LISTENING ||
            (it == OFFLINE_REPLY_NOTICE && state.voiceStreamState == VoiceStreamState.SPEAKING)) }

internal fun voiceEmptyTranscriptPrompt(state: CompanionState): String = when {
    state.voiceMicrophoneMuted -> "Your mic is muted."
    state.voiceStreamState == VoiceStreamState.LISTENING && !state.voiceMicrophoneReady -> "Getting the mic ready…"
    else -> "Speak when you are ready."
}

@Composable
internal fun VoiceDock(state: CompanionState, onOpen: () -> Unit, onMute: () -> Unit, onStop: () -> Unit, compact: Boolean = false) {
    val shape = LocalCompanionTokens.current.shapes.shape(LocalCompanionTokens.current.shapes.medium)
    val notice = voiceDockNotice(state)
    val stageColor = when {
        state.approval != null || (notice != null && notice != OFFLINE_REPLY_NOTICE) -> CompanionColor.Warn
        state.voiceMicrophoneMuted -> CompanionColor.TextDim
        else -> CompanionColor.Signal
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = if (compact) 0.dp else 6.dp)
        .clip(shape).background(CompanionColor.VoidElevated).border(1.dp, CompanionColor.LineStrong, shape)
        .padding(start = 12.dp, end = 4.dp).testTag("voice.stage"), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).heightIn(min = if (compact) 48.dp else 64.dp)
            .clickable(role = Role.Button, onClick = onOpen).testTag("voice.stage.open")
            .semantics(mergeDescendants = true) {
                contentDescription = "Open voice controls for ${state.voiceSessionTitle.ifBlank { state.openSession?.title ?: "this conversation" }}, ${voiceStageLabel(state)}"
                liveRegion = LiveRegionMode.Polite
            }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            VoiceControlIcon(if (state.voiceMicrophoneMuted) VoiceControlGlyph.MUTED else VoiceControlGlyph.WAVE, stageColor)
            Column(Modifier.weight(1f).padding(vertical = if (compact) 0.dp else 6.dp)) {
                if (!compact) Text(state.voiceSessionTitle.ifBlank { state.openSession?.title ?: "Voice conversation" },
                    style = CompanionType.Label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(notice ?: voiceStageLabel(state).replace("Preparing microphone…", "Preparing mic…")
                    .replace("Microphone muted", "Mic muted"), color = stageColor, style = CompanionType.Label,
                    maxLines = if (compact && notice == null) 1 else 2, overflow = TextOverflow.Ellipsis)
            }
        }
        IconButton(onClick = onMute, modifier = Modifier.size(48.dp).testTag("voice.stage.mute")
            .semantics { contentDescription = if (state.voiceMicrophoneMuted) "Resume microphone" else "Mute microphone" }) {
            VoiceControlIcon(if (state.voiceMicrophoneMuted) VoiceControlGlyph.MUTED else VoiceControlGlyph.MIC, CompanionColor.Text)
        }
        TextButton(onClick = onStop, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
            modifier = Modifier.heightIn(min = 48.dp).widthIn(min = 48.dp).testTag("voice.stage.stop")
                .semantics { contentDescription = "End voice conversation" }) {
            Text("End", style = CompanionType.Label, color = CompanionColor.Danger, maxLines = 1)
        }
    }
}

@Composable
private fun VoiceIdentity(state: CompanionState) {
    GroupSurface(padded = true) {
        PreferenceRow("Host", state.hostName.ifBlank { state.origin.orEmpty().ifBlank { "Not selected" } })
        PreferenceRow("Agent", state.activeProfile?.displayName ?: state.activeProfileId ?: "Not selected")
    }
}

/** Full-screen voice surface; callbacks retain the existing call state machine. */
@Composable
internal fun VoiceControlsSheet(state: CompanionState, onDismiss: () -> Unit, onMute: () -> Unit, onSpeaker: () -> Unit,
    onStop: () -> Unit, onConversation: () -> Unit, onInterrupt: () -> Unit = {}) {
    BackHandler(onBack = onDismiss)
    Surface(
        modifier = Modifier.fillMaxSize()
            .semantics { isTraversalGroup = true }
            .pointerInput(Unit) { awaitPointerEventScope { while (true) { awaitPointerEvent().changes.forEach { it.consume() } } } },
        color = CompanionColor.Void,
        contentColor = CompanionColor.Text,
    ) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().testTag("voice.controls")) {
            PageToolbar("Voice · ${state.voiceSessionTitle.ifBlank { state.openSession?.title ?: "Companion" }}",
                state.hostName.ifBlank { state.origin.orEmpty() }, compactTitle = true, actions = {
                    IconButton(onClick = onConversation, modifier = Modifier.testTag("voice.controls.conversation")
                        .semantics { contentDescription = "Open this conversation" }) { MaterialSymbol("chat_bubble", CompanionColor.Text) }
                    IconButton(onClick = onDismiss, modifier = Modifier.semantics { contentDescription = "Close voice controls" }) {
                        ControlIcon(ControlGlyph.CLOSE)
                    }
                })
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(CompanionSpace.Page).testTag("voice.controls.details"), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                val muted = state.voiceMicrophoneMuted
                Row(Modifier.clip(androidx.compose.foundation.shape.RoundedCornerShape(50))
                    .background(if (muted) CompanionColor.VoidSurface else CompanionColor.SignalDim)
                    .padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (muted) VoiceControlIcon(VoiceControlGlyph.MUTED, CompanionColor.TextDim)
                    else Box(Modifier.size(8.dp).background(CompanionColor.Signal, androidx.compose.foundation.shape.CircleShape))
                    Text(if (muted) "Mic muted" else voiceStageLabel(state), style = CompanionType.Label,
                        color = if (muted) CompanionColor.Text else CompanionColor.Signal,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
                if (state.voiceTranscript.isEmpty()) Text(voiceEmptyTranscriptPrompt(state), style = CompanionType.VoiceCaption)
                state.voiceTranscript.takeLast(6).forEach { caption ->
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(if (caption.role == "user") "You" else state.activeProfile?.displayName ?: "Companion", style = CompanionType.Meta)
                        Text(caption.text, style = if (caption.role == "user") CompanionType.Body else CompanionType.VoiceCaption,
                            color = if (caption.role == "user") CompanionColor.TextDim else CompanionColor.Text)
                    }
                }
                VoiceLevelMeter(state)
                Text(when {
                    state.voicePauseReason.isNotBlank() -> state.voicePauseReason
                    state.voiceTurnNotice.isNotBlank() && !state.voiceHearing -> state.voiceTurnNotice
                    state.voiceHearing -> "Keep talking. Hermes answers when you pause."
                    muted -> "Listening resumes only when you unmute."
                    state.approval != null -> "Open the conversation to review the exact pending request."
                    state.voiceStreamState == VoiceStreamState.LISTENING && !state.voiceMicrophoneReady -> "Wait until Listening appears before speaking."
                    state.voiceStreamState == VoiceStreamState.TRANSCRIBING -> if (state.speechBackend == app.hermes.companion.model.SpeechBackend.SYSTEM)
                        "Turning your speech into text. The microphone is paused." else "Turning your speech into text. Listening continues."
                    state.voiceStreamState == VoiceStreamState.SPEAKING && state.speechBackend == app.hermes.companion.model.SpeechBackend.SYSTEM -> "Android compatibility speech pauses listening during playback."
                    else -> "Speak to interrupt. Listening continues during playback."
                }, style = CompanionType.Secondary, color = if (state.voicePauseReason.isBlank() && state.voiceTurnNotice.isNotBlank() &&
                    state.voiceTurnNotice != OFFLINE_REPLY_NOTICE &&
                    !state.voiceHearing && !muted) CompanionColor.Warn else CompanionColor.TextDim,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                if (state.voiceStreamState == VoiceStreamState.SPEAKING) ActionButton("Stop speaking", onInterrupt,
                    modifier = Modifier.testTag("voice.controls.interrupt"))
                if (state.approval != null) ActionButton("Review pending approval", onConversation)
            }
            HorizontalDivider(color = CompanionColor.Line)
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp).height(IntrinsicSize.Min),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                VoiceToggle(if (state.voiceMicrophoneMuted) "Mic muted" else "Mic on",
                    if (state.voiceMicrophoneMuted) "Tap to resume" else "Tap to mute",
                    if (state.voiceMicrophoneMuted) VoiceControlGlyph.MUTED else VoiceControlGlyph.MIC,
                    !state.voiceMicrophoneMuted, onMute, Modifier.weight(1f).testTag("voice.controls.mute"))
                VoiceToggle(if (state.voiceSpeaker) "Speaker on" else "Speaker off",
                    if (state.voiceSpeaker) "Loudspeaker" else "Earpiece",
                    if (state.voiceSpeaker) VoiceControlGlyph.SPEAKER else VoiceControlGlyph.AUTO,
                    state.voiceSpeaker, onSpeaker, Modifier.weight(1f).testTag("voice.stage.speaker"))
                VoiceToggle("End voice", "Ends session", VoiceControlGlyph.END, false, onStop,
                    Modifier.weight(1f).testTag("voice.controls.stop"), danger = true)
            }
        }
    }
}

/** Live microphone level, driven by real input rather than a decorative loop. Flat while muted or not listening. */
@Composable
private fun VoiceLevelMeter(state: CompanionState) {
    val live by app.hermes.companion.voice.VoiceInputLevel.value.collectAsState()
    val listening = !state.voiceMicrophoneMuted && state.voiceMicrophoneReady &&
        state.voiceStreamState in setOf(VoiceStreamState.LISTENING, VoiceStreamState.SPEAKING, VoiceStreamState.THINKING)
    val level = if (listening) live else 0f
    val color = if (state.voiceHearing) CompanionColor.Signal else CompanionColor.TextDim
    val profile = listOf(.35f, .55f, .8f, 1f, .7f, .9f, .6f, .45f, .75f, 1f, .8f, .5f, .65f, .4f, .3f, .25f, .2f)
    Canvas(Modifier.width(140.dp).height(36.dp).testTag("voice.level")
        .semantics { contentDescription = if (state.voiceHearing) "Hearing your voice" else if (listening) "Microphone level" else "Microphone idle" }) {
        profile.forEachIndexed { i, shape ->
            val h = (3.dp.toPx() + (size.height - 3.dp.toPx()) * shape * level).coerceAtMost(size.height)
            drawLine(color, Offset(i * size.width / 18 + 2.dp.toPx(), size.height / 2 - h / 2),
                Offset(i * size.width / 18 + 2.dp.toPx(), size.height / 2 + h / 2), 3.dp.toPx(), StrokeCap.Round)
        }
    }
}

@Composable
private fun VoiceToggle(label: String, detail: String, glyph: VoiceControlGlyph, active: Boolean,
    onClick: () -> Unit, modifier: Modifier = Modifier, danger: Boolean = false) {
    val shape = LocalCompanionTokens.current.shapes.shape(LocalCompanionTokens.current.shapes.small)
    val color = if (danger) CompanionColor.OnDanger else CompanionColor.Text
    Column(modifier.fillMaxHeight().heightIn(min = 88.dp).clip(shape)
        .background(if (danger) CompanionColor.Danger else if (active) CompanionColor.VoidSurface else CompanionColor.VoidElevated)
        .border(if (active) 1.5.dp else 1.dp, if (danger) CompanionColor.Danger else if (active) CompanionColor.Text else CompanionColor.Line, shape)
        .clickable(role = if (danger) Role.Button else Role.Switch, onClick = onClick)
        .semantics { contentDescription = "$label. $detail"; if (!danger) stateDescription = if (active) "On" else "Off" }
        .padding(horizontal = 6.dp, vertical = 10.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically)) {
        VoiceControlIcon(glyph, color)
        Text(label, style = CompanionType.Label, color = color, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        Text(if (detail == "Loudspeaker") "Loud\u200Bspeaker" else detail, style = CompanionType.Meta, color = if (danger) color else CompanionColor.TextDim,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun VoiceStartSheet(state: CompanionState, onDismiss: () -> Unit, onStart: () -> Unit, onChoose: () -> Unit) {
    val unavailable = when {
        state.loading -> "Wait for the host connection to finish."
        state.activeProfileId == null -> "Select a profile before starting voice."
        state.inRoom -> "Voice is available in individual chats. Choose a chat to continue."
        state.streaming || state.submitting || state.creatingThread -> "Wait for the current reply before starting voice."
        else -> null
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = CompanionColor.VoidElevated, contentColor = CompanionColor.Text) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp).testTag("voice.start"),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            SheetHeading("Talk to Hermes", onDismiss)
            VoiceIdentity(state)
            PreferenceRow("Conversation", state.openSession?.title?.ifBlank { "Untitled conversation" } ?: "New conversation")
            if (unavailable != null) StatusStrip(unavailable, tone = CompanionColor.Warn)
            else Text("Choose the conversation before listening starts.", style = CompanionType.Body)
            ActionButton(if (state.openSession != null) "Start voice here" else "Start a new voice conversation", onStart,
                enabled = unavailable == null, kind = ActionKind.PRIMARY,
                modifier = Modifier.fillMaxWidth().testTag("voice.start.confirm"))
            ActionButton("Choose another conversation", onChoose,
                modifier = Modifier.fillMaxWidth().testTag("voice.start.choose"))
            Text("The microphone starts only after you confirm. Voice ends when the app leaves the foreground.",
                style = CompanionType.Caption)
        }
    }
}
