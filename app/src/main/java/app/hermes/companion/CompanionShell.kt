package app.hermes.companion

import app.hermes.companion.design.ConnectionStatus
import app.hermes.companion.design.HeaderContext
import app.hermes.companion.design.ActionText

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.semantics.Role
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Text
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.TextButton
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hermes.companion.profiles.ProfileBottomSheet
import app.hermes.companion.settings.ModelBottomSheet
import app.hermes.companion.settings.SettingsBottomSheet
import app.hermes.companion.chat.ChatScreen
import app.hermes.companion.connect.ConnectScreen
import app.hermes.companion.console.AgentConsoleScreen
import app.hermes.companion.model.AgentSession
import app.hermes.companion.console.ConsoleScreen
import app.hermes.companion.device.DeviceScreen
import app.hermes.companion.domain.PairDeepLink
import app.hermes.companion.domain.SessionLists
import app.hermes.companion.domain.ThreadSort
import app.hermes.companion.domain.ThreadTime
import app.hermes.companion.domain.DraftThread
import app.hermes.companion.design.StatusStrip
import app.hermes.companion.design.SwitchingPane
import app.hermes.companion.design.LiveDot
import app.hermes.companion.design.CompanionColor
import app.hermes.companion.design.CompanionSpace
import app.hermes.companion.design.CompanionType
import app.hermes.companion.design.Hairline
import app.hermes.companion.design.ProfileGlyph
import app.hermes.companion.design.LocalCompanionTokens
import app.hermes.companion.design.MaterialSymbol
import app.hermes.companion.domain.DeviceLanePolicy
import app.hermes.companion.domain.NotificationStreamPolicy
import app.hermes.companion.gateway.GatewayScreen
import androidx.compose.material3.ExperimentalMaterial3Api
import app.hermes.companion.model.ChatMessage
import app.hermes.companion.model.DeviceArm
import app.hermes.companion.model.HudState
import app.hermes.companion.model.GatewayChoice
import app.hermes.companion.model.SavedGateway
import app.hermes.companion.model.RoomRef
import app.hermes.companion.model.SessionRef
import app.hermes.companion.rooms.RoomCreateSheet
import app.hermes.companion.profiles.ProfilesScreen
import app.hermes.companion.reminders.RemindersScreen
import app.hermes.companion.review.CodeReviewScreen
import app.hermes.companion.threads.ThreadsScreen

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun CompanionShell(
    state: CompanionState,
    onOriginChange: (String) -> Unit,
    onUsernameChange: (String) -> Unit = {},
    onPasswordChange: (String) -> Unit = {},
    onConnect: () -> Unit,
    onSelectConnectGateway: (GatewayChoice) -> Unit = {},
    onForgetConnectGateway: (GatewayChoice) -> Unit = {},
    onSelectProfile: (String) -> Unit,
    botActions: BotModeActions = BotModeActions(),
    onTab: (MainTab) -> Unit,
    onOpenSession: (SessionRef) -> Unit,
    onNewThread: () -> Unit,
    onResumeLocalDraft: () -> Unit = {},
    onRenameSession: (String) -> Unit = {},
    onPinSession: () -> Unit = {},
    onArchiveSession: () -> Unit = {},
    onBranchSession: () -> Unit = {},
    onSessionContext: () -> Unit = {},
    onDismissSessionContext: () -> Unit = {},
    onSessionControls: () -> Unit = {},
    onDismissSessionControls: () -> Unit = {},
    onSetSessionSetting: (String, String, Boolean) -> Unit = { _, _, _ -> },
    onRedirectSession: (String) -> Unit = {},
    onNativeCommand: (String) -> Unit = {},
    onRetryMessage: (String) -> Unit = {},
    onRetrySessions: () -> Unit = {},
    onThreadSort: (ThreadSort) -> Unit = {},
    onToggleArchived: (Boolean) -> Unit = {},
    onRequestDelete: (SessionRef) -> Unit = {},
    onConfirmDelete: () -> Unit = {},
    onCancelDelete: () -> Unit = {},
    onCloseChat: () -> Unit,
    onOpenRoom: (RoomRef) -> Unit = {},
    onNewRoom: () -> Unit = {},
    onCreateRoom: (RoomCreateSpec) -> Unit = {},
    onRoomPause: () -> Unit = {},
    onRoomContinue: (Int) -> Unit = {},
    onRoomSummarize: () -> Unit = {},
    onRoomAddParticipant: (String) -> Unit = {},
    onRoomRemoveParticipant: (String) -> Unit = {},
    onRoomRename: (String) -> Unit = {},
    onLinkHost: (SavedGateway) -> Unit = {},
    onUnlinkPeer: (String) -> Unit = {},
    // Coding-agent sessions (P23)
    onAgentRefresh: () -> Unit = {},
    onAgentToggleNew: (Boolean) -> Unit = {},
    onAgentStart: (String, String, String, String) -> Unit = { _, _, _, _ -> },
    onAgentSubmit: (String) -> Unit = {},
    onAgentBrowse: (String, Boolean) -> Unit = { _, _ -> },
    onAgentApprove: (String) -> Unit = {},
    onAgentOpen: (AgentSession) -> Unit = {},
    onAgentClose: () -> Unit = {},
    onAgentInput: (String) -> Unit = {},
    onAgentSendText: (String, Boolean) -> Unit = { _, _ -> },
    onAgentKey: (String) -> Unit = {},
    onAgentKill: (AgentSession?) -> Unit = {},
    onAgentForget: (AgentSession) -> Unit = {},
    onAgentCols: (Int) -> Unit = {},
    onDismissRoomCreate: () -> Unit = {},
    onDeleteRoom: (RoomRef) -> Unit = {},
    onMention: (String) -> Unit = {},
    onDraftChange: (String) -> Unit,
    onSend: () -> Unit,
    onInterrupt: () -> Unit,
    onApproval: (String) -> Unit,
    onLoadOlder: () -> Unit = {},
    onRewind: (ChatMessage) -> Unit = {},
    onCancelRewind: () -> Unit = {},
    onRegenerate: () -> Unit = {},
    onReadAloud: (ChatMessage) -> Unit = {},
    onSpeechChoice: (app.hermes.companion.model.SpeechChoice) -> Unit = {},
    speechModel: app.hermes.companion.settings.SpeechModelActions = app.hermes.companion.settings.SpeechModelActions.None,
    onRefreshVoiceSettings: () -> Unit = {},
    onSaveVoiceSettings: (Map<String, String>) -> Unit = {},
    onVoicePacing: (Int) -> Unit = {},
    onLoadVoiceOptions: (String) -> Unit = {},
    onStopVoicePlayback: () -> Unit = {},
    onVoiceClick: () -> Unit = {},
    onToggleVoiceStream: () -> Unit = {},
    audioRoutes: AudioRouteActions = AudioRouteActions.None,
    onToggleVoiceMicrophone: () -> Unit = {},
    onStopVoiceStream: () -> Unit = {},
    onReturnToVoiceConversation: () -> Unit = {},
    onPair: () -> Unit = {},
    onCancelPair: () -> Unit = {},
    onRevokePair: () -> Unit = {},
    onRepairPair: () -> Unit = {},
    onApprovePair: () -> Unit = {},
    onArm: () -> Unit = {},
    onDisarm: () -> Unit = {},
    onConnectHands: () -> Unit = {},
    handsInstalled: Boolean = true,
    onCheckHandsInstalled: () -> Unit = {},
    onDisconnectHands: () -> Unit = {},
    onOpenHands: () -> Unit = {},
    onOpenHandsRecorder: () -> Unit = onOpenHands,
    onEnableA11y: () -> Unit = {},
    onDisableA11y: () -> Unit = {},
    onEnableOverlay: () -> Unit = {},
    onEnableNotify: () -> Unit = {},
    smsReadGranted: Boolean = false,
    smsPermissionCanRequest: Boolean = true,
    smsPermissionMessage: String = "",
    onRequestSmsPermission: () -> Unit = {},
    onOpenSmsSettings: () -> Unit = {},
    privateEntryActive: Boolean = false,
    onOpenPrivateEntry: () -> Unit = {},
    onEnableNls: () -> Unit = {},
    onToggleNotifStream: () -> Unit = {},
    onSetStreamApp: (String, Boolean) -> Unit = { _, _ -> },
    onSetStreamContent: (String) -> Unit = {},
    onToggleStreamCalls: () -> Unit = {},
    onSetStreamRetention: (Int) -> Unit = {},
    onPickStreamOrigin: (String) -> Unit = {},
    onPickStreamProfile: (String) -> Unit = {},
    onToggleTranscriptStream: () -> Unit = {},
    onPickTranscriptOrigin: (String) -> Unit = {},
    onPickTranscriptProfile: (String) -> Unit = {},
    onNtfyTopicChange: (String) -> Unit = {},
    onSaveNtfy: () -> Unit = {},
    onToggleStay: () -> Unit = {},
    onToggleKeepA11y: () -> Unit = {},
    onDisconnect: () -> Unit = {},
    onToggleAwakeOnVoice: () -> Unit = {},
    onToggleLockedAccess: () -> Unit = {},
    onToggleBiometricLock: () -> Unit = {},
    onAddProtected: (String) -> Unit = {},
    onRemoveProtected: (String) -> Unit = {},
    onRenameDevice: (String) -> Unit = {},
    onConfirmDeepLink: () -> Unit = {},
    onDismissDeepLink: () -> Unit = {},
    onConfirmPairLink: () -> Unit = {},
    onDismissPairLink: () -> Unit = {},
    onExecuteTerminal: (String) -> Unit = {},
    onClearTerminal: () -> Unit = {},
    onRefreshGit: () -> Unit = {},
    onSelectGitFile: (String) -> Unit = {},
    onCloseGitDiff: () -> Unit = {},
    onStageGitFile: (String, Boolean) -> Unit = { _, _ -> },
    onCommitGit: (String) -> Unit = {},
    onRefreshCron: () -> Unit = {},
    onTriggerCron: (String) -> Unit = {},
    onToggleCron: (String, Boolean) -> Unit = { _, _ -> },
    onDeleteCron: (String) -> Unit = {},
    onSwitchModel: (String, String) -> Unit = { _, _ -> },
    onRefreshModels: () -> Unit = {},
    onSelectGateway: (SavedGateway) -> Unit = {},
    onAddGateway: (String, String) -> Unit = { _, _ -> },
    onConnectionMode: (String) -> Unit = {},
    onBackendConnections: () -> Unit = {},
    hermesUpdate: app.hermes.companion.gateway.HermesUpdateActions = app.hermes.companion.gateway.HermesUpdateActions(),
    onToggleAttach: () -> Unit = {},
    onPickPhoto: () -> Unit = {},
    onPickCamera: () -> Unit = {},
    onPickVideo: () -> Unit = {},
    onPickFile: () -> Unit = {},
    onRemoveAttachment: (String) -> Unit = {},
    onOpenMedia: (app.hermes.companion.model.ChatBlock) -> Unit = {},
    onFetchMedia: suspend (String) -> ByteArray? = { null },
    onDismissError: () -> Unit = {},
    onPairLink: (String, String, String) -> Unit = { _, _, _ -> },
    imeVisible: Boolean = WindowInsets.isImeVisible,
    onExploreSample: () -> Unit = onBackendConnections,
    onDismissVoiceNotice: () -> Unit = {},
    onRetryReadAloud: () -> Unit = {},
) {
    if (state.origin == null) {
        // Parent takes the status bar so ConnectScreen's own inset padding doesn't double under the strip.
        Column(Modifier.fillMaxSize().background(CompanionColor.Void).statusBarsPadding()) {
        state.pendingPairLink?.let { req ->
            PairLinkStrip(req, onConfirmPairLink, onDismissPairLink)
        }
        ConnectScreen(
            origin = state.originInput,
            loading = state.loading,
            error = state.error,
            onOriginChange = onOriginChange,
            onConnect = onConnect,
            onBackendConnections = onBackendConnections,
            onExploreSample = onExploreSample,
            onPairLink = onPairLink,
            authRequired = state.authRequired,
            username = state.username,
            password = state.password,
            onUsernameChange = onUsernameChange,
            onPasswordChange = onPasswordChange,
            gateways = state.connectChoices,
            onSelectGateway = onSelectConnectGateway,
            onForgetGateway = onForgetConnectGateway,
            modifier = Modifier.weight(1f),
        )
        }
        return
    }

    val inChat = state.tab == MainTab.THREADS && !state.chatMinimized && (state.openSessionId != null || state.inRoom)
    val inAnyChat = inChat || (state.tab == MainTab.BOTS && state.botMode.selected != null)
    BackHandler(enabled = inChat && !imeVisible, onBack = onCloseChat)
    BackHandler(enabled = state.tab == MainTab.BOTS && state.botMode.selected != null && !imeVisible, onBack = botActions.closeGroup)
    BackHandler(enabled = !inChat && state.openAgentId != null && state.tab == MainTab.CONSOLE, onBack = onAgentClose)

    val compactTyping = imeVisible && androidx.compose.ui.platform.LocalConfiguration.current.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
    val focusManager = LocalFocusManager.current
    val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current
    val keyboardController = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    var showVoiceControls by key(state.origin) { rememberSaveable { mutableStateOf(false) } }
    LaunchedEffect(state.isVoiceStreamActive) { if (!state.isVoiceStreamActive) showVoiceControls = false }
    Box(Modifier.fillMaxSize()) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(CompanionColor.Void)
            .statusBarsPadding()
            .displayCutoutPadding()
            .then(if (!inAnyChat) Modifier.imePadding() else Modifier)
            // Tap on empty chrome drops focus (and with it the IME). Clickable children win first.
            .pointerInput(Unit) { detectTapGestures { focusManager.clearFocus() } },
    ) {
        var showProfileSheet by rememberSaveable { mutableStateOf(false) }
        var showHostSheet by rememberSaveable { mutableStateOf(false) }
        // Chats search is revealed from the header, the same way Bots does it.
        var threadSearch by rememberSaveable { mutableStateOf(false) }
        // "Edit bot" in a bot's chat menu opens that bot's editor on the Bots tab.
        var botEditRequest by rememberSaveable { mutableStateOf<String?>(null) }
        var showModelSheet by rememberSaveable { mutableStateOf(false) }
        var showAppearance by rememberSaveable { mutableStateOf(false) }
        var showSettingsSheet by rememberSaveable { mutableStateOf(false) }
        var showComposerModels by remember(state.origin, state.activeProfileId, state.openSessionId) { mutableStateOf(false) }
        var composerSection by remember { mutableStateOf(app.hermes.companion.settings.ComposerSettingsSection.MODEL) }
        var showSessionSheet by remember(state.openSessionId) { mutableStateOf(false) }
        var showMoreSheet by rememberSaveable { mutableStateOf(false) }
        var showVoiceStart by remember { mutableStateOf(false) }
        var pendingVoiceChange by remember { mutableStateOf<(() -> Unit)?>(null) }
        val openVoice: () -> Unit = {
            focusManager.clearFocus(); keyboardController?.hide()
            if (state.isVoiceStreamActive) showVoiceControls = true
            else onToggleVoiceStream()
        }
        fun changeConversation(action: () -> Unit) {
            if (state.isVoiceStreamActive) pendingVoiceChange = action else action()
        }
        if (pendingVoiceChange != null) {
            androidx.compose.material3.AlertDialog(onDismissRequest = { pendingVoiceChange = null },
                title = { Text("End voice to switch conversations?") },
                text = { Text("Voice is attached to ${state.voiceSessionTitle.ifBlank { state.openSession?.title ?: "this conversation" }}. Your conversation and draft stay saved.") },
                confirmButton = { androidx.compose.material3.TextButton(onClick = {
                    val action = pendingVoiceChange; pendingVoiceChange = null
                    onStopVoiceStream(); action?.invoke()
                }) { Text("End voice and switch") } },
                dismissButton = { androidx.compose.material3.TextButton(onClick = { pendingVoiceChange = null }) { Text("Stay here") } })
        }
        if (showVoiceStart) VoiceStartSheet(state, onDismiss = { showVoiceStart = false },
            onStart = { showVoiceStart = false; onToggleVoiceStream() },
            onChoose = { showVoiceStart = false; onTab(MainTab.THREADS) },
            speechModel = speechModel)

        LaunchedEffect(showModelSheet, showSettingsSheet) {
            if ((showModelSheet || showSettingsSheet) && state.modelCatalog == null) {
                onRefreshModels()
            }
        }
        if (state.tab != MainTab.BOTS) {
        Header(
            compact = compactTyping,
            state = state,
            onBackendConnections = onBackendConnections,
            inChat = inChat,
            onCloseChat = onCloseChat,
            onOpenSettings = { showSettingsSheet = true },
            onSessionActions = { showSessionSheet = true },
            onNewRoom = { changeConversation(onNewRoom) },
            onNewChat = { changeConversation(onNewThread) },
            onHost = { showHostSheet = true }, onAgent = { showProfileSheet = true },
            searchOpen = threadSearch, onSearch = { threadSearch = !threadSearch },
            onNewSession = { onAgentToggleNew(true) },
            editableBot = state.openSession?.profileId?.takeIf { id -> !state.inRoom && state.botMode.bots.any { it.owner.profile == id } },
            onEditBot = { id -> botEditRequest = id; onCloseChat(); onTab(MainTab.BOTS) },
        )
        }
        if (showHostSheet) HostSwitchSheet(state,
            onSelect = { host -> showHostSheet = false; changeConversation { onSelectGateway(host) } },
            onManage = { showHostSheet = false; onTab(MainTab.GATEWAY) }, onDismiss = { showHostSheet = false })
        if (showSessionSheet && !state.inRoom) {
            state.openSession?.takeUnless { app.hermes.companion.domain.DraftThread.isDraft(it) }?.let { session ->
                app.hermes.companion.settings.SessionBottomSheet(
                    session, state.sessionActionsBusy, state.streaming,
                    onRenameSession, onPinSession, onArchiveSession, onBranchSession,
                    onDismiss = { showSessionSheet = false },
                    onContext = onSessionContext, onControls = onSessionControls,
                )
            }
        }
        state.sessionControls?.let { panel ->
            if (showComposerModels) {
                app.hermes.companion.settings.ComposerModelBottomSheet(panel, onSetSessionSetting, onSessionControls,
                    { showComposerModels = false; onDismissSessionControls() }, initialSection = composerSection)
            } else app.hermes.companion.settings.SessionControlsBottomSheet(panel, onSessionControls, onSetSessionSetting,
                onRedirectSession, onNativeCommand, onDismissSessionControls)
        }
        state.contextPanel?.let { panel ->
            app.hermes.companion.settings.SessionContextBottomSheet(panel, onSessionContext, onDismissSessionContext)
        }
        if (showMoreSheet) {
            NavigationMoreSheet(state, { tab ->
                onTab(tab)
            }, { showSettingsSheet = true }, { showMoreSheet = false }, onAppearance = { showAppearance = true }, onConnections = onBackendConnections)
        }
        if (showProfileSheet) {
            ProfileBottomSheet(
                profiles = state.profiles,
                activeProfileId = state.activeProfileId,
                onSelect = { id ->
                    showProfileSheet = false
                    if (id != state.activeProfileId) changeConversation { onSelectProfile(id) }
                },
                onOpenAll = {
                    showProfileSheet = false
                    onTab(MainTab.PROFILES)
                },
                onDismiss = { showProfileSheet = false },
                hostName = state.hostName, switching = state.sessionsLoading || state.loading,
                onOpenDashboard = state.origin?.let { origin -> { runCatching { uriHandler.openUri(origin) } } },
            )
        }
        if (showModelSheet) {
            ModelBottomSheet(
                modelCatalog = state.modelCatalog,
                currentModel = state.modelOverride,
                profiles = state.profiles,
                loading = state.modelLoading,
                onSelectModel = { model, provider ->
                    onSwitchModel(model, provider)
                },
                onDismiss = { showModelSheet = false },
            )
        }
        if (state.roomCreateOpen) {
            RoomCreateSheet(
                profiles = state.profiles,
                onCreate = onCreateRoom,
                onDismiss = onDismissRoomCreate,
                error = state.error,
                peers = state.peers,
                peerProfiles = state.peerProfiles,
                peersLoading = state.peersLoading,
                hostName = state.hostName,
            )
        }
        if (showAppearance) {
            app.hermes.companion.settings.AppearanceDestination { showAppearance = false }
        }
        if (showSettingsSheet) {
            SettingsBottomSheet(
                onAppearance = { showSettingsSheet = false; showAppearance = true },
                state = state,
                onSelectProfile = onSelectProfile,
                onSwitchModel = onSwitchModel,
                onOpenModelPicker = {
                    showSettingsSheet = false
                    showModelSheet = true
                },
                onTab = { tab ->
                    showSettingsSheet = false
                    onTab(tab)
                },
                onSpeechChoice = onSpeechChoice,
                speechModel = speechModel,
                onRefreshVoiceSettings = onRefreshVoiceSettings, onSaveVoiceSettings = onSaveVoiceSettings, onVoicePacing = onVoicePacing, onLoadVoiceOptions = onLoadVoiceOptions,
                onToggleStay = onToggleStay,
                onToggleKeepA11y = onToggleKeepA11y,
                onNtfyTopicChange = onNtfyTopicChange,
                onSaveNtfy = onSaveNtfy,
                onDisconnect = onDisconnect,
                onDismiss = { showSettingsSheet = false },
            )
        }
        state.pendingDeepLink?.let { req ->
            DeepLinkStrip(req, {
                if (WakeNavigationPolicy.requiresVoiceConfirmation(state, req)) changeConversation(onConfirmDeepLink)
                else onConfirmDeepLink()
            }, onDismissDeepLink)
            Hairline()
        }
        state.pendingPairLink?.let { req ->
            PairLinkStrip(req, onConfirmPairLink, onDismissPairLink)
            Hairline()
        }
        state.voiceNotice?.let { notice ->
            StatusStrip(
                text = notice,
                tone = CompanionColor.Signal,
                actionLabel = "Dismiss",
                onAction = onDismissVoiceNotice,
                secondaryActionLabel = if (state.voiceNoticeRetryAvailable) "Retry" else null,
                onSecondaryAction = onRetryReadAloud,
                modifier = Modifier.testTag("voice.notice"),
            )
            Hairline()
        }
        // Tabs without an error slot of their own surface host failures here (threads/chat/device have one).
        val ownsError = inChat || state.tab == MainTab.THREADS || state.tab == MainTab.DEVICE
        if (!state.error.isNullOrBlank() && !ownsError && !state.loading) {
            StatusStrip(
                text = state.error,
                actionLabel = "Dismiss",
                onAction = onDismissError,
                modifier = Modifier.testTag("shell.error"),
            )
            Hairline()
        }
        // Chat composers own their bottom insets; browsing destinations use the shell's IME padding.
        val wideNavigation = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp >= 600 && !inAnyChat && !imeVisible
        Row(Modifier.weight(1f).fillMaxWidth()) {
        if (wideNavigation) AppNavigationRail(state, onTab, { showMoreSheet = true }, openVoice)
        val body = Modifier.weight(1f).fillMaxHeight()
        if (state.loading) {
            // Host switch / reconnect: never paint the old host's threads under the new host's name.
            SwitchingPane(
                hostName = state.hostName,
                origin = state.originInput,
                modifier = body,
            )
        } else if (inChat) {
            ChatScreen(
                nativeCommands = if (state.nativeCommandsOwner?.let { it.origin == state.origin && it.profile == state.activeProfileId && it.session == state.openSessionId } == true) state.nativeCommands else emptyList(),
                messages = state.messages,
                draft = state.draft,
                streaming = state.streaming,
                submitting = state.submitting,
                creatingThread = state.creatingThread,
                onRetryMessage = onRetryMessage,
                error = state.error,
                approval = state.approval,
                approvalBusy = state.approval != null && state.approvalSubmittingRequestId == state.approval.requestId,
                onDraftChange = onDraftChange,
                onSend = onSend,
                onInterrupt = onInterrupt,
                onApproval = onApproval,
                hasMoreOlder = state.historyHasMore,
                loadingOlder = state.historyLoading,
                onLoadOlder = onLoadOlder,
                rewindTargetId = state.rewindTargetId,
                onRewind = if (state.inRoom) null else onRewind,
                onCancelRewind = onCancelRewind,
                onRegenerate = if (state.inRoom) null else onRegenerate,
                isListeningVoice = state.isListeningVoice,
                onReadAloud = onReadAloud,
                readAloudMessageId = state.readAloudMessageId,
                onVoiceClick = onVoiceClick,
                onVoiceLongClick = openVoice,
                compactComposer = compactTyping,
                composerBottomControls = if (state.isVoiceStreamActive) ({
                    Box(Modifier.background(CompanionColor.Void)) {
                        VoiceDock(state, openVoice, onToggleVoiceMicrophone, onStopVoiceStream, compact = compactTyping, routes = audioRoutes)
                    }
                }) else null,
                loading = state.transcriptLoading,
                historySource = state.historySource,
                onRetryHistory = { state.openSession?.let(onOpenSession) },
                modelOverride = state.modelOverride,
                modelCatalog = state.modelCatalog,
                onSwitchModel = onSwitchModel,
                onOpenModelPicker = {
                    if (app.hermes.companion.domain.DraftThread.isPersisted(state.openSessionId)) {
                        composerSection = app.hermes.companion.settings.ComposerSettingsSection.MODEL
                        showComposerModels = true
                        onSessionControls()
                    }
                },
                reasoningLabel = reasoningChipLabel(state),
                onOpenReasoningPicker = {
                    if (app.hermes.companion.domain.DraftThread.isPersisted(state.openSessionId)) {
                        composerSection = app.hermes.companion.settings.ComposerSettingsSection.REASONING
                        showComposerModels = true
                        onSessionControls()
                    }
                },
                pendingAttachments = state.pendingAttachments,
                attachOpen = state.attachOpen,
                onToggleAttach = onToggleAttach,
                onPickPhoto = onPickPhoto,
                onPickCamera = onPickCamera,
                onPickVideo = onPickVideo,
                onPickFile = onPickFile,
                onRemoveAttachment = onRemoveAttachment,
                onOpenMedia = onOpenMedia,
                onFetchMedia = onFetchMedia,
                threadId = state.openRoomId ?: state.openSessionId,
                participants = state.openRoom?.participants.orEmpty(),
                pendingSpeaker = state.roomSpeaking,
                onMention = onMention,
                profiles = state.chatProfiles,
                assistantName = state.openRoom?.title ?: state.chatAgentName,
                room = state.openRoom,
                roomCandidates = roomCandidates(state),
                onRoomPause = onRoomPause,
                onRoomContinue = onRoomContinue,
                onRoomSummarize = onRoomSummarize,
                onRoomAddParticipant = onRoomAddParticipant,
                onRoomRemoveParticipant = onRoomRemoveParticipant,
                onRoomRename = onRoomRename,
                onArm = onArm,
                onDisarm = onDisarm,
                modifier = body,
            )
        } else {
            when (state.tab) {
                MainTab.BOTS -> BotsScreen(state.botMode, state.hostName,
                    onRefresh = botActions.refresh, onOpenBot = { changeConversation { botActions.openBot(it) } },
                    onSaveBot = botActions.saveBot, onCreateGroup = botActions.createGroup,
                    onOpenGroup = botActions.openGroup, onCloseGroup = botActions.closeGroup,
                    onDraft = botActions.draft, onSend = botActions.send, onReply = botActions.reply,
                    onMention = botActions.mention, onRename = botActions.rename, onStop = botActions.stop,
                    onDisband = botActions.disband, onApprove = botActions.approve, onRetry = botActions.retry,
                    onRecover = botActions.recover, onSchedules = { onTab(MainTab.REMINDERS) },
                    onGateways = { onTab(MainTab.GATEWAY) }, modifier = body,
                    composerBottomControls = if (state.isVoiceStreamActive) ({
                        VoiceDock(state, openVoice, onToggleVoiceMicrophone, onStopVoiceStream, compact = compactTyping, routes = audioRoutes)
                    }) else null,
                    onProfiles = { showProfileSheet = true }, profilesEnabled = state.origin != null && !state.loading,
                    onHostSwitch = { showHostSheet = true }, onSettings = { showSettingsSheet = true }, onConnections = onBackendConnections,
                    onChats = { onTab(MainTab.THREADS) },
                    editRequest = botEditRequest, onEditRequestHandled = { botEditRequest = null },
                    context = {
                        HeaderContext(connectionStatus(state), state.hostName.ifBlank { state.origin.orEmpty().substringAfter("://") },
                            state.chatAgentName, { showHostSheet = true }, { showProfileSheet = true },
                            agentEnabled = state.origin != null && !state.loading)
                    })
                MainTab.THREADS -> ThreadsScreen(
                    showToolbar = false,
                    searchVisible = threadSearch,
                    sessions = state.visibleSessions,
                    displayTitle = state::chatTitle,
                    loading = state.sessionsLoading,
                    error = state.error,
                    activeProfileId = state.activeProfileId,
                    activeProfileName = state.activeProfileId?.let { app.hermes.companion.domain.ChatNames.agent(it, state.chatProfiles) },
                    sort = state.threadSort,
                    onSort = onThreadSort,
                    showArchived = state.showArchived,
                    onToggleArchived = onToggleArchived,
                    onRefresh = onRetrySessions,
                    pendingDelete = state.pendingDelete,
                    rooms = state.rooms,
                    roomsAvailable = state.companionAvailability == app.hermes.companion.model.CompanionAvailability.AVAILABLE,
                    roomsLoading = state.roomsLoading,
                    roomsError = state.roomsError,
                    unreadRooms = state.unreadRooms,
                    onOpenRoom = { room -> changeConversation { onOpenRoom(room) } },
                    onNewRoom = { changeConversation(onNewRoom) },
                    onDeleteRoom = onDeleteRoom,
                    onOpen = { session ->
                        if (session.id == state.openSessionId && state.isVoiceStreamActive) onReturnToVoiceConversation()
                        else changeConversation { onOpenSession(session) }
                    },
                    onNew = { changeConversation(onNewThread) },
                    hasLocalDraft = state.hasLocalDraft,
                    onResumeLocalDraft = { changeConversation(onResumeLocalDraft) },
                    onRetry = onRetrySessions,
                    onDeleteRequest = onRequestDelete,
                    onConfirmDelete = onConfirmDelete,
                    onCancelDelete = onCancelDelete,
                    modifier = body,
                )
                MainTab.CONSOLE -> AgentConsoleScreen(
                    sessions = state.agentSessions,
                    tools = state.agentTools,
                    tmux = state.agentTmux,
                    defaultCwd = state.agentDefaultCwd,
                    sessionsLoading = state.agentSessionsLoading,
                    toolsLoading = state.agentToolsLoading,
                    starting = state.agentStarting,
                    newOpen = state.agentNewOpen,
                    openSession = state.openAgent,
                    pane = state.agentPane,
                    paneLoading = state.agentPaneLoading,
                    cols = state.agentCols,
                    input = state.agentInput,
                    error = state.agentError,
                    transcript = state.agentTranscript,
                    dirs = state.agentDirs,
                    dirsLoading = state.agentDirsLoading,
                    dirsError = state.agentDirsError,
                    onBrowse = onAgentBrowse,
                    onSubmit = onAgentSubmit,
                    onApprove = onAgentApprove,
                    onRefresh = onAgentRefresh,
                    onToggleNew = onAgentToggleNew,
                    onStart = onAgentStart,
                    onOpen = onAgentOpen,
                    onClose = onAgentClose,
                    onInput = onAgentInput,
                    onSendText = onAgentSendText,
                    onKey = onAgentKey,
                    onKill = onAgentKill,
                    onForget = onAgentForget,
                    onCols = onAgentCols,
                    quickShell = {
                        ConsoleScreen(
                            logs = state.terminalLogs,
                            isExecuting = state.terminalExecuting,
                            onExecute = onExecuteTerminal,
                            onClear = onClearTerminal,
                        )
                    },
                    modifier = body,
                )
                MainTab.REVIEW -> CodeReviewScreen(
                    status = state.gitStatus,
                    diff = state.gitDiff,
                    selectedFile = state.gitSelectedFile,
                    isLoading = state.gitLoading,
                    error = state.gitError,
                    onRefresh = onRefreshGit,
                    onSelectFile = onSelectGitFile,
                    onCloseDiff = onCloseGitDiff,
                    onStageFile = onStageGitFile,
                    onCommit = onCommitGit,
                    modifier = body,
                )
                MainTab.REMINDERS -> RemindersScreen(
                    jobs = state.cronJobs,
                    isLoading = state.cronLoading,
                    error = state.cronError,
                    onRefresh = onRefreshCron,
                    onTriggerJob = onTriggerCron,
                    onToggleJob = onToggleCron,
                    onDeleteJob = onDeleteCron,
                    deleteFailure = state.cronDeleteFailure,
                    onStartChat = { onTab(MainTab.THREADS) },
                    modifier = body,
                )
                MainTab.PROFILES -> ProfilesScreen(
                    profiles = state.profiles,
                    activeId = state.activeProfileId,
                    onSelect = { id -> if (id != state.activeProfileId) changeConversation { onSelectProfile(id) } },
                    switching = state.sessionsLoading,
                    hostName = state.hostName,
                    onOpenDashboard = state.origin?.let { origin -> { runCatching { uriHandler.openUri(origin) } } },
                    modifier = body,
                )
                MainTab.GATEWAY -> GatewayScreen(
                    relayHealth = state.relayHealth, relayHealthChecking = state.relayHealthLoading, connectionModeBusy = state.connectionModeBusy,
                    connectionModeError = state.connectionModeError, onConnectionMode = onConnectionMode,
                    paired = state.pairingPhase == app.hermes.companion.model.PairingPhase.PAIRED,
                    status = state.status,
                    hud = state.hud,
                    nativeChatConnected = state.gatewayHello != null,
                    companionAvailability = state.companionAvailability,
                    notifyGranted = state.notifyGranted,
                    onEnableNotify = onEnableNotify,
                    phoneStreamEnabled = state.notifStreamEnabled,
                    onOpenChats = { onTab(MainTab.THREADS) },
                    onOpenDevice = { onTab(MainTab.DEVICE) },
                    nativeVoiceStatus = state.nativeVoiceStatus,
                    hostMetrics = state.hostMetrics,
                    modelCatalog = state.modelCatalog,
                    modelOverride = state.modelOverride,
                    savedGateways = state.savedGateways,
                    hostHealth = state.hostHealth,
                    hermesUpdates = state.hostUpdates,
                    updateBusyReason = when {
                        state.isVoiceStreamActive -> "A voice call is running"
                        state.streaming -> "A chat is replying"
                        state.externalHandsArmed || state.arm != DeviceArm.DISARMED -> "Hands is controlling this phone"
                        else -> null
                    },
                    updateActions = hermesUpdate,
                    ntfyTopic = state.ntfyTopic,
                    stayConnected = state.stayConnected,
                    onNtfyTopicChange = onNtfyTopicChange,
                    onSaveNtfy = onSaveNtfy,
                    onToggleStay = onToggleStay,
                    onSwitchModel = onSwitchModel,
                    onOpenModelPicker = { showModelSheet = true },
                    onSelectGateway = { host -> changeConversation { onSelectGateway(host) } },
                    onAddGateway = onAddGateway,
                    hostLoading = state.hostLoading,
                    modelLoading = state.modelLoading,
                    switchingOrigin = if (state.loading) state.originInput else null,
                    peers = state.peers,
                    peersLoading = state.peersLoading,
                    peerLinking = state.peerLinking,
                    onLinkHost = onLinkHost,
                    onUnlinkPeer = onUnlinkPeer,
                    modifier = body,
                )
                MainTab.DEVICE -> DeviceScreen(
                    externalHands = state.externalHands,
                    externalHandsReachable = state.externalHandsReachable,
                    externalHandsArmed = state.externalHandsArmed,
                    externalHandsBackend = state.externalHandsBackend,
                    externalHandsTarget = state.externalHandsTarget,
                    externalHandsA11y = state.externalHandsA11y,
                    externalHandsPrivacy = state.externalHandsPrivacy,
                    externalHandsError = state.externalHandsError,
                    externalHandsControlUnknown = state.externalHandsControlUnknown,
                    externalHandsLastKnownOn = state.externalHandsLastKnownOn,
                    externalHandsLastSeenMinutes = state.externalHandsLastSeenAtMs?.let { ((System.currentTimeMillis() - it) / 60_000L).coerceAtLeast(0) },
                    onConnectHands = onConnectHands, onDisconnectHands = onDisconnectHands, onOpenHands = onOpenHands,
                    onOpenHandsRecorder = onOpenHandsRecorder,
                    transcriptForwardingAvailable = false,
                    handsInstalled = handsInstalled, onCheckHandsInstalled = onCheckHandsInstalled,
                    relayHealth = state.relayHealth, relayHealthChecking = state.relayHealthLoading, connectionModeBusy = state.connectionModeBusy,
                    connectionModeError = state.connectionModeError, onConnectionMode = onConnectionMode,
                    phase = state.pairingPhase,
                    code = state.pairingCode,
                    deviceId = state.deviceId,
                    deviceLabel = state.deviceLabel,
                    deviceProfileId = state.deviceProfileId,
                    chatAgentId = state.activeProfileId,
                    error = state.error,
                    laneOpen = state.deviceLane,
                    a11yBound = state.a11yBound,
                    a11yListed = state.a11yListed,
                    a11yOffRequested = state.a11yOffRequested,
                    onDisableA11y = onDisableA11y,
                    overlayGranted = state.overlayGranted,
                    notifyGranted = state.notifyGranted,
                    foregroundApp = state.foregroundApp,
                    lastAudit = state.lastAudit,
                    arm = state.arm,
                    armPending = state.armPending,
                    automaticA11y = state.keepA11yAvailable,
                    awakeOnVoice = state.awakeOnVoice,
                    lockedAccess = state.lockedAccess,
                    biometricLock = state.biometricLock,
                    onPair = onPair,
                    onRepair = onRepairPair,
                    onApprove = onApprovePair,
                    onCancel = onCancelPair,
                    onRevoke = onRevokePair,
                    onArm = onArm,
                    onDisarm = onDisarm,
                    onEnableA11y = onEnableA11y,
                    onEnableOverlay = onEnableOverlay,
                    onEnableNotify = onEnableNotify,
                    smsReadGranted = smsReadGranted,
                    smsPermissionCanRequest = smsPermissionCanRequest,
                    smsPermissionMessage = smsPermissionMessage,
                    onRequestSmsPermission = onRequestSmsPermission,
                    onOpenSmsSettings = onOpenSmsSettings,
                    privateEntryActive = privateEntryActive,
                    onOpenPrivateEntry = onOpenPrivateEntry,
                    onEnableNls = onEnableNls,
                    onToggleNotifStream = onToggleNotifStream,
                    onPickStreamOrigin = onPickStreamOrigin,
                    onPickStreamProfile = onPickStreamProfile,
                    nlsBound = state.nlsBound,
                    notifStreamEnabled = state.notifStreamEnabled,
                    notifStreamApps = state.notifStreamApps,
                    notifStreamContent = state.notifStreamContent,
                    notifStreamRetentionMinutes = state.notifStreamRetentionMinutes,
                    onSetStreamRetention = onSetStreamRetention,
                    notifStreamCalls = state.notifStreamCalls,
                    notifStreamDelivery = state.notifStreamDelivery,
                    onSetStreamApp = onSetStreamApp,
                    onSetStreamContent = onSetStreamContent,
                    onToggleStreamCalls = onToggleStreamCalls,
                    notifStreamOrigin = state.notifStreamOrigin,
                    notifStreamProfile = state.notifStreamProfile,
                    transcriptStreamEnabled = state.transcriptStreamEnabled,
                    transcriptStreamOrigin = state.transcriptStreamOrigin,
                    transcriptStreamProfile = state.transcriptStreamProfile,
                    transcriptStreamDelivery = state.transcriptStreamDelivery,
                    transcriptStreamDetail = state.transcriptStreamDetail,
                    transcriptStreamIncludeCalls = state.transcriptStreamIncludeCalls,
                    transcriptStreamRetentionHours = state.transcriptStreamRetentionHours,
                    transcriptStreamPaused = state.transcriptStreamPaused,
                    onToggleTranscriptStream = onToggleTranscriptStream,
                    onPickTranscriptOrigin = onPickTranscriptOrigin,
                    onPickTranscriptProfile = onPickTranscriptProfile,
                    profilesForTranscriptStream = if (app.hermes.companion.domain.WakePolicy.topicOwnerKey(state.origin.orEmpty()) == app.hermes.companion.domain.WakePolicy.topicOwnerKey(state.transcriptStreamOrigin.orEmpty())) state.profiles.map { it.id } else emptyList(),
                    pairedHosts = state.pairedHosts,
                    profilesForStream = if (app.hermes.companion.domain.WakePolicy.topicOwnerKey(state.origin.orEmpty()) == app.hermes.companion.domain.WakePolicy.topicOwnerKey(state.notifStreamOrigin.orEmpty())) state.profiles.map { it.id } else emptyList(),
                    onToggleAwakeOnVoice = onToggleAwakeOnVoice,
                    onToggleLockedAccess = onToggleLockedAccess,
                    onToggleBiometricLock = onToggleBiometricLock,
                    protectedCustom = state.protectedCustom,
                    protectedDefaults = DeviceLanePolicy.PROTECTED_PACKAGES.size,
                    streamMuteDefaults = NotificationStreamPolicy.STREAM_SUPPRESS_PACKAGES.size,
                    protectedError = state.protectedError,
                    onAddProtected = onAddProtected,
                    onRemoveProtected = onRemoveProtected,
                    onRenameDevice = onRenameDevice,
                    modifier = body,
                )
            }
        }
        }
        // In chat the dock shares the composer's single inset, so it also clears the keyboard.
        if (state.isVoiceStreamActive && !inAnyChat) VoiceDock(state, openVoice, onToggleVoiceMicrophone, onStopVoiceStream, compact = compactTyping, routes = audioRoutes)
        if (!imeVisible && !inAnyChat && !wideNavigation) {
            AppNavigationBar(state, inChat, onTab, { showMoreSheet = true }, openVoice, onDictate = {
                if (!state.inRoom && !state.loading && !state.creatingThread && state.openSessionId != null && state.activeProfileId != null) {
                    onReturnToVoiceConversation(); onVoiceClick()
                } else showVoiceStart = true
            })
        }
    }
    if (showVoiceControls && state.isVoiceStreamActive) VoiceControlsSheet(state,
        onDismiss = { showVoiceControls = false }, onMute = onToggleVoiceMicrophone,
        routes = audioRoutes, onInterrupt = onStopVoicePlayback, onStop = { showVoiceControls = false; onStopVoiceStream() },
        onConversation = { showVoiceControls = false; onReturnToVoiceConversation() })
    }
}

