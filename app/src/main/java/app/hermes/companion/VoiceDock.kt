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
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import kotlinx.coroutines.flow.collectLatest
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.companion.settings.SpeechModelActions
import app.hermes.companion.settings.SpeechModelNeeded
import app.hermes.companion.voice.stt.SpeechSupport
import app.hermes.companion.voice.stt.SpeechModelStatus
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

/** Notices that report progress or a fallback, not a problem: shown plainly, never in the warning colour. */
internal fun isProgressNotice(text: String) = text == OFFLINE_REPLY_NOTICE || text == SpeechSupport.GETTING_READY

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
internal fun VoiceDock(state: CompanionState, onOpen: () -> Unit, onMute: () -> Unit, onStop: () -> Unit, compact: Boolean = false,
    routes: AudioRouteActions = AudioRouteActions.None) {
    var choosingRoute by remember { mutableStateOf(false) }
    RouteNoticeEffect(state.voiceRoutes, routes)
    val routeNote = routeStatusText(state.voiceRoutes)
    val shape = LocalCompanionTokens.current.shapes.shape(LocalCompanionTokens.current.shapes.medium)
    val notice = voiceDockNotice(state)
    val stageColor = when {
        state.approval != null || (notice != null && !isProgressNotice(notice)) -> CompanionColor.Warn
        else -> CompanionColor.TextDim
    }
    // At large text a notice needs the dock's whole width: beside three controls on a 360 dp screen it breaks words,
    // so the controls drop to their own row under it.
    val stacked = notice != null && LocalDensity.current.fontScale >= 1.5f
    val frame = Modifier.fillMaxWidth().padding(horizontal = CompanionSpace.Page, vertical = if (compact) 0.dp else CompanionSpace.Xs)
        .clip(shape).background(CompanionColor.SurfaceElevated).border(CompanionSpace.Hairline, CompanionColor.Signal.copy(alpha = 0.4f), shape)
        .padding(start = CompanionSpace.Md, end = CompanionSpace.Xs).testTag("voice.stage")
    val openArea: @Composable (Modifier) -> Unit = { width ->
        Row(width.heightIn(min = if (compact) 48.dp else 64.dp)
            .clickable(role = Role.Button, onClick = onOpen).testTag("voice.stage.open")
            .semantics(mergeDescendants = true) {
                contentDescription = "Open voice controls for ${state.voiceSessionTitle.ifBlank { state.openSession?.title ?: "this conversation" }}, ${voiceStageLabel(state)}" +
                    (routeNote?.let { ". $it" } ?: "") + (notice?.let { ". $it" } ?: "")
                liveRegion = LiveRegionMode.Polite
            }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Md)) {
            VoiceOrb(voiceOrbStage(state), 28.dp)
            Column(Modifier.weight(1f).padding(vertical = if (compact && notice == null) 0.dp else CompanionSpace.Sm)) {
                if (!compact) Text(state.voiceSessionTitle.ifBlank { state.openSession?.title ?: "Voice conversation" },
                    style = CompanionType.Label, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                Text(notice ?: routeNote ?: voiceStageLabel(state).replace("Preparing microphone…", "Preparing mic…")
                    .replace("Microphone muted", "Mic muted"), color = stageColor, style = CompanionType.Meta,
                    // Notices wrap so errors are readable; steady-state stages stay crisp on one line.
                    maxLines = if (notice != null) Int.MAX_VALUE else if (routeNote != null && !compact) 2 else 1,
                    softWrap = notice != null || (routeNote != null && !compact),
                    overflow = TextOverflow.Ellipsis)
            }
        }
    }
    val controls: @Composable RowScope.() -> Unit = {
        IconButton(onClick = onMute, modifier = Modifier.size(48.dp).testTag("voice.stage.mute")
            .semantics { contentDescription = if (state.voiceMicrophoneMuted) "Resume microphone" else "Mute microphone" }) {
            VoiceControlIcon(if (state.voiceMicrophoneMuted) VoiceControlGlyph.MUTED else VoiceControlGlyph.MIC, CompanionColor.Text)
        }
        IconButton(onClick = { choosingRoute = true }, modifier = Modifier.size(48.dp).testTag("voice.stage.route")
            .semantics { contentDescription = routeControlDescription(state.voiceRoutes) }) {
            MaterialSymbol(routeSymbol(state.voiceRoutes.active?.kind), CompanionColor.Text)
        }
        // Compact 48dp icon action preserves horizontal room for the voice title and status on narrow screens.
        IconButton(
            onClick = onStop,
            modifier = Modifier.size(48.dp).testTag("voice.stage.stop")
                .semantics { contentDescription = "End voice conversation" },
        ) {
            Box(
                Modifier.size(36.dp).clip(CircleShape)
                    .background(CompanionColor.Danger.copy(alpha = 0.14f))
                    .border(CompanionSpace.Hairline, CompanionColor.Danger.copy(alpha = 0.45f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                VoiceControlIcon(VoiceControlGlyph.END, CompanionColor.Danger, Modifier.size(20.dp))
            }
        }
    }
    if (stacked) Column(frame) {
        openArea(Modifier.fillMaxWidth())
        Row(Modifier.fillMaxWidth().padding(bottom = CompanionSpace.Sm), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.End, content = controls)
    } else Row(frame, verticalAlignment = Alignment.CenterVertically) {
        openArea(Modifier.weight(1f))
        controls()
    }
    if (choosingRoute) AudioRouteSheet(state.voiceRoutes, routes, onDismiss = { choosingRoute = false })
}

/** What the call is doing, as the orb shows it. */
internal enum class VoiceOrbStage { PREPARING, LISTENING, HEARING, WAITING, SPEAKING, MUTED }

internal fun voiceOrbStage(state: CompanionState): VoiceOrbStage = when {
    state.voiceMicrophoneMuted || state.voiceStreamState == VoiceStreamState.MUTED -> VoiceOrbStage.MUTED
    state.isVoiceStreamActive && state.voiceCallPhase == app.hermes.companion.model.NativeCallPhase.CONNECTING -> VoiceOrbStage.PREPARING
    state.approval != null -> VoiceOrbStage.WAITING
    else -> when (state.voiceStreamState) {
        VoiceStreamState.LISTENING -> when {
            !state.voiceMicrophoneReady -> VoiceOrbStage.PREPARING
            state.voiceHearing -> VoiceOrbStage.HEARING
            else -> VoiceOrbStage.LISTENING
        }
        VoiceStreamState.TRANSCRIBING, VoiceStreamState.THINKING -> VoiceOrbStage.WAITING
        VoiceStreamState.SPEAKING -> VoiceOrbStage.SPEAKING
        else -> VoiceOrbStage.PREPARING
    }
}

/**
 * The call's one focal point. The accent fill means "I hear you"; ink means Hermes has the turn.
 * The halo follows the real microphone level; it and the pulses stop when the system turns animation
 * off. Animated values are read in the draw layer, so the level never recomposes the screen.
 */
@Composable
internal fun VoiceOrb(stage: VoiceOrbStage, size: Dp = 160.dp, modifier: Modifier = Modifier) {
    val fill by animateColorAsState(when (stage) {
        VoiceOrbStage.HEARING -> CompanionColor.Signal
        VoiceOrbStage.WAITING, VoiceOrbStage.SPEAKING -> CompanionColor.Ink
        else -> CompanionColor.VoidSurface
    }, tween(CompanionMotion.StandardMs), label = "orbFill")
    if (size < 48.dp) {
        // Dock glyph: a filled disc with the stage's symbol, so it never reads as an empty radio button.
        val glyph = when (stage) {
            VoiceOrbStage.HEARING -> CompanionColor.OnAccent
            VoiceOrbStage.WAITING, VoiceOrbStage.SPEAKING -> CompanionColor.OnInk
            else -> CompanionColor.TextDim
        }
        Box(modifier.size(size).background(fill, CircleShape), contentAlignment = Alignment.Center) {
            MaterialSymbol(if (stage == VoiceOrbStage.MUTED) "mic_off" else "graphic_eq", glyph, size = size * 0.62f)
        }
        return
    }
    val motion = rememberSystemMotion()
    val ring = CompanionColor.LineStrong
    Box(modifier.size(size * 1.35f), contentAlignment = Alignment.Center) {
        if (motion && stage == VoiceOrbStage.HEARING) LevelHalo(size, CompanionColor.Signal.copy(alpha = .18f))
        if (motion && stage == VoiceOrbStage.SPEAKING) BreathingHalo(size, CompanionColor.Ink.copy(alpha = .10f))
        val pulse = if (motion && stage == VoiceOrbStage.WAITING) rememberOrbPulse() else null
        Box(Modifier.size(size)
            .graphicsLayer { alpha = pulse?.value ?: 1f }
            .background(fill, CircleShape)
            .then(if (stage == VoiceOrbStage.LISTENING) Modifier.border((size / 80).coerceAtLeast(1.dp), ring, CircleShape) else Modifier),
            contentAlignment = Alignment.Center) {
            if (stage == VoiceOrbStage.MUTED) MaterialSymbol("mic_off", CompanionColor.TextDim, size = size / 4)
        }
    }
}

/** Scales with the live microphone level, collected outside composition. */
@Composable
private fun LevelHalo(size: Dp, color: Color) {
    val scale = remember { Animatable(1f) }
    LaunchedEffect(Unit) {
        app.hermes.companion.voice.VoiceInputLevel.value.collectLatest { level ->
            scale.animateTo(1f + 0.35f * level.coerceIn(0f, 1f), spring(stiffness = Spring.StiffnessMediumLow))
        }
    }
    Box(Modifier.size(size).graphicsLayer { scaleX = scale.value; scaleY = scale.value }.background(color, CircleShape))
}

@Composable
private fun BreathingHalo(size: Dp, color: Color) {
    val breathe = rememberInfiniteTransition(label = "orbBreathe")
        .animateFloat(1f, 1.12f, infiniteRepeatable(tween(1600), RepeatMode.Reverse), label = "orbBreathe")
    Box(Modifier.size(size).graphicsLayer { scaleX = breathe.value; scaleY = breathe.value }.background(color, CircleShape))
}

@Composable
private fun rememberOrbPulse(): State<Float> = rememberInfiniteTransition(label = "orbPulse")
    .animateFloat(0.55f, 1f, infiniteRepeatable(tween(1200), RepeatMode.Reverse), label = "orbPulse")

/** A phone-call control: a 64 dp circle with its word under it. */
@Composable
internal fun CallControl(symbol: String, label: String, active: Boolean, onClick: () -> Unit, description: String,
    modifier: Modifier = Modifier, state: String? = null, danger: Boolean = false) {
    val fill = when {
        danger -> CompanionColor.Danger
        active -> CompanionColor.Ink
        else -> CompanionColor.VoidSurface
    }
    val content = when {
        danger -> CompanionColor.OnDanger
        active -> CompanionColor.OnInk
        else -> CompanionColor.Text
    }
    // At least 72 dp; a one-word label at large text widens the column rather than breaking mid-word.
    Column(modifier.widthIn(min = 72.dp).clip(LocalCompanionTokens.current.shapes.shape(12.dp))
        .clickable(role = if (state == null) Role.Button else Role.Switch, onClick = onClick)
        .semantics(mergeDescendants = true) { contentDescription = description; if (state != null) stateDescription = state }
        .padding(vertical = CompanionSpace.Xs), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(CompanionSpace.Sm)) {
        Box(Modifier.size(64.dp).background(fill, CircleShape), contentAlignment = Alignment.Center) {
            MaterialSymbol(symbol, content, filled = danger, size = 28.dp)
        }
        Text(label, style = CompanionType.Meta, color = CompanionColor.TextDim, maxLines = 1, softWrap = false,
            overflow = TextOverflow.Ellipsis, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
    }
}

/** Full-screen voice surface; callbacks retain the existing call state machine. */
@Composable
internal fun VoiceControlsSheet(state: CompanionState, onDismiss: () -> Unit, onMute: () -> Unit, routes: AudioRouteActions,
    onStop: () -> Unit, onConversation: () -> Unit, onInterrupt: () -> Unit = {}) {
    BackHandler(onBack = onDismiss)
    var choosingRoute by remember { mutableStateOf(false) }
    RouteNoticeEffect(state.voiceRoutes, routes)
    Surface(
        modifier = Modifier.fillMaxSize()
            .semantics { isTraversalGroup = true }
            .pointerInput(Unit) { awaitPointerEventScope { while (true) { awaitPointerEvent().changes.forEach { it.consume() } } } },
        color = CompanionColor.Void,
        contentColor = CompanionColor.Text,
    ) {
        val muted = state.voiceMicrophoneMuted
        val stage = voiceOrbStage(state)
        val bot = state.activeProfile?.displayName?.ifBlank { null } ?: state.activeProfileId ?: "Hermes Deck"
        val chat = state.voiceSessionTitle.ifBlank { state.openSession?.title.orEmpty() }
        Column(Modifier.fillMaxSize().safeDrawingPadding().testTag("voice.controls")) {
            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onDismiss, modifier = Modifier.semantics { contentDescription = "Close voice controls" }) {
                    ControlIcon(ControlGlyph.CLOSE)
                }
                Column(Modifier.weight(1f).padding(horizontal = 4.dp)) {
                    Text(bot, style = CompanionType.BarTitle, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("voice.controls.title"))
                    if (chat.isNotBlank() && !chat.equals(bot, ignoreCase = true)) Text(chat, style = CompanionType.Meta,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("voice.controls.subtitle"))
                }
                IconButton(onClick = onConversation, modifier = Modifier.testTag("voice.controls.conversation")
                    .semantics { contentDescription = "Open this conversation" }) { MaterialSymbol("chat_bubble", CompanionColor.Text) }
            }
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                // The orb sits about a third of the way down; large text scrolls rather than clips.
                val top = (maxHeight * 0.34f - 108.dp).coerceAtLeast(16.dp)
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                    .padding(start = CompanionSpace.Page, end = CompanionSpace.Page, top = top, bottom = 16.dp)
                    .testTag("voice.controls.details"), horizontalAlignment = Alignment.CenterHorizontally) {
                    // The mic keeps listening while Hermes waits or speaks, so those stages say so too.
                    VoiceOrb(stage, modifier = Modifier.testTag("voice.level").semantics {
                        contentDescription = when (stage) {
                            VoiceOrbStage.HEARING -> "Hearing your voice"
                            VoiceOrbStage.MUTED -> "Microphone muted"
                            VoiceOrbStage.PREPARING -> "Preparing microphone"
                            VoiceOrbStage.LISTENING, VoiceOrbStage.WAITING, VoiceOrbStage.SPEAKING -> "Microphone level"
                        }
                    })
                    Text(if (muted) "Mic muted" else voiceStageLabel(state), style = CompanionType.Label,
                        color = CompanionColor.TextDim, textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        modifier = Modifier.padding(top = 12.dp).semantics { liveRegion = LiveRegionMode.Polite })
                    Column(Modifier.fillMaxWidth().padding(top = CompanionSpace.Xxl), verticalArrangement = Arrangement.spacedBy(CompanionSpace.Md)) {
                        val user = state.voiceTranscript.lastOrNull { it.role == "user" }
                        val reply = state.voiceTranscript.lastOrNull { it.role != "user" }
                        if (user == null && reply == null) Text(voiceEmptyTranscriptPrompt(state), style = CompanionType.VoiceCaption,
                            color = CompanionColor.TextDim)
                        // The column scrolls, so large text shows the whole caption instead of cutting it off.
                        val roomy = LocalDensity.current.fontScale >= 1.5f
                        if (user != null) Text("You: ${user.text}", style = CompanionType.Secondary, maxLines = if (roomy) Int.MAX_VALUE else 2,
                            overflow = TextOverflow.Ellipsis)
                        if (reply != null) Text(reply.text, style = CompanionType.VoiceCaption, maxLines = if (roomy) Int.MAX_VALUE else 4,
                            overflow = TextOverflow.Ellipsis)
                    }
                    val hint = when {
                        state.voicePauseReason.isNotBlank() -> state.voicePauseReason
                        routeStatusText(state.voiceRoutes) != null -> routeStatusText(state.voiceRoutes)
                        state.voiceTurnNotice.isNotBlank() && !state.voiceHearing -> state.voiceTurnNotice
                        muted -> "Listening resumes when you unmute."
                        state.approval != null -> "Open the chat to review the request."
                        state.voiceStreamState == VoiceStreamState.TRANSCRIBING && state.speechBackend == app.hermes.companion.model.SpeechBackend.SYSTEM ->
                            "Turning your speech into text. The microphone is paused."
                        state.voiceStreamState == VoiceStreamState.SPEAKING && state.speechBackend == app.hermes.companion.model.SpeechBackend.SYSTEM ->
                            "Android compatibility speech pauses listening during playback."
                        else -> null
                    }
                    if (hint != null) Text(hint, style = CompanionType.Secondary, color = if (state.voicePauseReason.isBlank() &&
                        state.voiceTurnNotice.isNotBlank() && !isProgressNotice(state.voiceTurnNotice) &&
                        !state.voiceHearing && !muted) CompanionColor.Warn else CompanionColor.TextDim,
                        modifier = Modifier.fillMaxWidth().padding(top = 16.dp).semantics { liveRegion = LiveRegionMode.Polite })
                    if (state.approval != null) ActionButton("Review pending approval", onConversation, kind = ActionKind.PRIMARY,
                        modifier = Modifier.padding(top = 16.dp))
                    // Inside the scrolling column, so the orb stays put when a reply starts.
                    if (state.voiceStreamState == VoiceStreamState.SPEAKING) ActionButton("Stop speaking", onInterrupt,
                        kind = ActionKind.TERTIARY, modifier = Modifier.padding(top = 16.dp).testTag("voice.controls.interrupt"))
                }
            }
            Row(Modifier.fillMaxWidth().padding(start = CompanionSpace.Page, end = CompanionSpace.Page, top = CompanionSpace.Sm, bottom = CompanionSpace.Xl),
                horizontalArrangement = Arrangement.spacedBy(32.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.Top) {
                CallControl(if (muted) "mic_off" else "mic", if (muted) "Unmute" else "Mute", muted, onMute,
                    if (muted) "Resume microphone" else "Mute microphone", Modifier.testTag("voice.controls.mute"),
                    state = if (muted) "Muted" else "On")
                AudioRouteControl(state.voiceRoutes, { choosingRoute = true }, Modifier.testTag("voice.stage.speaker"))
                CallControl("call_end", "End", false, onStop, "End voice conversation", Modifier.testTag("voice.controls.stop"), danger = true)
            }
        }
        if (choosingRoute) AudioRouteOverlay(state.voiceRoutes, routes, onDismiss = { choosingRoute = false })
    }
}

