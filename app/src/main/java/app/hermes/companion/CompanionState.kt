package app.hermes.companion

import app.hermes.companion.console.TerminalLogEntry
import app.hermes.companion.domain.DraftThread
import app.hermes.companion.domain.HostHealth
import app.hermes.companion.domain.PairDeepLink
import app.hermes.companion.domain.ProfileScope
import app.hermes.companion.domain.Rooms
import app.hermes.companion.domain.SessionLists
import app.hermes.companion.domain.ThreadSort
import app.hermes.companion.domain.WakePing
import app.hermes.companion.domain.AgentTranscriptState
import app.hermes.companion.model.AgentDirListing
import app.hermes.companion.model.AgentPane
import app.hermes.companion.model.AgentSession
import app.hermes.companion.model.AgentTool
import app.hermes.companion.model.ApprovalPrompt
import app.hermes.companion.model.ChatAttachment
import app.hermes.companion.model.ChatMessage
import app.hermes.companion.model.CronJob
import app.hermes.companion.model.DashboardStatus
import app.hermes.companion.model.CompanionHealth
import app.hermes.companion.model.CompanionAvailability
import app.hermes.companion.model.DeviceArm
import app.hermes.companion.model.GatewayHello
import app.hermes.companion.model.GatewayHud
import app.hermes.companion.model.GitDiffSummary
import app.hermes.companion.model.GitStatus
import app.hermes.companion.model.HermesUpdateUi
import app.hermes.companion.model.HostMetrics
import app.hermes.companion.model.ModelCatalog
import app.hermes.companion.model.NativeVoiceStatus
import app.hermes.companion.model.PairingPhase
import app.hermes.companion.model.PeerLink
import app.hermes.companion.model.ProfileRef
import app.hermes.companion.model.RoomRef
import app.hermes.companion.model.GatewayChoice
import app.hermes.companion.model.SavedGateway
import app.hermes.companion.model.SessionRef

enum class MainTab { THREADS, CONSOLE, REVIEW, REMINDERS, PROFILES, BOTS, GATEWAY, DEVICE }

/** External `hermes-companion://open` request awaiting user confirmation (A7.10). */
data class DeepLinkRequest(val profileId: String, val sessionId: String, val origin: String = "", val roomId: String = "")