/** Inline profile switcher dropped from the header glyph: one chip per profile, `ALL ▸` opens the tab. */
@Composable
private fun ProfilePicker(state: CompanionState, onSelect: (String) -> Unit, onOpenAll: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()

            .horizontalScroll(rememberScrollState())
            .padding(horizontal = CompanionSpace.Page, vertical = CompanionSpace.Sm)
            .testTag("header.profile.picker"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Md),
    ) {
        state.profiles.forEach { profile ->
            val selected = profile.id == state.activeProfileId
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Xs),
                modifier = Modifier
                    .testTag("header.profile.${profile.id}")
                    .heightIn(min = 48.dp).clickable { onSelect(profile.id) }
                    .padding(vertical = CompanionSpace.Xs),
            ) {
                app.hermes.companion.design.IdentityAvatar(profile.id, profile.displayName, size = 28.dp)
                Text(
                    text = profile.displayName,
                    style = CompanionType.Caption.copy(
                        color = if (selected) CompanionColor.Signal else CompanionColor.TextDim,
                    ),
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
        Spacer(Modifier.weight(1f))
        ActionText(
            text = "All profiles",
            style = CompanionType.Caption.copy(color = CompanionColor.Signal),
            modifier = Modifier
                .testTag("header.profile.all")
                .heightIn(min = 48.dp).clickable(onClick = onOpenAll)
                .padding(CompanionSpace.Xs),
        )
    }
}

