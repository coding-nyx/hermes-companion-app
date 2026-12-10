package app.hermes.companion.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.IconButton
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import kotlinx.coroutines.delay
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hermes.companion.design.*
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.foundation.layout.sizeIn
import app.hermes.companion.design.CompanionColor
import app.hermes.companion.design.CompanionSpace
import app.hermes.companion.design.CompanionType
import app.hermes.companion.design.FetchPane
import app.hermes.companion.design.FetchRow
import app.hermes.companion.design.FetchSkeleton
import app.hermes.companion.design.Hairline
import app.hermes.companion.design.LiveDot
import app.hermes.companion.design.SignalCursor
import app.hermes.companion.design.WalkingEllipsis
import app.hermes.companion.model.ApprovalPrompt
import app.hermes.companion.model.ChatAttachment
import app.hermes.companion.model.ChatBlock
import app.hermes.companion.model.RoomRef
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import app.hermes.companion.design.HairlineField
import androidx.compose.ui.text.input.KeyboardType
import app.hermes.companion.model.ChatMessage
import app.hermes.companion.model.MessageRole
import app.hermes.companion.model.MessageDelivery
import app.hermes.companion.model.ProfileRef
import app.hermes.companion.model.RoomParticipant
import app.hermes.companion.domain.DraftThread
import app.hermes.companion.domain.Rooms
import app.hermes.companion.domain.RewindPolicy
import app.hermes.companion.model.ModelCatalog
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal data class SlashCmd(
    val command: String,
    val description: String,
    val onTrigger: () -> Unit,
)

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    messages: List<ChatMessage>,
    draft: String,
    streaming: Boolean,
    error: String?,
    approval: ApprovalPrompt?,
    onDraftChange: (String) -> Unit,
    onSend: () -> Unit,
    onInterrupt: () -> Unit,
    onApproval: (String) -> Unit,
    submitting: Boolean = false,
    creatingThread: Boolean = false,
    onRetryMessage: (String) -> Unit = {},
    onReadAloud: (ChatMessage) -> Unit = {},
    readAloudMessageId: String? = null,
    hasMoreOlder: Boolean = false,
    loadingOlder: Boolean = false,
    onLoadOlder: () -> Unit = {},
    rewindTargetId: String? = null,
    /** Edit an earlier operator turn (rewind). Null hides Edit, e.g. in rooms or on runtimes without it. */
    onRewind: ((ChatMessage) -> Unit)? = null,
    onCancelRewind: () -> Unit = {},
    /** Regenerate the latest answer. Null hides Regenerate. */
    onRegenerate: (() -> Unit)? = null,
    isListeningVoice: Boolean = false,
    onVoiceClick: () -> Unit = {},
    onVoiceLongClick: (() -> Unit)? = null,
    compactComposer: Boolean = false,
    loading: Boolean = false,
    historySource: String = "",
    onRetryHistory: () -> Unit = {},
    modelOverride: String = "",
    modelCatalog: ModelCatalog? = null,
    onSwitchModel: (String, String) -> Unit = { _, _ -> },
    onOpenModelPicker: () -> Unit = {},
    pendingAttachments: List<ChatAttachment> = emptyList(),
    attachOpen: Boolean = false,
    onToggleAttach: () -> Unit = {},
    onPickPhoto: () -> Unit = {},
    onPickCamera: () -> Unit = {},
    onPickVideo: () -> Unit = {},
    onPickFile: () -> Unit = {},
    onRemoveAttachment: (String) -> Unit = {},
    onOpenMedia: (ChatBlock) -> Unit = {},
    onFetchMedia: suspend (String) -> ByteArray? = { null },
    threadId: String? = null,
    /** Agent room (P21): who is in it. Non-empty switches the screen to room mode. */
    participants: List<RoomParticipant> = emptyList(),
    /** Profile taking a turn right now (room mode); labels the pending row. */
    pendingSpeaker: String? = null,
    onMention: (String) -> Unit = {},
    profiles: List<ProfileRef> = emptyList(),
    assistantName: String = "Agent",
    sendAvailable: Boolean = true,
    attachmentsAvailable: Boolean = true,
    modelsAvailable: Boolean = true,
    voiceAvailable: Boolean = true,
    readAloudAvailable: Boolean = true,
    commandsAvailable: Boolean = true,
    mentionsAvailable: Boolean = true,
    /** Room v2 (A22.10): floor state, participants, actions. Null outside a room. */
    room: RoomRef? = null,
    roomCandidates: List<Pair<String, String>> = emptyList(),
    onRoomPause: () -> Unit = {},
    onRoomContinue: (Int) -> Unit = {},
    onRoomSummarize: () -> Unit = {},
    onRoomAddParticipant: (String) -> Unit = {},
    onRoomRemoveParticipant: (String) -> Unit = {},
    onRoomRename: (String) -> Unit = {},
    onArm: () -> Unit = {},
    onDisarm: () -> Unit = {},
    modifier: Modifier = Modifier,
    nativeCommands: List<app.hermes.companion.model.NativeCommand> = emptyList(),
    approvalBusy: Boolean = false,
    onOpenReasoningPicker: (() -> Unit)? = null,
    /** Local sample fixtures may preview the composer controls without invoking host tools. */
    showComposerOptionsInRoom: Boolean = false,
    composerBottomControls: (@Composable () -> Unit)? = null,
    /** Reasoning effort for the next turn, shown on the composer chip; blank keeps the generic label. */
    reasoningLabel: String = "",
) {
    var composerActive by remember(threadId) { mutableStateOf(false) }
    var expandedDraft by rememberSaveable(threadId) { mutableStateOf(false) }
    val roomMode = participants.isNotEmpty()
    val composerOptions = !roomMode || showComposerOptionsInRoom
    val transcript = remember(messages) { messages.distinctBy { it.id } }
    var actionTarget by remember(threadId) { mutableStateOf<ChatMessage?>(null) }
    var selectTarget by remember(threadId) { mutableStateOf<ChatMessage?>(null) }
    val regenerableId = remember(transcript, streaming, roomMode, onRegenerate != null) {
        if (streaming || roomMode || onRegenerate == null) null else RewindPolicy.regenerableAnswerId(transcript)
    }
    val actionsId = remember(transcript, regenerableId) { latestReplyId(transcript, regenerableId) }
    val canEdit: (ChatMessage) -> Boolean = { message ->
        !roomMode && !streaming && onRewind != null && RewindPolicy.canTarget(message)
    }
    val listState = remember(threadId) { LazyListState() }
    val scope = rememberCoroutineScope()
    var landed by remember(threadId) { mutableStateOf(false) }
    var prevFirstId by remember(threadId) { mutableStateOf<String?>(null) }
    var prevLastId by remember(threadId) { mutableStateOf<String?>(null) }
    var prevCount by remember(threadId) { mutableStateOf(0) }
    val awayFromEnd by remember {
        derivedStateOf {
            listState.firstVisibleItemIndex
            listState.firstVisibleItemScrollOffset
            listState.canScrollForward
        }
    }
    LaunchedEffect(threadId, messages.firstOrNull()?.id, messages.lastOrNull()?.id, messages.size) {
        val firstId = messages.firstOrNull()?.id
        val lastId = messages.lastOrNull()?.id
        val count = messages.size
        val added = count - prevCount
        val prepended = prevCount > 0 && added > 0 && lastId == prevLastId && firstId != prevFirstId
        if (prepended && listState.canScrollForward) {
            val idx = listState.firstVisibleItemIndex + added
            val off = listState.firstVisibleItemScrollOffset
            listState.scrollToItem(idx, off)
        }
        prevFirstId = firstId
        prevLastId = lastId
        prevCount = count
    }
    var lastSentId by remember(threadId) { mutableStateOf<String?>(null) }
    // Tail-follow: keep the newest row in view while text streams. Only an operator drag away from
    // the end turns it off; dragging back to the bottom or tapping the LIVE/[END] pill turns it on.
    // Checking "am I exactly at the end?" per frame is not enough — a growing row is taller than
    // the remaining space by the time the check runs, so the view silently stopped following.
    var followTail by remember(threadId) { mutableStateOf(true) }
    val density = LocalDensity.current
    var latestPillHeight by remember { mutableStateOf(48.dp) }
    // Reserve the jump control even when hidden: making room only after it appears would leave
    // the last row underneath it until the operator scrolls again. Measure it for large text.
    val transcriptBottomPadding = latestPillHeight + CompanionSpace.Md * 2
    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect { interaction ->
            when (interaction) {
                is DragInteraction.Start -> followTail = false
                is DragInteraction.Stop, is DragInteraction.Cancel -> if (!listState.canScrollForward) followTail = true
            }
        }
    }
    LaunchedEffect(listState) {
        snapshotFlow { listState.canScrollForward to listState.isScrollInProgress }
            .distinctUntilChanged()
            .collect { (canScrollForward, scrolling) ->
                // A fling can reach the tail after DragInteraction.Stop has already fired.
                if (!canScrollForward && !scrolling) followTail = true
            }
    }
    LaunchedEffect(listState) {
        snapshotFlow { listState.layoutInfo.viewportSize }
            .distinctUntilChanged()
            .collect { viewport ->
                // The IME (or a growing composer) can shrink the list without changing messages.
                // Preserve the operator's tail-follow intent rather than sampling the new bounds.
                // A child job: a competing scroll cancels this one without ending the collector.
                if (viewport.height > 0 && followTail) launch { listState.scrollToEnd() }
            }
    }
    LaunchedEffect(threadId, messages.lastOrNull()?.id, messages.lastOrNull()?.text, messages.size, streaming) {
        if (messages.isEmpty()) return@LaunchedEffect
        snapshotFlow { listState.layoutInfo.totalItemsCount }.first { it > 0 }
        // A message the operator just sent always lands in view, even when the IME shrank the
        // viewport and left the list "away from end".
        val last = messages.last()
        val justSent = last.role == MessageRole.USER && last.id != lastSentId
        if (justSent) {
            lastSentId = last.id
            followTail = true
        }
        if (!landed || followTail || !listState.canScrollForward) {
            listState.scrollToEnd()
            landed = true
        }
    }
    LaunchedEffect(listState, hasMoreOlder, loadingOlder) {
        snapshotFlow { listState.firstVisibleItemIndex }
            .distinctUntilChanged()
            .collect { index ->
                if (index <= 1 && hasMoreOlder && !loadingOlder) onLoadOlder()
            }
    }
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(CompanionColor.Void)
            .testTag("chat.surface"),
    ) {
        if (roomMode && room != null) {
            RoomBar(
                room = room,
                streaming = streaming,
                profiles = profiles,
                candidates = roomCandidates,
                onMention = onMention,
                onPause = onRoomPause,
                onStop = onInterrupt,
                onContinue = onRoomContinue,
                onSummarize = onRoomSummarize,
                onAdd = onRoomAddParticipant,
                onRemove = onRoomRemoveParticipant,
                onRename = onRoomRename,
            )
        }
        if (!loading && messages.isEmpty() && error.isNullOrBlank()) {
            Box(Modifier.weight(1f).fillMaxWidth().testTag("chat.empty")) {
                EmptyState("chat_bubble", "Start a conversation",
                    if (DraftThread.isDraft(threadId)) "Write your first message to create this conversation."
                    else "Write a message below.", action = null, onAction = null)
            }
        } else if (!loading && messages.isEmpty()) {
            // Only an error reaches here; the plain empty state is handled above.
            FetchPane(
                label = "Could not load this conversation",
                hint = error.orEmpty(),
                scanning = false,
                retryLabel = "Retry",
                onRetry = onRetryHistory,
                modifier = Modifier
                    .weight(1f)
                    .testTag("chat.history.failed"),
            )
        } else {
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .testTag("chat.list"),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                top = 8.dp,
                bottom = transcriptBottomPadding,
            ),
        ) {
            if (loading) {
                item(key = "history.loading") {
                    FetchRow(
                        label = if (historySource.isBlank()) "Loading conversation" else "Loading conversation · $historySource",
                        padded = false,
                        modifier = Modifier.testTag("chat.loading"),
                    )
                }
                if (messages.isEmpty()) {
                    item(key = "history.skeleton") { FetchSkeleton(lines = 4, padded = false) }
                }
            }
            // Duplicate keys crash LazyColumn outright; a reducer race must never take the app down.
            itemsIndexed(transcript, key = { _, message -> message.id }) { index, message ->
                Column(Modifier.padding(top = transcriptGap(transcript.getOrNull(index - 1), message))) {
                    when (message.role) {
                        MessageRole.USER -> UserRow(message, { actionTarget = it }, onFetchMedia, onOpenMedia, onRetryMessage)
                        MessageRole.TOOL -> Box(Modifier.padding(horizontal = CompanionSpace.Page)) {
                            ToolRow(message, onFetchMedia, onOpenMedia)
                        }
                        MessageRole.ASSISTANT -> if (message.reasoning) ReasoningRow(message) else AssistantRow(message, onFetchMedia, onOpenMedia, participants, profiles, assistantName, onReadAloud, readAloudMessageId, readAloudAvailable,
                            onActions = { actionTarget = it }, onRegenerate = if (message.id == regenerableId) onRegenerate else null,
                            // The playing reply keeps its row too, so Stop is never lost when a newer reply lands.
                            showSpeaker = opensSpeakerRun(transcript, index), showActions = message.id == actionsId || message.id == readAloudMessageId)
                    }
                }
            }
            val last = messages.lastOrNull()
            val awaitingText = streaming && !(last?.role == MessageRole.ASSISTANT && last.streaming)
            if (awaitingText) {
                item(key = "stream.pending") {
                    val who = if (roomMode) pendingSpeaker else null
                    PendingRow(
                        label = when {
                            last?.role == MessageRole.TOOL && last.toolRunning ->
                                "running · ${last.toolName?.ifBlank { null } ?: "tool"}"
                            roomMode && who == null -> "waiting for the room"
                            else -> "thinking"
                        },
                        speaker = who,
                        railIndex = Rooms.speakerIndex(who, participants),
                        participants = participants,
                        profiles = profiles,
                        assistantName = assistantName,
                        modifier = Modifier.padding(top = transcriptGap(last, MessageRole.ASSISTANT, who)),
                    )
                }
            }
        }
        }
        // The header never carries scroll state: the list marks its own top edge once it has scrolled.
        TopScrollEdge(listState.canScrollBackward, Modifier.align(Alignment.TopCenter))
        ChatScrollTrack(
            listState = listState,
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .padding(end = 2.dp, top = CompanionSpace.Md, bottom = CompanionSpace.Md),
        )
        if (awayFromEnd) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = CompanionSpace.Md, bottom = CompanionSpace.Md)
                    .background(CompanionColor.VoidElevated, LocalCompanionTokens.current.shapes.shape(8.dp))
                    .border(1.dp, CompanionColor.LineStrong, LocalCompanionTokens.current.shapes.shape(8.dp))
                    .heightIn(min = 48.dp)
                    .onSizeChanged { latestPillHeight = with(density) { it.height.toDp() } }
                    .clickable {
                        followTail = true
                        scope.launch {
                            listState.scrollToEnd()
                            landed = true
                        }
                    }
                    .padding(horizontal = CompanionSpace.Sm, vertical = CompanionSpace.Xs)
                    .testTag(if (streaming) "chat.live" else "chat.end"),
            ) {
                if (streaming) LiveDot()
                Text(
                    text = if (streaming) "Live" else "Latest",
                    style = CompanionType.Caption.copy(color = CompanionColor.Text),
                )
            }
        }
        }
        }
        if (!error.isNullOrBlank() && (loading || messages.isNotEmpty())) {
            Text(
                text = error,
                style = CompanionType.Caption.copy(color = CompanionColor.Danger),
                modifier = Modifier.padding(horizontal = CompanionSpace.Page, vertical = CompanionSpace.Sm),
            )
        }
        if (approval != null) {
            ApprovalStrip(approval, onApproval, approvalBusy,
                approval.speaker?.let { Rooms.displayName(it, participants, profiles).substringBefore(" · ") })
        }
        if (rewindTargetId != null) {
            RewindStrip(onCancelRewind)
        }
        var slashOpen by rememberSaveable(threadId) { mutableStateOf(false) }
        if (pendingAttachments.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = CompanionSpace.Page, vertical = CompanionSpace.Xs)
                    .testTag("chat.attach.pending"),
                horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Sm),
            ) {
                pendingAttachments.forEach { item ->
                    FilterChip("${item.kind.name.lowercase().replaceFirstChar(Char::titlecase)} · ${item.name}", selected = false,
                        onClick = { onRemoveAttachment(item.id) }, trailingSymbol = "close",
                        modifier = Modifier.semantics { contentDescription = "Remove ${item.name}" })
                }
            }
        }
        if (attachOpen) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = CompanionSpace.Page, vertical = CompanionSpace.Xs)
                    .horizontalScroll(rememberScrollState())
                    .testTag("chat.attach.menu"),
                horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Sm),
            ) {
                listOf(
                    "Photo" to onPickPhoto,
                    "Camera" to onPickCamera,
                    "Video" to onPickVideo,
                    "File" to onPickFile,
                ).forEach { (label, action) ->
                    FilterChip(label, selected = false, onClick = action, modifier = Modifier.testTag("chat.attach.${label.lowercase()}"))
                }
            }
        }
        if (roomMode && mentionsAvailable) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = CompanionSpace.Page)
                    .testTag("chat.mentions"),
                horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(text = "To", style = CompanionType.Meta)
                participants.forEach { p ->
                    // The profile's name as stored ("@coder"); the three-letter glyph is a wire id and is never shown.
                    FilterChip("@${participantName(p, participants, profiles)}", selected = false, onClick = { onMention(p.id) },
                        modifier = Modifier.testTag("chat.mention.${p.glyph}"))
                }
            }
        }
        val slashCommands = remember(onArm, onDisarm, onOpenModelPicker, onVoiceClick, onDraftChange, onSend, nativeCommands) {
            listOf(
                SlashCmd("/arm", "start phone control") { onArm(); onDraftChange("") },
                SlashCmd("/disarm", "stop phone control") { onDisarm(); onDraftChange("") },
                SlashCmd("/model", "choose a model") { onOpenModelPicker(); onDraftChange("") },
                SlashCmd("/voice", "start or end voice") { onVoiceClick(); onDraftChange("") },
                SlashCmd("/clear", "clear the draft") { onDraftChange("") },

            ) + nativeCommands.filter { it.name !in setOf("arm", "disarm", "model", "voice", "clear") }.map { command ->
                SlashCmd("/${command.name}", command.description) { onDraftChange("/${command.name} ") }
            }
        }
        val filteredSlash = if (draft.startsWith("/")) {
            slashCommands.filter { it.command.startsWith(draft.trim(), ignoreCase = true) }
        } else if (slashOpen) {
            slashCommands
        } else {
            emptyList()
        }

        if (commandsAvailable && filteredSlash.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = CompanionSpace.Page, vertical = CompanionSpace.Xs)
                    .testTag("chat.slash.bar"),
                horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(text = "Commands", style = CompanionType.Caption.copy(color = CompanionColor.Text))
                filteredSlash.forEach { cmd ->
                    val cmdShape = RoundedCornerShape(8.dp)
                    Row(
                        modifier = Modifier
                            .clip(cmdShape)
                            .heightIn(min = 48.dp)
                            .clickable {
                                slashOpen = false
                                cmd.onTrigger()
                            }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = cmd.command,
                            style = CompanionType.Caption.copy(
                                color = CompanionColor.Text,
                                fontWeight = FontWeight.SemiBold,
                            ),
                        )
                        Text(
                            text = cmd.description,
                            style = CompanionType.Caption.copy(color = CompanionColor.TextDim, fontSize = 13.sp),
                        )
                    }
                }
            }
        }

        MarkdownComposer(
            value = draft,
            placeholder = "Message $assistantName…",
            onValueChange = onDraftChange,
            onSend = { if (!submitting && !creatingThread && sendAvailable) onSend() },
            modifier = Modifier,
            onOpenModelSettings = if (composerOptions && modelsAvailable) onOpenModelPicker else null,
            onOpenReasoningSettings = if (composerOptions && modelsAvailable) (onOpenReasoningPicker ?: onOpenModelPicker) else null,
            modelSettingsEnabled = !creatingThread && app.hermes.companion.domain.DraftThread.isPersisted(threadId),
            compactLayout = compactComposer,
            bottomControls = composerBottomControls,
            onEditingChange = { composerActive = it },
            onExpand = { expandedDraft = true },
            modelLabel = composerModelLabel(modelOverride, modelCatalog),
            reasoningLabel = reasoningLabel,
            leadingControls = {
            if (composerOptions && (attachmentsAvailable || commandsAvailable)) {
                Row {
                    if (attachmentsAvailable) ComposerButton("Add attachment", "chat.attach", onToggleAttach, foreground = CompanionColor.TextDim) { tint ->
                        ComposerActionIcon(ComposerIcon.ADD, tint)
                    }
                }
            }
            },
            editingControls = {
                if (!roomMode && commandsAvailable) {
                    val commandsActive = slashOpen || draft.startsWith("/")
                    ComposerButton(if (slashOpen) "Hide commands" else "Show commands", "chat.slash",
                        { slashOpen = !slashOpen }, foreground = if (commandsActive) CompanionColor.Text else CompanionColor.TextDim,
                        background = if (commandsActive) CompanionColor.VoidSurface else Color.Transparent) { tint -> ComposerActionIcon(ComposerIcon.COMMANDS, tint) }
                }
            },
            trailingControls = {
            Row(verticalAlignment = Alignment.Bottom) {
                if (composerOptions && voiceAvailable) {
                    ComposerButton(
                        if (isListeningVoice) "Stop dictation" else "Dictate message",
                        "chat.voice", onVoiceClick,
                        onLongClick = onVoiceLongClick,
                        foreground = if (isListeningVoice) CompanionColor.Signal else CompanionColor.TextDim,
                        background = if (isListeningVoice) CompanionColor.SignalDim else Color.Transparent,
                    ) { tint -> ComposerActionIcon(if (isListeningVoice) ComposerIcon.STOP else ComposerIcon.MICROPHONE, tint) }
                }
                val interrupting = streaming && !roomMode && draft.isBlank()
                val busy = submitting || creatingThread
                val label = when {
                    creatingThread -> "Creating thread"
                    submitting -> "Sending message"
                    interrupting -> "Interrupt reply"
                    streaming && !roomMode -> "Steer reply"
                    else -> "Send message"
                }
                val icon = when {
                    interrupting -> ComposerIcon.STOP
                    streaming && !roomMode -> ComposerIcon.STEER
                    else -> ComposerIcon.SEND
                }
                // Send reads as available only when there is something to send.
                val hasContent = draft.isNotBlank() || pendingAttachments.isNotEmpty()
                // Always the same circle: accent with something to send, ink to interrupt, muted when empty.
                ComposerButton(
                    label, "chat.send", if (interrupting) onInterrupt else onSend,
                    enabled = !busy && ((sendAvailable && hasContent) || interrupting),
                    foreground = if (interrupting) CompanionColor.OnInk else CompanionColor.OnAccent,
                    background = if (interrupting) CompanionColor.Ink else CompanionColor.Signal,
                    disabledBackground = CompanionColor.VoidSurface,
                ) { tint -> ComposerActionIcon(icon, tint, busy) }
            }            },
        )
    }
    if (expandedDraft) app.hermes.companion.design.CompanionSheet(onDismissRequest = { expandedDraft = false },
        sheetState = androidx.compose.material3.rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = CompanionSpace.Page)
            .padding(bottom = CompanionSpace.Xl).testTag("chat.expanded"),
            verticalArrangement = Arrangement.spacedBy(CompanionSpace.Lg)) {
            app.hermes.companion.design.SheetHeading("Edit draft", { expandedDraft = false },
                closeModifier = Modifier.testTag("chat.expanded.close"))
            MarkdownComposer(draft, onDraftChange, expanded = true, tagPrefix = "chat.expanded", placeholder = "Message $assistantName…")
            app.hermes.companion.design.ActionButton("Done editing", { expandedDraft = false },
                kind = app.hermes.companion.design.ActionKind.PRIMARY, modifier = Modifier.fillMaxWidth().testTag("chat.expanded.done"))
        }
    }
    actionTarget?.let { target ->
        // Resolve against the live transcript so a finished stream or a new turn updates the offer.
        val live = transcript.find { it.id == target.id } ?: target
        MessageActionsSheet(
            message = live,
            onDismiss = { actionTarget = null },
            onSelectText = { actionTarget = null; selectTarget = live },
            onEdit = if (live.role == MessageRole.USER && canEdit(live)) ({ actionTarget = null; onRewind?.invoke(live) }) else null,
            onRegenerate = if (live.id == regenerableId) ({ actionTarget = null; onRegenerate?.invoke() }) else null,
            onReadAloud = if (readAloudAvailable && live.role == MessageRole.ASSISTANT && !live.streaming && !live.passed &&
                live.text.isNotBlank()) ({ onReadAloud(live) }) else null,
            readingAloud = live.id == readAloudMessageId,
        )
    }
    selectTarget?.let { target -> SelectTextSheet(target.text) { selectTarget = null } }

}