data class CompanionState(
    val originInput: String = "",
    val connectChoices: List<GatewayChoice> = emptyList(),
    val origin: String? = null,
    /** Gateway-book name of [origin] (bare host if unnamed). Shown in the header and every notification. */
    val hostName: String = "",
    val username: String = "",
    val password: String = "",
    val authRequired: Boolean = false,
    val loading: Boolean = false,
    /** Roster freshness and request ownership; distinct from connection [loading]. */
    val rosterLoad: app.hermes.companion.domain.LoadState = app.hermes.companion.domain.LoadState(),
    /** First history page in flight for the open thread. Cached tail still shown. */
    val transcriptLoading: Boolean = false,
    /** `rpc` or `rest` after the first history page lands (A18.8). */
    val historySource: String = "",
    val hostLoading: Boolean = false,
    val modelLoading: Boolean = false,
    val error: String? = null,
    val profiles: List<ProfileRef> = emptyList(),
    val botMode: BotModeState = BotModeState(),
    val activeProfileId: String? = null,
    val sessions: List<SessionRef> = emptyList(),
    /** Rail order (A18.9). Sticky per phone; applied in [visibleSessions]. */
    val threadSort: ThreadSort = ThreadSort.DEFAULT,
    /** Include host-archived threads (A18.12). Sticky; toggling refetches with `archived=include`. */
    val showArchived: Boolean = false,
    val tab: MainTab = MainTab.BOTS,
    /** Browsing modules or the chat list must not discard the live conversation. */
    val chatMinimized: Boolean = false,
    val openSessionId: String? = null,
    val openSessionRef: SessionRef? = null,
    val hasLocalDraft: Boolean = false,
    // Agent rooms (P21). A room and a thread are never open at the same time.
    val rooms: List<RoomRef> = emptyList(),
    val companionAvailability: CompanionAvailability = CompanionAvailability.UNKNOWN,
    val relayHealth: CompanionHealth? = null,
    /** The relay health check is in flight (drives the "Checking" spinner, nothing else). */
    val relayHealthLoading: Boolean = false,
    val connectionModeBusy: Boolean = false,
    val connectionModeError: String? = null,
    val roomsLoading: Boolean = false,
    val roomsError: String? = null,
    val openRoomId: String? = null,
    val openRoom: RoomRef? = null,
    /** Profile taking a turn right now in the open room. */
    val roomSpeaking: String? = null,
    val roomCreateOpen: Boolean = false,
    /** Last seen transcript seq per room id (unread dot on the ROOMS rail). */
    val roomSeen: Map<String, Int> = emptyMap(),
    /** Peer relays the active host can ask for turns (cross-host rooms). */
    val peers: List<PeerLink> = emptyList(),
    val peersLoading: Boolean = false,
    /** Profiles on each linked peer, by peer name (create sheet). */
    val peerProfiles: Map<String, List<ProfileRef>> = emptyMap(),
    /** Origin of a saved gateway a LINK HOSTS handshake is running against. */
    val peerLinking: String? = null,
    // Coding-agent sessions (P23).
    val agentTools: List<AgentTool> = emptyList(),
    val agentTmux: Boolean = true,
    val agentDefaultCwd: String = "",
    val agentToolsLoading: Boolean = false,
    val agentSessions: List<AgentSession> = emptyList(),
    val agentSessionsLoading: Boolean = false,
    val agentStarting: Boolean = false,
    val agentNewOpen: Boolean = false,
    val openAgentId: String? = null,
    val openAgent: AgentSession? = null,
    val agentPane: AgentPane = AgentPane(),
    val agentPaneLoading: Boolean = false,
    val agentCols: Int = 80,
    val agentInput: String = "",
    val agentError: String? = null,
    /** Directory picker in the NEW panel. */
    val agentDirs: AgentDirListing? = null,
    val agentDirsLoading: Boolean = false,
    val agentDirsError: String? = null,
    /** Structured (stream-json) session transcript while one is open. */
    val agentTranscript: AgentTranscriptState = AgentTranscriptState(),
    val messages: List<ChatMessage> = emptyList(),
    val nativeCommands: List<app.hermes.companion.model.NativeCommand> = emptyList(),
    val nativeCommandsOwner: app.hermes.companion.data.local.DraftOwner? = null,
    val sessionControls: SessionControlsPanel? = null,
    val draft: String = "",
    val streaming: Boolean = false,
    val submitting: Boolean = false,
    val creatingThread: Boolean = false,
    val sessionActionsBusy: Boolean = false,
    val contextPanel: SessionContextPanel? = null,
    /**
     * Session whose turn is streaming right now, if any. Survives [ChatSessionManager.closeChat]
     * so reopening the window can show the turn as still running.
     */
    val streamingSessionId: String? = null,
    val approval: ApprovalPrompt? = null,
    val approvalSubmittingRequestId: String? = null,
    val historyHasMore: Boolean = false,
    val historyLoading: Boolean = false,
    val rewindTargetId: String? = null,
    /** The operator's own draft, parked while an earlier turn is edited; restored on cancel or send. */
    val rewindDraftBackup: String? = null,
    val gatewayHello: GatewayHello? = null,
    val status: DashboardStatus? = null,
    val hud: GatewayHud = GatewayHud(),
    val pairingPhase: PairingPhase = PairingPhase.IDLE,
    val pairingCode: String = "",
    val deviceId: String? = null,
    val deviceLabel: String = "",
    val deviceProfileId: String? = null,
    val deviceLane: Boolean = false,
    val externalHands: Boolean = false,
    val externalHandsReachable: Boolean = false,
    val externalHandsArmed: Boolean = false,
    val externalHandsBackend: String = "",
    val externalHandsTarget: String = "",
    val externalHandsA11y: Boolean = false,
    val externalHandsPrivacy: Boolean = false,
    val externalHandsError: String? = null,
    val externalHandsControlUnknown: Boolean = false,
    /** Control the last time Hands answered: true on, false off, null never seen. */
    val externalHandsLastKnownOn: Boolean? = null,
    val externalHandsLastSeenAtMs: Long? = null,
    val a11yBound: Boolean = false,
    val a11yListed: Boolean? = null,
    val a11yOffRequested: Boolean = false,
    val overlayGranted: Boolean = false,
    val notifyGranted: Boolean = false,
    val foregroundApp: String = "",
    val lastAudit: String = "",
    val arm: DeviceArm = DeviceArm.DISARMED,
    val armPending: Boolean = false,
    val ntfyTopic: String = "",
    val stayConnected: Boolean = false,
    /** User opted in to re-enabling the Hands accessibility service (StickyStore.keepA11yOn). */
    val keepA11yOn: Boolean = false,
    /** WRITE_SECURE_SETTINGS is granted, so the keep-on option can work at all. */
    val keepA11yAvailable: Boolean = false,
    val lastWake: WakePing? = null,
    val hostMetrics: HostMetrics? = null,
    val modelCatalog: ModelCatalog? = null,
    val cronJobs: List<CronJob> = emptyList(),
    val cronLoading: Boolean = false,
    val cronError: String? = null,
    /** The last delete that did not go through, shown inside that schedule's detail sheet. */
    val cronDeleteFailure: CronDeleteFailure? = null,
    val gitStatus: GitStatus? = null,
    val gitDiff: GitDiffSummary? = null,
    val gitSelectedFile: String? = null,
    val gitLoading: Boolean = false,
    val gitError: String? = null,
    val terminalLogs: List<TerminalLogEntry> = emptyList(),
    val terminalExecuting: Boolean = false,
    val savedGateways: List<SavedGateway> = emptyList(),
    /** Per-origin `/api/status` classification (A8.4), keyed by [app.hermes.companion.domain.GatewayBook.key]. */
    val hostHealth: Map<String, HostHealth> = emptyMap(),
    /** Hermes update state per host, keyed by [app.hermes.companion.domain.GatewayBook.key]. Hosts are independent, so a host switch leaves it alone. */
    val hostUpdates: Map<String, HermesUpdateUi> = emptyMap(),
    val awakeOnVoice: Boolean = false,
    val lockedAccess: Boolean = false,
    val biometricLock: Boolean = false,
    val appLocked: Boolean = false,
    val isListeningVoice: Boolean = false,
    val voiceStreamState: VoiceStreamState = VoiceStreamState.IDLE,
    val voiceMicrophoneMuted: Boolean = false,
    val voiceMicrophoneReady: Boolean = false,
    val voicePauseReason: String = "",
    /** The caller is speaking right now (onset heard, utterance not yet ended). */
    val voiceHearing: Boolean = false,
    /** One turn went wrong but the call continues, e.g. "Didn't catch that". Cleared by the next turn. */
    val voiceTurnNotice: String = "",
    val voiceSessionTitle: String = "",
    /** Where call audio can go and where it goes now; empty outside a call. */
    val voiceRoutes: app.hermes.companion.voice.route.RouteState = app.hermes.companion.voice.route.RouteState(),
    val speechBackend: app.hermes.companion.model.SpeechBackend = app.hermes.companion.model.SpeechBackend.HOST,
    /** Who transcribes the caller in Hermes voice. The phone unless the user picked the host. */
    val transcriptionSource: app.hermes.companion.model.TranscriptionSource = app.hermes.companion.model.TranscriptionSource.PHONE,
    /** Download state of the on-device speech model, mirrored from the app-owned manager. */
    val speechModel: app.hermes.companion.voice.stt.SpeechModelStatus = app.hermes.companion.voice.stt.SpeechModelStatus.NotInstalled,
    /** False on a phone whose CPU the speech libraries are not built for (not 64-bit ARM). */
    val onDeviceSpeechSupported: Boolean = true,
    /** Something needs the speech model right now (dictation, a call started from outside): ask to download it. */
    val speechModelPrompt: Boolean = false,
    val readAloudMessageId: String? = null,
    val readAloudPendingMessageId: String? = null,
    /** Operator-visible explanation when reading a message ends the live call. */
    val voiceNotice: String? = null,
    val voiceNoticeRetryAvailable: Boolean = false,
    val nativeVoiceStatus: NativeVoiceStatus? = null,
    val hostVoiceSettings: app.hermes.companion.model.HostVoiceSettings? = null,
    val voiceSettingsLoading: Boolean = false,
    val voiceSettingsError: String = "",
    val voiceModeLabel: String = "Hermes speech",
    val voiceDescription: String = "",
    val voiceCallPhase: app.hermes.companion.model.NativeCallPhase = app.hermes.companion.model.NativeCallPhase.IDLE,
    val voicePacingMs: Int = 900,
    val voiceTranscript: List<app.hermes.companion.model.VoiceCaption> = emptyList(),
    val protectedCustom: List<String> = emptyList(),
    val protectedError: String? = null,
    val nlsBound: Boolean = false,
    val notifStreamEnabled: Boolean = false,
    val notifStreamApps: Set<String> = emptySet(),
    val notifStreamContent: String = "metadata",
    val notifStreamRetentionMinutes: Int = 15,
    val notifStreamCalls: Boolean = true,
    val notifStreamDelivery: String = "Off",
    val notifStreamOrigin: String? = null,
    val notifStreamProfile: String? = null,
    val transcriptStreamEnabled: Boolean = false,
    val transcriptStreamDetail: String = "off",
    val transcriptStreamIncludeCalls: Boolean = true,
    val transcriptStreamRetentionHours: Int = 24,
    val transcriptStreamPaused: Boolean = false,
    val transcriptStreamDelivery: String = "Off",
    val transcriptStreamOrigin: String? = null,
    val transcriptStreamProfile: String? = null,
    val pairedHosts: List<String> = emptyList(),
    val pendingDeepLink: DeepLinkRequest? = null,
    /** External `hermes-companion://pair` link: pairing hands the named host a device lane, so it waits for the user. */
    val pendingPairLink: PairDeepLink? = null,
    val pendingDelete: SessionRef? = null,
    /** Optional per-turn model on session.create / prompt.submit (A9.3). */
    val modelOverride: String = "",
    val pendingAttachments: List<ChatAttachment> = emptyList(),
    val attachOpen: Boolean = false,
) {
    /** The speech choice shown in Settings: on this phone, the Hermes host, or Android voice. */
    val speechChoice: app.hermes.companion.model.SpeechChoice
        get() = app.hermes.companion.model.SpeechChoice.of(speechBackend, transcriptionSource)
    /** Voice would listen on this phone but the model is not downloaded yet, so it cannot start. */
    val needsSpeechModel: Boolean
        get() = speechChoice == app.hermes.companion.model.SpeechChoice.PHONE && onDeviceSpeechSupported &&
            speechModel != app.hermes.companion.voice.stt.SpeechModelStatus.Ready
    /** The phone is the chosen listener but cannot run the model. Nothing falls back to the host. */
    val speechUnsupported: Boolean
        get() = speechChoice == app.hermes.companion.model.SpeechChoice.PHONE && !onDeviceSpeechSupported

    val isVoiceStreamActive: Boolean
        get() = voiceStreamState != VoiceStreamState.IDLE
    /** Profile-scoped rail, room backers and drafts removed, in the operator's chosen [threadSort]. */
    val visibleSessions: List<SessionRef>
        get() = SessionLists.sort(
            SessionLists.archivedVisible(
                ProfileScope.visibleSessions(sessions, activeProfileId).filterNot {
                    Rooms.isBackingSession(it.title) || DraftThread.isDraft(it)
                },
                showArchived,
            ),
            threadSort,
        )
    val inRoom: Boolean
        get() = openRoomId != null
    /** Rooms whose host seq is past what this phone has seen. */
    val unreadRooms: Set<String>
        get() = rooms.filter { it.seq > (roomSeen[it.id] ?: 0) }.map { it.id }.toSet()
    val activeProfile: ProfileRef?
        get() = profiles.find { it.id == activeProfileId }
    val chatProfiles: List<ProfileRef>
        get() = app.hermes.companion.domain.ChatNames.profiles(origin, profiles, botMode.bots)
    val chatAgentName: String
        get() = app.hermes.companion.domain.ChatNames.agent(openSession?.profileId ?: activeProfileId, chatProfiles)
    fun chatTitle(session: SessionRef): String = app.hermes.companion.domain.ChatNames.session(session, chatProfiles)
    /**
     * The open thread. Falls back to [openSessionRef] for the local draft placeholder (never
     * on the rail) and for a freshly created session that the host has not persisted yet.
     * Without the fallback SEND became a silent no-op.
     */
    val openSession: SessionRef?
        get() = sessions.find { it.id == openSessionId } ?: openSessionRef?.takeIf { it.id == openSessionId }

    /** Drop previous host's metrics/catalog so a switch cannot show stale telemetry. */
    fun dropHostScoped(): CompanionState = copy(
        submitting = false,
        creatingThread = false,
        sessionActionsBusy = false,
        contextPanel = null,
        sessionControls = null,
        nativeCommands = emptyList(), nativeCommandsOwner = null,
        chatMinimized = false,
        openSessionId = null,
        openSessionRef = null,
        hasLocalDraft = false,
        messages = emptyList(),
        draft = "",
        pendingAttachments = emptyList(),
        approval = null,
        approvalSubmittingRequestId = null,
        companionAvailability = CompanionAvailability.UNKNOWN,
        relayHealth = null, connectionModeBusy = false, connectionModeError = null,
        nativeVoiceStatus = null,
        voiceNotice = null,
        voiceNoticeRetryAvailable = false,
        rooms = emptyList(),
        roomsLoading = false,
        roomsError = null,
        roomCreateOpen = false,
        openRoomId = null,
        openRoom = null,
        roomSpeaking = null,
        roomSeen = emptyMap(),
        peers = emptyList(),
        peersLoading = false,
        peerProfiles = emptyMap(),
        peerLinking = null,
        streaming = false,
        streamingSessionId = null,
        hostMetrics = null,
        modelCatalog = null,
        cronJobs = emptyList(),
        cronError = null,
        cronDeleteFailure = null,
        gitStatus = null,
        gitError = null,
        gitDiff = null,
        gitSelectedFile = null,
        terminalLogs = emptyList(),
        agentSessions = emptyList(),
        agentTools = emptyList(),
        openAgentId = null,
        openAgent = null,
        agentPane = AgentPane(),
        agentTranscript = AgentTranscriptState(),
        hostLoading = true,
        modelLoading = true,
        cronLoading = true,
        gitLoading = false,
    )
}