/** External deep link wants to switch profile / open a session. Nothing moves until the user says so. */
@Composable
private fun DeepLinkStrip(req: DeepLinkRequest, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val stripShape = RoundedCornerShape(12.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = CompanionSpace.Page, vertical = CompanionSpace.Xs)
            .clip(stripShape)
            .border(CompanionSpace.Hairline, CompanionColor.Warn.copy(alpha = 0.5f), stripShape)

            .padding(horizontal = CompanionSpace.Lg, vertical = CompanionSpace.Sm)
            .testTag("deeplink.strip"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Md),
    ) {
        Text(
            text = if (req.origin.isBlank()) "Open chat ${req.sessionId} with ${req.profileId}?"
            else "Open chat ${req.sessionId} with ${req.profileId} on ${req.origin.substringAfter("://")}?",
            style = CompanionType.Caption.copy(color = CompanionColor.Warn),
            // Which chat and which host: the part the person is confirming, so it wraps instead of being cut off.
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        ActionText(
            text = "Open",
            style = CompanionType.Caption.copy(color = CompanionColor.Signal, fontWeight = FontWeight.Bold),
            modifier = Modifier.testTag("deeplink.open").heightIn(min = 48.dp).clickable(onClick = onConfirm).padding(CompanionSpace.Xs),
        )
        ActionText(
            text = "Dismiss",
            style = CompanionType.Caption.copy(color = CompanionColor.TextMute),
            modifier = Modifier.testTag("deeplink.dismiss").heightIn(min = 48.dp).clickable(onClick = onDismiss).padding(CompanionSpace.Xs),
        )
    }
}