/** Tool rows and the agent rail share this inset so a turn reads as one column. */
private val AgentRailInset = 10.dp

/**
 * Operator turns: a quiet right-aligned bubble. Long-press opens the message actions (copy, share,
 * edit). Delivery shows only when the turn is not simply sent.
 */
@Composable
private fun UserRow(
    message: ChatMessage,
    onActions: (ChatMessage) -> Unit,
    onFetchMedia: suspend (String) -> ByteArray?,
    onOpenMedia: (ChatBlock) -> Unit,
    onRetryMessage: (String) -> Unit,
) {
    val delivery = when {
        message.delivery != MessageDelivery.NONE -> message.delivery
        message.queued -> MessageDelivery.QUEUED
        else -> MessageDelivery.SENT
    }
    val shapes = LocalCompanionTokens.current.shapes
    val bubble = if (shapes.family == CornerFamily.ROUNDED) RoundedCornerShape(10.dp, 10.dp, 4.dp, 10.dp) else shapes.shape(shapes.large)
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = CompanionSpace.Page)
        .testTag("chat.user").heightIn(min = 48.dp).semantics { contentDescription = "You" }) {
        val maxBubble = maxWidth * 0.8f
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
            Box(Modifier.widthIn(max = maxBubble).clip(bubble).background(CompanionColor.BubbleUser)
                .border(CompanionSpace.Hairline, CompanionColor.CardBorder, bubble)
                .padding(horizontal = 14.dp, vertical = 10.dp)) {
                MessageBlocks(message, onFetchMedia, onOpenMedia, modifier = Modifier.heightIn(min = 24.dp)
                    .messageActions(message, onActions).testTag("chat.body.${message.id}"))
            }
            if (delivery != MessageDelivery.SENT) {
                Row(Modifier.padding(top = 4.dp).heightIn(min = 32.dp)
                    .testTag(if (message.queued) "chat.queued" else "chat.delivery.${delivery.name.lowercase()}"),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    val color = if (delivery == MessageDelivery.FAILED) CompanionColor.Danger else CompanionColor.TextDim
                    if (delivery == MessageDelivery.SENDING) CircularProgressIndicator(Modifier.size(12.dp), color = color, strokeWidth = 1.5.dp)
                    Text(when (delivery) {
                        MessageDelivery.SENDING -> "Sending…"
                        MessageDelivery.QUEUED -> "Waiting to send · host offline"
                        MessageDelivery.UNCERTAIN -> "Checking delivery"
                        MessageDelivery.FAILED -> "Not sent"
                        else -> "Sending…"
                    }, style = CompanionType.Meta, color = color)
                    if (delivery == MessageDelivery.FAILED || delivery == MessageDelivery.UNCERTAIN) {
                        ActionButton(if (delivery == MessageDelivery.UNCERTAIN) "Check" else "Retry",
                            { onRetryMessage(message.id) }, kind = ActionKind.TERTIARY,
                            modifier = Modifier.testTag("chat.retry.${message.id}").sizeIn(minWidth = 48.dp, minHeight = 48.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun ReasoningRow(message: ChatMessage) {
    var expanded by remember(message.id) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(horizontal = CompanionSpace.Page).testTag("chat.reasoning")) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClickLabel = if (expanded) "Hide reasoning" else "Show reasoning") { expanded = !expanded },
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Reasoning", style = CompanionType.Meta)
            StudioSymbol("expand_more", CompanionColor.TextMute, size = 16.dp,
                modifier = Modifier.graphicsLayer { rotationZ = if (expanded) 180f else 0f })
        }
        if (expanded) Text(message.text, style = CompanionType.Secondary)
    }
}

/**
 * Left rail for agent rows. One accent only: participants differ by glyph and rail texture —
 * index 0 solid, 1 dashed, 2+ dotted (tokens.yaml: "do not invent a second green").
 */
@Composable
private fun AgentRail(live: Boolean, railIndex: Int, modifier: Modifier = Modifier) {
    val color = if (live) CompanionColor.Signal else CompanionColor.SignalDim
    val dash = when (railIndex) {
        0 -> null
        1 -> floatArrayOf(10f, 6f)
        else -> floatArrayOf(3f, 5f)
    }
    Box(
        modifier
            .width(2.dp)
            .fillMaxHeight()
            .drawBehind {
                if (dash == null) {
                    drawRect(color)
                } else {
                    drawLine(
                        color = color,
                        start = Offset(size.width / 2f, 0f),
                        end = Offset(size.width / 2f, size.height),
                        strokeWidth = size.width,
                        pathEffect = PathEffect.dashPathEffect(dash, 0f),
                    )
                }
            },
    )
}

/** Speaker line: a small avatar, the name, and the turn's state ("writing…", "passed"). */
@Composable
private fun SpeakerLine(
    id: String,
    label: String,
    modifier: Modifier = Modifier,
    labelModifier: Modifier = Modifier,
    captions: @Composable () -> Unit = {},
) {
    Row(modifier.heightIn(min = 24.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        IdentityAvatar(id = id, name = label, size = 20.dp)
        Text(label, style = CompanionType.Label.copy(color = CompanionColor.TextDim), maxLines = 1,
            overflow = TextOverflow.Ellipsis, modifier = labelModifier.weight(1f, fill = false))
        captions()
    }
}

@Composable
private fun SpeakerCaption(text: String, color: Color = CompanionColor.TextMute, modifier: Modifier = Modifier) {
    Text(text, style = CompanionType.Meta.copy(color = color), maxLines = 1, softWrap = false,
        overflow = TextOverflow.Ellipsis, modifier = modifier)
}

@Composable
private fun AssistantRow(
    message: ChatMessage,
    onFetchMedia: suspend (String) -> ByteArray?,
    onOpenMedia: (ChatBlock) -> Unit,
    participants: List<RoomParticipant> = emptyList(),
    profiles: List<ProfileRef> = emptyList(),
    assistantName: String,
    onReadAloud: (ChatMessage) -> Unit,
    readAloudMessageId: String?,
    readAloudAvailable: Boolean,
    onActions: (ChatMessage) -> Unit,
    onRegenerate: (() -> Unit)?,
    showSpeaker: Boolean,
    showActions: Boolean,
) {
    val label = Rooms.speakerLabel(message.speaker, participants, profiles, assistantName)
    val clipboard = LocalClipboardManager.current
    val railIndex = Rooms.speakerIndex(message.speaker, participants)
    val error = message.toolDetail.orEmpty().takeIf { message.speaker != null && message.text.isBlank() && !message.passed }.orEmpty()
    val mentionsYou = message.speaker != null && Rooms.mentionsOperator(message.text)
    val complete = !message.streaming && message.text.isNotBlank() && !message.passed
    // State captions keep their speaker line even inside a run, so a live or passed turn is never anonymous.
    val speakerLine = showSpeaker || message.streaming || message.passed || message.summary || mentionsYou || error.isNotBlank()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .testTag(if (message.passed) "chat.passed" else "chat.assistant")
            .padding(horizontal = CompanionSpace.Page),
    ) {
        if (LocalCompanionTokens.current.brandSignature == BrandSignature.SIGNAL && message.speaker != null) {
            AgentRail(live = message.streaming, railIndex = railIndex)
            Spacer(Modifier.width(AgentRailInset - 2.dp))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (speakerLine) SpeakerLine(message.speaker ?: assistantName, label,
                labelModifier = Modifier.testTag("chat.speaker.${message.id}")) {
                if (message.streaming) SpeakerCaption("· writing…", modifier = Modifier.testTag("chat.streaming"))
                if (message.passed) SpeakerCaption("passed")
                if (message.summary) SpeakerCaption("summary", CompanionColor.Text, Modifier.testTag("chat.summary"))
                if (mentionsYou) SpeakerCaption("mentions you", CompanionColor.Warn, Modifier.testTag("chat.mention.you"))
                if (error.isNotBlank()) SpeakerCaption(Rooms.turnErrorLabel(error), CompanionColor.Warn, Modifier.testTag("chat.turn.error"))
            }
            Row(verticalAlignment = Alignment.Bottom) {
                MessageBlocks(
                    message = message,
                    onFetchMedia = onFetchMedia,
                    onOpenMedia = onOpenMedia,
                    modifier = Modifier.weight(1f, fill = false)
                        .then(if (complete) Modifier.messageActions(message, onActions) else Modifier)
                        .testTag("chat.body.${message.id}"),
                )
                if (message.streaming && LocalCompanionTokens.current.brandSignature == BrandSignature.SIGNAL) {
                    Spacer(Modifier.width(4.dp))
                    SignalCursor(
                        modifier = Modifier
                            .padding(bottom = CompanionSpace.Xs)
                            .testTag("chat.cursor"),
                    )
                } else if (message.streaming) {
                    CircularProgressIndicator(Modifier.padding(start = 6.dp, bottom = 6.dp).size(12.dp).testTag("chat.cursor"),
                        color = CompanionColor.TextDim, strokeWidth = 1.5.dp)
                }
            }
            if (complete && showActions) {
                // Icons sit on the text's left edge: the 48 dp targets extend past it, the glyphs do not.
                Row(Modifier.offset(x = (-12).dp).testTag("chat.reply.actions")) {
                    IconButton(onClick = { clipboard.setText(AnnotatedString(message.text)) },
                        modifier = Modifier.size(48.dp).testTag("chat.copy.${message.id}").semantics { contentDescription = "Copy answer" }) {
                        ComposerActionIcon(ComposerIcon.COPY, CompanionColor.TextMute)
                    }
                    if (readAloudAvailable) IconButton(onClick = { onReadAloud(message) },
                        modifier = Modifier.size(48.dp).testTag("chat.read.${message.id}").semantics {
                            contentDescription = if (readAloudMessageId == message.id) "Stop reading aloud" else "Read answer aloud"
                        }) {
                        ComposerActionIcon(if (readAloudMessageId == message.id) ComposerIcon.STOP else ComposerIcon.SPEAKER,
                            if (readAloudMessageId == message.id) CompanionColor.Text else CompanionColor.TextMute)
                    }
                    if (onRegenerate != null) IconButton(onClick = onRegenerate,
                        modifier = Modifier.size(48.dp).testTag("chat.regenerate.${message.id}").semantics { contentDescription = "Regenerate answer" }) {
                        ComposerActionIcon(ComposerIcon.REGENERATE, CompanionColor.TextMute)
                    }
                    IconButton(onClick = { onActions(message) },
                        modifier = Modifier.size(48.dp).testTag("chat.more.${message.id}").semantics { contentDescription = "More message actions" }) {
                        ComposerActionIcon(ComposerIcon.MORE, CompanionColor.TextMute)
                    }
                }
            }
        }
    }
}

/** Shown between send and the first agent token, or while a tool runs with no text yet. */
@Composable
private fun PendingRow(
    label: String,
    speaker: String? = null,
    railIndex: Int = 0,
    participants: List<RoomParticipant> = emptyList(),
    profiles: List<ProfileRef> = emptyList(),
    assistantName: String,
    modifier: Modifier = Modifier,
) {
    val speakerText = when {
        speaker != null -> Rooms.displayName(speaker, participants, profiles)
        else -> Rooms.speakerLabel(null, participants, profiles, assistantName)
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .testTag("chat.pending"),
    ) {
        if (LocalCompanionTokens.current.brandSignature == BrandSignature.SIGNAL) AgentRail(live = true, railIndex = railIndex)
        Spacer(Modifier.width(CompanionSpace.Page))
        SpeakerLine(speaker ?: assistantName, speakerText) {
            SpeakerCaption("·")
            SpeakerCaption(label)
            if (LocalCompanionTokens.current.brandSignature == BrandSignature.SIGNAL) WalkingEllipsis()
            else CircularProgressIndicator(Modifier.size(12.dp), color = CompanionColor.TextDim, strokeWidth = 1.5.dp)
        }
    }
}

@Composable
private fun RewindStrip(onCancel: () -> Unit) {
    val stripShape = LocalCompanionTokens.current.shapes.shape(10.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = CompanionSpace.Md, vertical = CompanionSpace.Xs)
            .clip(stripShape)
            .background(CompanionColor.VoidSurface)
            .padding(start = CompanionSpace.Lg, end = CompanionSpace.Xs)
            .testTag("chat.rewind"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Sm),
    ) {
        StudioSymbol("edit", CompanionColor.TextDim, size = 18.dp)
        Text(
            text = "Editing this message replaces it and everything after it",
            style = CompanionType.Secondary,
            modifier = Modifier.weight(1f).padding(vertical = CompanionSpace.Sm),
        )
        ActionButton("Cancel", onCancel, kind = ActionKind.TERTIARY, modifier = Modifier.testTag("chat.rewind.cancel"))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ApprovalStrip(prompt: ApprovalPrompt, onApproval: (String) -> Unit, busy: Boolean, speakerName: String?) {
    val stripShape = LocalCompanionTokens.current.shapes.shape(LocalCompanionTokens.current.shapes.large)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = CompanionSpace.Page, vertical = CompanionSpace.Xs)
            .clip(stripShape)
            .background(CompanionColor.SurfaceElevated)
            .border(CompanionSpace.Hairline, CompanionColor.Signal.copy(alpha = 0.45f), stripShape)

            .padding(horizontal = CompanionSpace.Lg, vertical = CompanionSpace.Md)
            .testTag("chat.approval"),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StudioSymbol("verified_user", color = CompanionColor.Signal)
            Text(if (speakerName != null) "$speakerName needs your approval" else "Approval needed", style = CompanionType.RowTitle)
        }
        Text(prompt.command, style = CompanionType.Mono, modifier = Modifier.fillMaxWidth()
            .padding(top = 8.dp).background(CompanionColor.VoidSurface, LocalCompanionTokens.current.shapes.shape(6.dp)).padding(10.dp))
        FlowRow(
            modifier = Modifier.padding(top = CompanionSpace.Sm),
            horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Sm),
        ) {
            prompt.choices.forEach { choice ->
                val deny = choice.equals("deny", ignoreCase = true) ||
                    choice.equals("reject", ignoreCase = true)
                val label = prompt.choiceLabels[choice] ?: when {
                    deny -> "Deny"
                    choice.equals("once", ignoreCase = true) ||
                        choice.equals("allow", ignoreCase = true) ||
                        choice.equals("submit", ignoreCase = true) -> "Allow once"
                    else -> choice.replaceFirstChar(Char::titlecase)
                }
                val tag = if (deny) "chat.approval.deny" else "chat.approval.${choice.lowercase()}"
                app.hermes.companion.design.ActionButton(
                    label = label,
                    onClick = { onApproval(choice) },
                    enabled = !busy,
                    kind = if (deny) app.hermes.companion.design.ActionKind.TERTIARY else app.hermes.companion.design.ActionKind.PRIMARY,
                    modifier = Modifier.testTag(if (deny) "chat.approval.deny" else if (choice.equals("once", true) || choice.equals("allow", true) || choice.equals("submit", true)) "chat.approval.allow" else tag),
                )
            }
        }
        if (busy) Text("Submitting response…", style = CompanionType.Caption.copy(color = CompanionColor.TextDim),
            modifier = Modifier.padding(top = CompanionSpace.Sm).testTag("chat.approval.submitting"))
    }
}