@Composable
private fun VoiceIdentity(state: CompanionState) {
    GroupSurface(padded = false) {
        PreferenceRow("Host", state.hostName.ifBlank { state.origin.orEmpty().ifBlank { "Not selected" } })
        PreferenceRow("Agent", state.activeProfile?.displayName ?: state.activeProfileId ?: "Not selected")
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun VoiceStartSheet(state: CompanionState, onDismiss: () -> Unit, onStart: () -> Unit, onChoose: () -> Unit,
    speechModel: SpeechModelActions = SpeechModelActions.None) {
    val unavailable = when {
        state.loading -> "Wait for the host connection to finish."
        state.activeProfileId == null -> "Select a profile before starting voice."
        state.inRoom -> "Voice is available in individual chats. Choose a chat to continue."
        state.streaming || state.submitting || state.creatingThread -> "Wait for the current reply before starting voice."
        else -> null
    }
    val model = state.speechModel
    val needsModel = state.needsSpeechModel
    val unsupported = state.speechUnsupported
    CompanionSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(horizontal = CompanionSpace.Page).padding(bottom = CompanionSpace.Xl).testTag("voice.start"),
            verticalArrangement = Arrangement.spacedBy(CompanionSpace.Lg)) {
            SheetHeading("Talk to Hermes", onDismiss)
            VoiceIdentity(state)
            PreferenceRow("Conversation", state.openSession?.title?.ifBlank { "Untitled conversation" } ?: "New conversation")
            if (unavailable != null) StatusStrip(unavailable, tone = CompanionColor.Warn)
            else if (!needsModel && !unsupported) Text("Choose the conversation before listening starts.", style = CompanionType.Body)
            // The phone is the chosen listener but cannot run the model: say so. Nothing falls back to the host.
            if (unsupported) StatusStrip(SpeechSupport.UNSUPPORTED_HERE, tone = CompanionColor.Warn, modifier = Modifier.testTag("voice.start.unsupported"))
            // No model yet: the download replaces the start button, so a call can never begin without it.
            if (needsModel) SpeechModelNeeded(model, speechModel, "voice.start")
            else ActionButton(
                if (state.openSession != null) "Start voice here" else "Start a new voice conversation", onStart,
                enabled = unavailable == null && !unsupported, kind = ActionKind.PRIMARY,
                modifier = Modifier.fillMaxWidth().testTag("voice.start.confirm"))
            ActionButton("Choose another conversation", onChoose,
                modifier = Modifier.fillMaxWidth().testTag("voice.start.choose"))
            Text("The microphone starts only after you confirm. Voice ends when the app leaves the foreground.",
                style = CompanionType.Caption)
        }
    }
}