/** External pair link: pairing gives that host a device-control lane, so the user must confirm who it is. */
@Composable
private fun PairLinkStrip(
    req: PairDeepLink,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val stripShape = RoundedCornerShape(12.dp)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = CompanionSpace.Page, vertical = CompanionSpace.Xs)
            .clip(stripShape)
            .border(CompanionSpace.Hairline, CompanionColor.Warn.copy(alpha = 0.5f), stripShape)

            .padding(horizontal = CompanionSpace.Lg, vertical = CompanionSpace.Sm)
            .testTag("pairlink.strip"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Md),
    ) {
        Text(
            text = "Pair this phone with ${req.origin.substringAfter("://")} (${req.profile})?",
            style = CompanionType.Caption.copy(color = CompanionColor.Warn),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        ActionText(
            text = "Pair",
            style = CompanionType.Caption.copy(color = CompanionColor.Signal, fontWeight = FontWeight.Bold),
            modifier = Modifier.testTag("pairlink.pair").heightIn(min = 48.dp).clickable(onClick = onConfirm).padding(CompanionSpace.Xs),
        )
        ActionText(
            text = "Dismiss",
            style = CompanionType.Caption.copy(color = CompanionColor.TextMute),
            modifier = Modifier.testTag("pairlink.dismiss").heightIn(min = 48.dp).clickable(onClick = onDismiss).padding(CompanionSpace.Xs),
        )
    }
}