@Composable
private fun ToolRow(
    message: ChatMessage,
    onFetchMedia: suspend (String) -> ByteArray?,
    onOpenMedia: (ChatBlock) -> Unit,
) {
    var expanded by rememberSaveable(message.id) { mutableStateOf(false) }
    val name = message.toolName?.ifBlank { null } ?: "tool"
    val media = message.blocks.filter { it.kind != app.hermes.companion.model.ChatBlockKind.TEXT }
    val detail = message.toolDetail.orEmpty().trim()
    val body = message.text.trim()
    val summary = detail.ifBlank {
        if (body.isNotBlank() && body != name) body.take(80).replace('\n', ' ') else "completed"
    }
    val running = message.toolRunning
    val clipboardManager = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    var inputCopied by remember { mutableStateOf(false) }
    var outputCopied by remember { mutableStateOf(false) }
    val tokens = LocalCompanionTokens.current
    val chipShape = tokens.shapes.shape(tokens.shapes.small)
    val codeShape = tokens.shapes.shape(tokens.shapes.small)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(if (running) "chat.tool.running" else "chat.tool"),
    ) {
        // One quiet line: what ran and its result. The 48 dp target is taller than the chip it holds.
        Box(Modifier.heightIn(min = 48.dp).clip(chipShape).clickable(onClickLabel = if (expanded) "Hide details" else "Show details") { expanded = !expanded },
            contentAlignment = Alignment.CenterStart) {
            Row(
                modifier = Modifier.clip(chipShape).background(CompanionColor.VoidSurface)
                    .border(CompanionSpace.Hairline, CompanionColor.CardBorder, chipShape)
                    .padding(horizontal = CompanionSpace.Sm, vertical = CompanionSpace.Xs),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Xs),
            ) {
                if (running) CircularProgressIndicator(Modifier.size(12.dp), color = CompanionColor.TextDim, strokeWidth = 1.5.dp)
                else StudioSymbol(if (name == "terminal") "terminal" else "check", CompanionColor.TextDim, size = 16.dp)
                Text(
                    text = when {
                        running -> "Running $name…"
                        summary == "completed" -> "Ran $name"
                        else -> "Ran $name · $summary"
                    },
                    style = CompanionType.Meta,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                StudioSymbol("expand_more", CompanionColor.TextMute, size = 16.dp,
                    modifier = Modifier.graphicsLayer { rotationZ = if (expanded) 180f else 0f })
            }
        }

        if (expanded) {
            if (detail.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "Input",
                        style = CompanionType.Caption.copy(color = CompanionColor.Text, fontSize = 13.sp),
                    )
                    Text(
                        text = if (inputCopied) "Copied" else "Copy",
                        style = CompanionType.Caption.copy(
                            color = if (inputCopied) CompanionColor.Text else CompanionColor.TextDim,
                            fontSize = 13.sp,
                        ),
                        modifier = Modifier
                            .clickable {
                                clipboardManager.setText(AnnotatedString(detail))
                                inputCopied = true
                                scope.launch {
                                    delay(1800)
                                    inputCopied = false
                                }
                            }
                            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                            .wrapContentSize()
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                    )
                }
                Spacer(Modifier.height(2.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(codeShape)

                        .background(CompanionColor.VoidSurface)
                        .padding(10.dp),
                ) {
                    Text(
                        text = detail,
                        style = CompanionType.Caption.copy(color = CompanionColor.Text),
                    )
                }
            }

            if (body.isNotBlank() && body != detail) {
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "Output",
                        style = CompanionType.Caption.copy(color = CompanionColor.Text, fontSize = 13.sp),
                    )
                    Text(
                        text = if (outputCopied) "Copied" else "Copy",
                        style = CompanionType.Caption.copy(
                            color = if (outputCopied) CompanionColor.Text else CompanionColor.TextDim,
                            fontSize = 13.sp,
                        ),
                        modifier = Modifier
                            .clickable {
                                clipboardManager.setText(AnnotatedString(body))
                                outputCopied = true
                                scope.launch {
                                    delay(1800)
                                    outputCopied = false
                                }
                            }
                            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                            .wrapContentSize()
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                    )
                }
                Spacer(Modifier.height(2.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(codeShape)

                        .background(CompanionColor.VoidSurface)
                        .padding(10.dp),
                ) {
                    Text(
                        text = body,
                        style = CompanionType.Caption.copy(color = CompanionColor.TextMute),
                    )
                }
            }

            if (media.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                MessageBlocks(message.copy(blocks = media), onFetchMedia, onOpenMedia)
            }
        } else if (media.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            MessageBlocks(message.copy(blocks = media), onFetchMedia, onOpenMedia)
        }
    }
}