internal fun CompanionState.owns(origin: String, profile: String): Boolean =
    this.origin == origin && activeProfileId == profile

internal fun CompanionState.shows(origin: String, profile: String, sessionId: String): Boolean =
    owns(origin, profile) && openSessionId == sessionId && !inRoom

internal fun CompanionState.mirror(node: DeviceNodeState): CompanionState = copy(
    pairingPhase = node.pairingPhase,
    pairingCode = node.pairingCode,
    deviceId = node.deviceId,
    deviceLabel = node.deviceLabel,
    deviceProfileId = node.deviceProfileId,
    deviceLane = node.laneOpen,
    externalHands = node.externalHands,
    externalHandsReachable = node.externalHandsReachable,
    externalHandsArmed = node.externalHandsArmed,
    externalHandsBackend = node.externalHandsBackend,
    externalHandsTarget = node.externalHandsTarget,
    externalHandsA11y = node.externalHandsA11y,
    externalHandsPrivacy = node.externalHandsPrivacy,
    externalHandsError = node.externalHandsError,
    externalHandsControlUnknown = node.externalHandsControl == app.hermes.hands.client.HandsControl.UNKNOWN,
    externalHandsLastKnownOn = when (node.externalHandsLastKnownControl) {
        app.hermes.hands.client.HandsControl.ON -> true
        app.hermes.hands.client.HandsControl.OFF -> false
        else -> null
    },
    externalHandsLastSeenAtMs = node.externalHandsLastStatusAtMs,
    a11yBound = node.a11yBound,
    a11yListed = node.a11yListed,
    a11yOffRequested = node.a11yOffRequested,
    foregroundApp = node.foregroundApp,
    lastAudit = node.lastAudit,
    arm = node.arm,
    armPending = node.armPending,
    protectedCustom = node.protectedCustom,
    protectedError = node.protectedError,
    nlsBound = node.nlsBound,
    notifStreamEnabled = node.notifStreamEnabled,
    notifStreamApps = node.notifStreamApps,
    notifStreamContent = node.notifStreamContent,
    notifStreamRetentionMinutes = node.notifStreamRetentionMinutes,
    notifStreamCalls = node.notifStreamCalls,
    notifStreamDelivery = node.notifStreamDelivery,
    notifStreamOrigin = node.notifStreamOrigin,
    notifStreamProfile = node.notifStreamProfile,
    transcriptStreamEnabled = node.transcriptStreamEnabled,
    transcriptStreamDetail = node.transcriptStreamDetail,
    transcriptStreamIncludeCalls = node.transcriptStreamIncludeCalls,
    transcriptStreamRetentionHours = node.transcriptStreamRetentionHours,
    transcriptStreamPaused = node.transcriptStreamPaused,
    transcriptStreamDelivery = node.transcriptStreamDelivery,
    transcriptStreamOrigin = node.transcriptStreamOrigin,
    transcriptStreamProfile = node.transcriptStreamProfile,
    pairedHosts = node.pairedHosts,
)