@Composable
private fun Header(
    state: CompanionState, inChat: Boolean, onCloseChat: () -> Unit,
    onOpenSettings: () -> Unit = {}, onSessionActions: () -> Unit = {},
    onNewRoom: () -> Unit = {}, onNewChat: () -> Unit = {},
    onHost: () -> Unit = {}, onAgent: () -> Unit = {},
    onBackendConnections: () -> Unit = {},
    compact: Boolean = false,
    searchOpen: Boolean = false, onSearch: () -> Unit = {},
    onNewSession: () -> Unit = {},
    /** The bot behind the open chat (when it is a native bot), so its chat menu can offer Edit bot. */
    editableBot: String? = null, onEditBot: (String) -> Unit = {},
) {
    var options by remember { mutableStateOf(false) }
    var newMenu by remember { mutableStateOf(false) }
    LaunchedEffect(inChat, state.tab) { options = false }
    val title = when {
        inChat -> state.openRoom?.title ?: state.openSession?.let(state::chatTitle) ?: "Chat"
        state.tab == MainTab.THREADS -> "Chats"
        state.tab == MainTab.CONSOLE -> state.openAgent?.let { it.title.ifBlank { it.id } } ?: "Coding sessions"
        state.tab == MainTab.REVIEW -> "Code review"
        state.tab == MainTab.REMINDERS -> "Schedules"
        state.tab == MainTab.PROFILES -> "Profiles"
        state.tab == MainTab.GATEWAY -> "Hermes hosts"
        else -> "Device"
    }
    // Who the chat is with: the room's group mark, or the active bot's identity tint.
    val avatarId = state.openRoom?.id ?: state.openSession?.profileId?.ifBlank { null } ?: state.activeProfileId ?: title
    val chatAvatar: @Composable () -> Unit = {
        app.hermes.companion.design.IdentityAvatar(avatarId, if (state.inRoom) title else state.chatAgentName.ifBlank { title },
            Modifier.padding(end = CompanionSpace.Md), size = 28.dp, group = state.inRoom)
    }
    if (compact && inChat) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            androidx.compose.material3.IconButton(onClick = onCloseChat, modifier = Modifier.testTag("chat.back").semantics { contentDescription = "Back to chats" }) {
                app.hermes.companion.design.ControlIcon(app.hermes.companion.design.ControlGlyph.BACK)
            }
            chatAvatar()
            Text(title, style = CompanionType.BarTitle, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).testTag("header.session.actions"))
        }
        return
    }
    val host = state.hostName.ifBlank { state.origin.orEmpty().substringAfter("://") }
    val profile = state.chatAgentName
    // 1:1 chats carry no host subtitle; rooms say how many bots take part, drafts say they are unsaved.
    val roomSize = state.openRoom?.participants?.size ?: 0
    val subtitle = when {
        !inChat -> ""
        state.openSession?.let(DraftThread::isDraft) == true -> "Draft · saved when you send"
        state.inRoom && roomSize > 0 -> if (roomSize == 1) "1 bot" else "$roomSize bots"
        else -> ""
    }
    app.hermes.companion.design.PageToolbar(title, subtitle, compactTitle = inChat,
        titleModifier = if (inChat) Modifier.testTag("header.session.actions") else Modifier,
        onTitleClick = if (inChat && !state.inRoom && app.hermes.companion.domain.DraftThread.isPersisted(state.openSessionId)) onSessionActions else null,
        context = if (inChat) null else ({
            HeaderContext(connectionStatus(state), host, profile, onHost, onAgent,
                agentEnabled = state.origin != null && !state.loading)
        }),
        leading = if (!inChat) null else ({
            androidx.compose.material3.IconButton(onClick = onCloseChat, modifier = Modifier.testTag("chat.back").semantics { contentDescription = "Back to chats" }) {
                app.hermes.companion.design.ControlIcon(app.hermes.companion.design.ControlGlyph.BACK)
            }
            chatAvatar()
        }), actions = {
            if (inChat) ProfileSwitchAction(onAgent, state.origin != null && !state.loading)
            if (!inChat && state.tab == MainTab.THREADS) {
                androidx.compose.material3.IconButton(onClick = onSearch, modifier = Modifier.size(48.dp).testTag("threads.search.toggle")
                    .semantics { contentDescription = if (searchOpen) "Close search" else "Search conversations" }) {
                    app.hermes.companion.design.StudioSymbol("search", color = CompanionColor.Text)
                }
                val canCreate = !state.loading && !state.creatingThread && state.activeProfileId != null
                val roomsAvailable = state.companionAvailability == app.hermes.companion.model.CompanionAvailability.AVAILABLE
                // "+" starts a chat; when agent rooms exist it offers both, so New agent room needs no page menu.
                Box {
                    androidx.compose.material3.IconButton(onClick = { if (roomsAvailable) newMenu = true else onNewChat() },
                        enabled = canCreate || roomsAvailable,
                        modifier = Modifier.testTag("threads.new").semantics { contentDescription = if (roomsAvailable) "New chat or room" else "New chat" }) {
                        app.hermes.companion.design.ControlIcon(app.hermes.companion.design.ControlGlyph.PLUS)
                    }
                    androidx.compose.material3.DropdownMenu(newMenu, { newMenu = false }, containerColor = CompanionColor.VoidElevated) {
                        DropdownMenuItem(text = { Text("New chat") }, onClick = { newMenu = false; onNewChat() }, enabled = canCreate,
                            modifier = Modifier.testTag("threads.new.chat"))
                        DropdownMenuItem(text = { Text("New agent room") }, onClick = { newMenu = false; onNewRoom() },
                            modifier = Modifier.testTag("threads.newroom"))
                    }
                }
            }
            if (!inChat && state.tab == MainTab.CONSOLE && state.openAgent == null)
                androidx.compose.material3.IconButton(onClick = onNewSession,
                    modifier = Modifier.testTag("agents.new").semantics { contentDescription = "New session" }) {
                    app.hermes.companion.design.ControlIcon(app.hermes.companion.design.ControlGlyph.PLUS)
                }
            // Main pages carry no page menu: refresh is a pull, and hosts, connections and settings live
            // in the header chips and More. Only an open chat keeps its menu.
            if (inChat) Box {
                androidx.compose.material3.IconButton(onClick = { options = true }, modifier = Modifier.testTag("header.options").semantics { contentDescription = "Chat options" }) {
                    app.hermes.companion.design.ControlIcon(app.hermes.companion.design.ControlGlyph.MORE)
                }
                androidx.compose.material3.DropdownMenu(options, { options = false }, containerColor = CompanionColor.VoidElevated) {
                    if (!state.inRoom && app.hermes.companion.domain.DraftThread.isPersisted(state.openSessionId))
                        DropdownMenuItem(text = { Text("Chat details") }, onClick = { options = false; onSessionActions() }, modifier = Modifier.testTag("header.session.menu"))
                    androidx.compose.material3.DropdownMenuItem(text = { Text("Connections") }, onClick = { options = false; onBackendConnections() }, modifier = Modifier.testTag("header.connections"))
                    editableBot?.let { id ->
                        DropdownMenuItem(text = { Text("Edit bot") }, onClick = { options = false; onEditBot(id) }, modifier = Modifier.testTag("header.editbot"))
                    }
                    DropdownMenuItem(text = { Text("New chat") }, onClick = { options = false; onNewChat() },
                        enabled = !state.loading && !state.creatingThread && state.activeProfileId != null, modifier = Modifier.testTag("header.newchat"))
                    androidx.compose.material3.DropdownMenuItem(text = { Text("Switch host") }, onClick = { options = false; onHost() }, modifier = Modifier.testTag("context.host"))
                    androidx.compose.material3.DropdownMenuItem(text = { Text("Settings") }, onClick = { options = false; onOpenSettings() }, modifier = Modifier.testTag("header.settings"))
                }
            }
        })
}