private suspend fun LazyListState.scrollToEnd() {
    val total = layoutInfo.totalItemsCount
    if (total <= 0) return
    val last = total - 1
    scrollToItem(last)
    withFrameNanos { }
    val last2 = (layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
    val item = layoutInfo.visibleItemsInfo.lastOrNull() ?: return
    // An oversized final row must clear the bottom reserve too, not just the viewport edge.
    val viewport = layoutInfo.viewportEndOffset - layoutInfo.viewportStartOffset -
        layoutInfo.beforeContentPadding - layoutInfo.afterContentPadding
    val extra = item.size - viewport
    if (item.index >= last2 && extra > 0) {
        scrollToItem(last2, extra)
    }
}

@Composable
private fun ChatScrollTrack(listState: LazyListState, modifier: Modifier = Modifier) {
    val first = listState.firstVisibleItemIndex
    val info = listState.layoutInfo
    val total = info.totalItemsCount
    val visible = info.visibleItemsInfo
    if (total <= 1 || visible.isEmpty() || (!listState.canScrollForward && !listState.canScrollBackward)) return
    val viewportPx = (info.viewportEndOffset - info.viewportStartOffset).coerceAtLeast(1)
    val shown = visible.size.coerceAtLeast(1)
    val thumbPx = (viewportPx * (shown.toFloat() / total)).toInt().coerceIn(12, viewportPx)
    val maxFirst = (total - shown).coerceAtLeast(1)
    val y = ((viewportPx - thumbPx) * (first.toFloat() / maxFirst)).toInt().coerceIn(0, viewportPx - thumbPx)
    val density = LocalDensity.current
    Box(
        modifier = modifier
            .fillMaxHeight()
            .width(2.dp)
            .testTag("chat.scrollbar"),
    ) {
        Box(
            Modifier
                .fillMaxHeight()
                .fillMaxWidth()
                .background(Color.Transparent),
        )
        Box(
            Modifier
                .offset { IntOffset(0, y) }
                .height(with(density) { thumbPx.toDp() })
                .fillMaxWidth()
                .background(CompanionColor.TextMute.copy(alpha = 0.45f)),
        )
    }
}

/**
 * Room header (A22.10 / A22.3), one row: the member avatars (tap to list members, mention or
 * remove), `+` to add, the floor status in words, one action (Pause while live, Continue when not)
 * and an overflow with Stop, Summarize, the pinned summary and Rename.
 */
@OptIn(ExperimentalLayoutApi::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun RoomBar(
    room: RoomRef,
    streaming: Boolean,
    profiles: List<ProfileRef>,
    candidates: List<Pair<String, String>>,
    onMention: (String) -> Unit,
    onPause: () -> Unit,
    onStop: () -> Unit,
    onContinue: (Int) -> Unit,
    onSummarize: () -> Unit,
    onAdd: (String) -> Unit,
    onRemove: (String) -> Unit,
    onRename: (String) -> Unit,
) {
    var adding by remember(room.id) { mutableStateOf(false) }
    var members by remember(room.id) { mutableStateOf(false) }
    var renaming by remember(room.id) { mutableStateOf(false) }
    var titleDraft by remember(room.id) { mutableStateOf(room.title) }
    var showSummary by remember(room.id) { mutableStateOf(false) }
    var removeTarget by remember(room.id) { mutableStateOf<String?>(null) }
    var overflow by remember(room.id) { mutableStateOf(false) }
    val live = streaming || room.state == "running"
    val name: (String) -> String = { id ->
        room.participants.firstOrNull { it.id == id || it.profile == id }?.let { participantName(it, room.participants, profiles) }
            ?: Rooms.displayName(id, room.participants, profiles).substringBefore(" · ")
    }
    val large = androidx.compose.ui.platform.LocalDensity.current.fontScale >= 1.3f
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = CompanionSpace.Page, end = CompanionSpace.Xs)
            .testTag("room.bar"),
    ) {
        androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth()) {
            val compactControls = !large && maxWidth < 400.dp
            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
                val shown = room.participants.take(if (compactControls) 3 else 4)
                Row(
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .clip(LocalCompanionTokens.current.shapes.shape(8.dp))
                        .clickable(onClickLabel = "Show room members") { members = !members }
                        .padding(end = CompanionSpace.Xs)
                        .testTag("room.members")
                        .semantics { contentDescription = "Room members: ${room.participants.joinToString { p -> name(p.id) }}" },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy((-8).dp),
                ) {
                    shown.forEach { p -> IdentityAvatar(p.id, participantName(p, room.participants, profiles), size = 24.dp, ringed = true) }
                    val more = room.participants.size - shown.size
                    if (more > 0) Text("+$more", style = CompanionType.Meta, maxLines = 1, softWrap = false, modifier = Modifier.padding(start = CompanionSpace.Md))
                }
                Row(Modifier.weight(1f).padding(horizontal = CompanionSpace.Sm).testTag("room.pill"),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Xs)) {
                    if (live) LiveDot(size = 6.dp)
                    Text(roomStatusLabel(room, live, name), style = CompanionType.Meta.copy(
                        color = if (room.state == "paused" && !live) CompanionColor.Warn else CompanionColor.TextDim),
                        maxLines = if (large) 2 else 1, softWrap = large, overflow = TextOverflow.Ellipsis)
                }
                if (compactControls) {
                    if (live) IconButton(onClick = onPause, modifier = Modifier.size(48.dp).testTag("room.pause")
                        .semantics { contentDescription = "Pause" }) { StudioSymbol("stop", CompanionColor.Text) }
                    else IconButton(onClick = { onContinue(6) }, modifier = Modifier.size(48.dp).testTag("room.continue")
                        .semantics { contentDescription = "Continue" }) { StudioSymbol("turn_right", CompanionColor.Text) }
                } else {
                    if (live) ActionButton("Pause", onPause, kind = ActionKind.TERTIARY, modifier = Modifier.testTag("room.pause"))
                    else ActionButton("Continue", { onContinue(6) }, kind = ActionKind.TERTIARY, modifier = Modifier.testTag("room.continue"))
                }
                Box {
                    IconButton(onClick = { overflow = true }, modifier = Modifier.size(48.dp).testTag("room.more")
                        .semantics { contentDescription = "More room actions" }) {
                        StudioSymbol("more_horiz", CompanionColor.TextDim)
                    }
                androidx.compose.material3.DropdownMenu(overflow, { overflow = false }, containerColor = CompanionColor.VoidElevated) {
                    if (candidates.isNotEmpty()) androidx.compose.material3.DropdownMenuItem(text = { Text("Add a bot") },
                        modifier = Modifier.testTag("room.add"), onClick = { overflow = false; adding = true })
                    if (live) androidx.compose.material3.DropdownMenuItem(text = { Text("Stop all turns", color = CompanionColor.Danger) },
                        modifier = Modifier.testTag("room.stop"), onClick = { overflow = false; onStop() })
                    else androidx.compose.material3.DropdownMenuItem(text = { Text("Summarize") },
                        modifier = Modifier.testTag("room.summarize"), onClick = { overflow = false; onSummarize() })
                    if (room.summary.isNotBlank()) androidx.compose.material3.DropdownMenuItem(
                        text = { Text(if (showSummary) "Hide summary" else "Show summary") },
                        modifier = Modifier.testTag("room.summary.toggle"), onClick = { overflow = false; showSummary = !showSummary })
                    androidx.compose.material3.DropdownMenuItem(text = { Text(if (renaming) "Cancel rename" else "Rename") },
                        modifier = Modifier.testTag("room.rename"), onClick = {
                            overflow = false
                            renaming = !renaming
                            titleDraft = room.title
                        })
                }
            }
        }
        }
        if (members) {
            Column(Modifier.fillMaxWidth().padding(end = CompanionSpace.Md, bottom = CompanionSpace.Xs).testTag("room.member.list")) {
                room.participants.forEach { p ->
                    val notes = listOfNotNull(p.host?.takeIf { !name(p.id).endsWith(" · $it") }, "has the phone".takeIf { room.hands == p.id }, "moderator".takeIf { room.moderator == p.id },
                        "speaking".takeIf { room.speaking == p.id || room.speaking == p.profile })
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("room.participant.${p.id}")
                            .combinedClickable(role = Role.Button, onClickLabel = "Mention ${name(p.id)}",
                                onLongClickLabel = "Remove ${name(p.id)}", onLongClick = { removeTarget = p.id },
                                onClick = { onMention(p.id) }),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        IdentityAvatar(p.id, participantName(p, room.participants, profiles), size = 24.dp)
                        Column(Modifier.weight(1f)) {
                            Text(name(p.id), style = CompanionType.Label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (notes.isNotEmpty()) Text(notes.joinToString(" · "), style = CompanionType.Meta, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        ActionButton("Remove", { removeTarget = p.id }, kind = ActionKind.TERTIARY)
                    }
                }
            }
        }
        if (removeTarget != null) {
            val target = removeTarget!!
            Row(Modifier.padding(end = CompanionSpace.Md), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Xs)) {
                Text(
                    text = "Remove ${name(target)} from the room?",
                    style = CompanionType.Secondary,
                    modifier = Modifier.weight(1f),
                )
                ActionButton("Cancel", { removeTarget = null }, kind = ActionKind.TERTIARY)
                ActionButton("Remove", { onRemove(target); removeTarget = null }, kind = ActionKind.DANGER,
                    modifier = Modifier.testTag("room.remove.confirm"))
            }
        }
        if (adding) {
            FlowRow(
                modifier = Modifier.fillMaxWidth().padding(end = CompanionSpace.Md, bottom = CompanionSpace.Xs),
                horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Sm),
                verticalArrangement = Arrangement.Center,
            ) {
                Text(text = "Add", style = CompanionType.Meta, modifier = Modifier.align(Alignment.CenterVertically))
                candidates.forEach { (id, label) ->
                    FilterChip(label, selected = false, onClick = { onAdd(id); adding = false },
                        modifier = Modifier.testTag("room.add.$id"))
                }
            }
        }
        if (renaming) {
            Row(Modifier.padding(end = CompanionSpace.Md), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Sm)) {
                HairlineField(
                    value = titleDraft,
                    onValueChange = { titleDraft = it },
                    keyboardType = KeyboardType.Text,
                    placeholder = "Room name",
                    modifier = Modifier.weight(1f).testTag("room.rename.field"),
                    onDone = { onRename(titleDraft); renaming = false },
                )
                ActionButton("Save", { onRename(titleDraft); renaming = false }, kind = ActionKind.PRIMARY,
                    modifier = Modifier.testTag("room.rename.save"))
            }
        }
        if (showSummary && room.summary.isNotBlank()) {
            Text(
                text = room.summary,
                style = CompanionType.Secondary.copy(color = CompanionColor.Text),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(end = CompanionSpace.Md, bottom = CompanionSpace.Sm)
                    .testTag("room.summary"),
            )
        }
    }
}

/**
 * A participant's display name as stored (profile displayName, else its id), never its glyph.
 * When two participants share that name (one profile on two hosts), the host tells them apart.
 */
internal fun participantName(p: RoomParticipant, participants: List<RoomParticipant>, profiles: List<ProfileRef>): String {
    fun base(of: RoomParticipant) = Rooms.displayName(of.id, participants, profiles).substringBefore(" · ")
    val name = base(p)
    val shared = participants.count { base(it).equals(name, ignoreCase = true) } > 1
    return if (shared && !p.host.isNullOrBlank()) "$name · ${p.host}" else name
}

/** The floor in words: who is replying, why it paused, or that it is quiet. */
internal fun roomStatusLabel(room: RoomRef, live: Boolean, name: (String) -> String): String = when {
    live -> room.speaking?.takeIf { it.isNotBlank() }?.let { "${name(it)} is replying…" } ?: "Live"
    room.state == "quiet" -> "Quiet"
    room.state == "paused" -> when (room.pauseReason) {
        "budget" -> "Paused · turn limit reached"
        "time" -> "Paused · time limit reached"
        "stall" -> "Paused · agents are repeating themselves"
        "operator" -> "Paused by you"
        else -> "Paused"
    }
    // Idle: the header subtitle already says how many bots take part, so the bar only says it can take a turn.
    // The room's mode ("converse") is an internal value, never shown.
    room.participants.isEmpty() -> "No bots yet"
    else -> "Ready"
}

/** "gpt-6.1-terra" rather than "openai/gpt-6.1-terra"; blank keeps the generic chip label. */
internal fun composerModelLabel(override: String, catalog: ModelCatalog?): String =
    override.ifBlank { catalog?.currentModel.orEmpty() }.substringAfterLast('/').take(24)