/** Profiles (local and on linked peers) that are not yet in the open room, as (participant id, label). */
internal fun roomCandidates(state: CompanionState): List<Pair<String, String>> {
    val room = state.openRoom ?: return emptyList()
    val present = room.participants.map { it.id }.toSet()
    val local = state.profiles.map { it.id to it.displayName.ifBlank { it.id } }
    val remote = state.peerProfiles.flatMap { (peer, profiles) -> profiles.map { "${it.id}@$peer" to "${it.displayName.ifBlank { it.id }} · $peer" } }
    return (local + remote).filter { it.first !in present }
}

/**
 * One mono line under the chat title: when the thread started, how much is in it, where it came
 * from, whether it has ended. Drafts say so — a new thread is not on the host until the first send.
 */
internal fun threadMeta(session: SessionRef?, nowMs: Long = System.currentTimeMillis(), is24Hour: Boolean? = null): String {
    if (session == null) return ""
    if (DraftThread.isDraft(session)) return "draft · saved on first send"
    val parts = mutableListOf<String>()
    val created = SessionLists.createdKey(session)
    if (created > 0L) parts += "started ${ThreadTime.relative(created, nowMs, is24Hour = is24Hour)}"
    if (session.messageCount > 0) parts += "${session.messageCount} msgs"
    if (session.source.isNotBlank()) parts += session.source.lowercase()
    if (session.archived) parts += "Archived" else if (session.ended) parts += "Ended"
    return parts.joinToString(" · ")
}

/**
 * The composer's reasoning chip label for the open chat: "Medium", "Off", or "" (the chip's own
 * default) until Hermes reports this session's settings. Settings for another chat never leak in.
 */
internal fun reasoningChipLabel(state: CompanionState): String {
    val value = state.sessionControls?.takeIf { it.session.id == state.openSessionId }?.settings?.reasoning
        ?.trim()?.lowercase()?.ifBlank { null } ?: return ""
    return if (value in setOf("none", "off", "disabled")) "Off" else value.replaceFirstChar { it.titlecase() }
}

internal fun connectionStatus(state: CompanionState): ConnectionStatus = when {
    state.origin == null -> ConnectionStatus.OFFLINE
    state.loading -> ConnectionStatus.CONNECTING
    state.gatewayHello != null -> ConnectionStatus.CONNECTED
    state.hud.api == HudState.OFF -> ConnectionStatus.OFFLINE
    else -> ConnectionStatus.CONNECTING
}

