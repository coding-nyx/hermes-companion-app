package app.hermes.companion.backend

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.Alignment
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import app.companion.backend.*
import app.hermes.companion.*
import app.hermes.companion.chat.ChatScreen
import app.hermes.companion.model.*
import app.hermes.companion.design.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BackendWorkspaceScreen(state: BackendWorkspaceState,coordinator: BackendCoordinator,onExit:()->Unit,
    onHermesTools:(String)->Unit,
    /** Opens the host screen, where Hermes software and updates live. */
    onHermesSoftware:(String)->Unit = {},
    /** Opens any Hermes Deck destination directly without an intermediate fallback screen. */
    onHermesDestination:(String, MainTab)->Unit = { origin, tab ->
        if (tab == MainTab.GATEWAY) onHermesSoftware(origin) else onHermesTools(origin)
    },
    companionState: CompanionState = workspaceNavigationState(),
    onStartOrOpenVoice: () -> Unit = {},
    onToggleVoiceMicrophone: () -> Unit = {},
    audioRoutes: AudioRouteActions = AudioRouteActions.None,
    onStopVoiceStream: () -> Unit = {},
    onReturnToVoiceConversation: () -> Unit = {},
    onStopVoicePlayback: () -> Unit = {},
    onVoiceClick: () -> Unit = {},
    onCancelDictation: () -> Unit = {},
    onReadAloud: (ChatMessage) -> Unit = {},
    onDismissVoiceNotice: () -> Unit = {},
    onRetryReadAloud: () -> Unit = {},
) {
    var editor by remember(state.connection?.owner) { mutableStateOf<String?>(null) }
    var options by remember { mutableStateOf(false) }
    var notices by remember { mutableStateOf(false) }
    var profiles by remember(state.connection?.owner) { mutableStateOf(false) }
    var showMore by remember { mutableStateOf(false) }
    var chatMenu by remember { mutableStateOf(false) }
    var showAppearance by remember { mutableStateOf(false) }
    var searchVisible by remember(state.section) { mutableStateOf(false) }
    var demoMicMuted by remember { mutableStateOf(false) }
    var demoRoute by remember { mutableIntStateOf(SAMPLE_SPEAKER) }
    var sampleInfo by remember { mutableStateOf<String?>(null) }
    // Scope the saved flag to this owner, including restoration into another connection.
    var showVoiceControls by key(state.connection?.owner) { rememberSaveable { mutableStateOf(false) } }
    var pendingVoiceChange by remember { mutableStateOf<(() -> Unit)?>(null) }
    val liveVoice = !state.sample && state.connection?.runtime == AgentRuntime.HERMES && state.capabilities.voice
    val voiceActive = liveVoice && companionState.isVoiceStreamActive &&
        state.connection?.endpoint?.let(app.hermes.companion.domain.OriginPolicy::canonicalize) == companionState.origin
    LaunchedEffect(voiceActive) { if (!voiceActive) showVoiceControls = false }
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    fun changeConversation(action: () -> Unit) {
        val change = { if (!state.sample) onCancelDictation(); action() }
        if (!state.sample && companionState.isVoiceStreamActive) pendingVoiceChange = change else change()
    }
    val openVoice: () -> Unit = {
        focus.clearFocus(); keyboard?.hide()
        if (state.sample) coordinator.section("Voice")
        else if (liveVoice) {
            if (voiceActive) showVoiceControls = true
            else changeConversation { showVoiceControls = true; onStartOrOpenVoice() }
        } else coordinator.section("Voice")
    }
    val profileBots = state.bots.filterNot { it.group }
    val selectedBot = state.bots.find { it.id == state.selectedBotId && !it.group } ?: profileBots.firstOrNull()
    val newMenuAvailable = state.capabilities.createBot || state.capabilities.nativeGroups || (state.capabilities.threadActions && selectedBot != null)
    val headerThread = state.thread
    val back: () -> Unit = { if (!state.sample) onCancelDictation(); coordinator.back() }
    BackHandler(enabled=state.thread!=null, onBack = back)
    if(state.connection==null) { ConnectionSetup(state,coordinator,onExit); return }
    val connection=requireNotNull(state.connection)
    val hermesBehind = connection.runtime==AgentRuntime.HERMES && !state.sample &&
        companionState.hostUpdates[app.hermes.companion.domain.GatewayBook.key(connection.endpoint)]?.offersUpdateBadge() == true
    Box(Modifier.fillMaxSize()) {
    Column(Modifier.fillMaxSize().background(CompanionColor.Void).statusBarsPadding().displayCutoutPadding()
        .then(if (state.thread == null) Modifier.imePadding() else Modifier).testTag("backend.workspace")) {
        PageToolbar(state.thread?.title ?: when(state.section) {"Bots"->"Bots";"Chats"->"Chats";else->state.section},
            // 1:1 chats need no subtitle: the avatar and name say who. Rooms say how many bots take part.
            headerThread?.takeIf { it.group }?.let { room ->
                val members = state.bots.find { it.id == room.botId }?.members.orEmpty().size
                if (members == 1) "1 bot" else if (members > 1) "$members bots" else ""
            }.orEmpty(),
            compactTitle = state.thread != null,
            context = if (state.thread == null && state.section in setOf("Bots", "Chats", "Device")) ({
                HeaderContext(workspaceStatus(state), connectionLabel(connection),
                    if (state.section == "Device") null else (selectedBot?.name ?: "Agent"),
                    onHost = { coordinator.section("Connections") }, onAgent = { profiles = true },
                    agentEnabled = !state.connecting)
            }) else null,
            leading=if(headerThread==null) null else ({
                IconButton(onClick=back,modifier=Modifier.size(48.dp).testTag("backend.chat.back").semantics {contentDescription="Back to bots"}) {ControlIcon(ControlGlyph.BACK)}
                // The avatar is the bot's: its tint and initial, even when the chat has its own title.
                IdentityAvatar(headerThread.botId.ifBlank { headerThread.id },
                    state.bots.find { it.id == headerThread.botId }?.name ?: headerThread.title,Modifier.padding(end=CompanionSpace.Md),size=28.dp,group=headerThread.group)
            }),
            actions={
                if (state.thread == null && state.section in setOf("Bots", "Chats")) {
                    IconButton(onClick = { searchVisible = !searchVisible }, modifier = Modifier.size(48.dp)
                        .testTag("backend.search.toggle").semantics { contentDescription = "Search ${state.section.lowercase()}" }) { MaterialSymbol("search", CompanionColor.Text) }
                }
                if (state.thread != null) ProfileSwitchAction({ profiles = true }, !state.connecting)
                val chatBot=selectedBot
                val canStartChat=state.capabilities.threadActions && chatBot!=null
                if(state.thread==null && state.section in setOf("Bots","Chats") && (state.capabilities.createBot || state.capabilities.nativeGroups || canStartChat)) Box {
                    IconButton(onClick={options=true},modifier=Modifier.size(48.dp).testTag("backend.new").semantics {contentDescription="New conversation"}) { MaterialSymbol("add", CompanionColor.Text) }
                    DropdownMenu(options,{options=false},containerColor=CompanionColor.VoidElevated) {
                        if(canStartChat && chatBot!=null) DropdownMenuItem(text={Text(if(profileBots.size>1) "New chat with ${chatBot.name}" else "New chat")},
                            onClick={options=false;changeConversation { coordinator.newThread(chatBot) }},modifier=Modifier.testTag("backend.new.chat"))
                        if(state.capabilities.createBot) DropdownMenuItem(text={Text("New bot")},onClick={options=false;changeConversation { editor="bot" }},modifier=Modifier.testTag("backend.new.bot"))
                        if(state.capabilities.nativeGroups) DropdownMenuItem(text={Text("New group")},onClick={options=false;changeConversation { editor="group" }},modifier=Modifier.testTag("backend.new.group"))
                        if(!state.capabilities.createBot && !state.capabilities.nativeGroups && !canStartChat) DropdownMenuItem(text={Text("Create agents on this host, then refresh")},onClick={options=false})
                    }
                }
                if (state.thread == null && state.section == "Device") IconButton(onClick = { sampleInfo = if (state.sample) "Hands owns mobile permissions and phone control. The sample deck never controls this phone." else "Hands owns mobile permissions and phone control on this device." },
                    modifier = Modifier.size(48.dp).semantics { contentDescription = "Device help" }) { MaterialSymbol("help", CompanionColor.Text) }
                // In a chat the header keeps two icons: agent switch and More, which holds the rest.
                if (state.thread != null) Box {
                    IconButton(onClick={ chatMenu=true },modifier=Modifier.size(48.dp).testTag("backend.chat.more").semantics {contentDescription="Chat options"}) {
                        MaterialSymbol("more_horiz",CompanionColor.Text) }
                    DropdownMenu(chatMenu,{ chatMenu=false },containerColor=CompanionColor.VoidElevated) {
                        if(state.busy && state.capabilities.interrupt) DropdownMenuItem(text={Text("Stop agent turn")},
                            onClick={ chatMenu=false; coordinator.interrupt() },modifier=Modifier.testTag("backend.chat.stop"))
                        DropdownMenuItem(text={Text("Connections")},onClick={ chatMenu=false; coordinator.section("Connections") },
                            modifier=Modifier.testTag("backend.connections"))
                    }
                } else if (state.section !in setOf("Bots", "Chats", "Device")) IconButton(onClick={coordinator.section("Connections")},modifier=Modifier.size(48.dp).testTag("backend.connections").semantics {contentDescription="Connections"}) {ControlIcon(ControlGlyph.SETTINGS)}
            })
        if (!state.sample) {
            companionState.voiceNotice?.let { notice ->
                StatusStrip(notice, tone = CompanionColor.Signal, actionLabel = "Dismiss", onAction = onDismissVoiceNotice,
                    secondaryActionLabel = if (companionState.voiceNoticeRetryAvailable) "Retry" else null,
                    onSecondaryAction = onRetryReadAloud,
                    modifier = Modifier.padding(horizontal = CompanionSpace.Page).testTag("voice.notice")
                        .semantics { liveRegion = LiveRegionMode.Polite })
            }
            companionState.error?.takeIf { it != state.error }?.let {
                StatusStrip(it, modifier = Modifier.padding(horizontal = CompanionSpace.Page))
            }
        }
        if(state.thread!=null) {
            val thread=requireNotNull(state.thread)
            if(state.uncertain) Column(Modifier.fillMaxWidth().padding(horizontal=CompanionSpace.Page)) {
                Text("Delivery is unconfirmed. Check history before sending another message.",style=CompanionType.Caption.copy(color=CompanionColor.Warn))
                Row { TextButton(onClick=coordinator::checkHistory) {Text("Check history")}; TextButton(onClick=coordinator::acknowledgeUncertain) {Text("I reviewed delivery")} }
            }
            ChatScreen(loading=state.loadingHistory,sendAvailable=state.capabilities.chat && !state.loadingHistory && !state.uncertain,messages=state.messages,draft=state.draft,streaming=state.busy,error=state.error,approval=state.approval,
                approvalBusy=state.approvalBusy,onRetryMessage=coordinator::retryMessage,onRetryHistory=coordinator::checkHistory,onDraftChange={ value -> if (!state.sample) onCancelDictation(); coordinator.draft(value) },onSend=coordinator::send,onInterrupt=coordinator::interrupt,onApproval=coordinator::approve,
                threadId="${connection.owner}:${thread.id}",assistantName=state.bots.find { it.id==thread.botId }?.name ?: thread.title,
                // Mentions show the full name as stored ("@coder"), never a clipped code.
                profiles=state.bots.map {ProfileRef(it.id,it.name,it.name)}+state.bots.flatMap { it.memberLabels.map { (id,name)->ProfileRef(id,name,name) } },
                participants=if(thread.group) state.bots.find {it.id==thread.botId}?.let { room -> room.members.map { id ->
                    RoomParticipant(id,room.memberLabels[id] ?: state.bots.find { it.id==id }?.name ?: id) } }.orEmpty() else emptyList(),
                attachmentsAvailable=state.sample,modelsAvailable=state.sample,voiceAvailable=liveVoice && !thread.group,
                onToggleAttach={ sampleInfo = "Attachments are a sample control here. Connect a host to attach files." },
                onOpenModelPicker={ sampleInfo = "Model · Default. Connect a host to choose from its available models." },
                onOpenReasoningPicker={ sampleInfo = "Reasoning · Default. Connect a host to choose its reasoning level." },
                onVoiceClick=if (liveVoice && !thread.group) onVoiceClick else ({ sampleInfo = "Dictation is a sample control here. This workspace never starts the microphone." }),
                onVoiceLongClick=openVoice,isListeningVoice=liveVoice && companionState.isListeningVoice,
                composerBottomControls=if (voiceActive) ({
                    Box(Modifier.background(CompanionColor.Void)) {
                        VoiceDock(companionState, openVoice, onToggleVoiceMicrophone, onStopVoiceStream, routes = audioRoutes)
                    }
                }) else null,
                onReadAloud=onReadAloud,readAloudMessageId=if (liveVoice) companionState.readAloudMessageId else null,
                showComposerOptionsInRoom=state.sample,
                readAloudAvailable=liveVoice && !thread.group,commandsAvailable=false,mentionsAvailable=false,
                modifier=Modifier.weight(1f))
        } else {
            state.error?.let { StatusStrip(it,modifier=Modifier.padding(horizontal=CompanionSpace.Page)) }
            Box(Modifier.weight(1f)) {
                when(state.section) {
                    "Bots" -> BackendRoster(state,{ bot -> changeConversation { coordinator.open(bot) } },coordinator::refresh,searchVisible=searchVisible)
                    "Chats" -> BackendThreadRoster(state,{ thread -> changeConversation { coordinator.openThread(thread) } },searchVisible=searchVisible,
                        onNewChat=if(newMenuAvailable) ({ options=true }) else null,
                        actions=if(state.capabilities.threadActions) ThreadRosterActions(coordinator::renameThread,coordinator::pinThread,coordinator::deleteThread) else null)
                    "Connections" -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal=CompanionSpace.Page,vertical=CompanionSpace.Lg),verticalArrangement=Arrangement.spacedBy(CompanionSpace.Md)) {
                        Text("Connected to ${connection.name}",style=CompanionType.Title,maxLines=1,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        Text(if(state.sample) "Explore Hermes Deck bot, chat, and group flows with local sample data." else connection.endpoint,style=CompanionType.Caption,maxLines=2,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        GroupSurface(padded=false) {
                            Column(Modifier.padding(horizontal=CompanionSpace.Lg,vertical=CompanionSpace.Sm)) {
                                CapabilityRow("Chat",state.capabilities.chat)
                                CapabilityRow("Native groups",state.capabilities.nativeGroups)
                                CapabilityRow("Approvals",state.capabilities.approvals)
                                CapabilityRow("Voice",state.capabilities.voice)
                                CapabilityRow("Phone tools",state.capabilities.device)
                            }
                        }
                        if(hermesBehind) ActionButton("Hermes update available",{changeConversation { onHermesSoftware(connection.endpoint) }},kind=ActionKind.PRIMARY,modifier=Modifier.fillMaxWidth().testTag("backend.update"))
                        ActionButton("Add or switch connection",{ changeConversation { coordinator.disconnect() } },kind=if(hermesBehind) ActionKind.SECONDARY else ActionKind.PRIMARY,modifier=Modifier.fillMaxWidth().testTag("backend.add"))
                        ActionButton("Appearance",{ showAppearance = true },kind=ActionKind.SECONDARY,modifier=Modifier.fillMaxWidth().testTag("backend.appearance"))
                        SavedConnectionRows(state,coordinator,::changeConversation)
                        TextButton(onClick={notices=true},modifier=Modifier.heightIn(min=48.dp)) { Text("Open-source notices") }
                    }
                    "Device" -> if (state.sample) SampleDeviceSurface(onExplain = { sampleInfo = it }) else BackendUnavailableSurface(state, connection) { onHermesDestination(it, MainTab.DEVICE) }
                    "Voice" -> if (!state.sample) {
                        if (liveVoice) Column(Modifier.padding(CompanionSpace.Page), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text("Voice stays with your Hermes conversation.", style = CompanionType.Body)
                            ActionButton(if (voiceActive) "Open voice controls" else "Start voice", openVoice,
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp))
                        } else Column(Modifier.padding(CompanionSpace.Page)) {
                            Text("${connection.runtime.label} voice is not enabled for this connection.", style = CompanionType.Body)
                        }
                    }
                    else -> SampleWorkspaceEmptySurface(state.section) { coordinator.section("Connections") }

                }
            }
            if (voiceActive) VoiceDock(companionState, openVoice, onToggleVoiceMicrophone, onStopVoiceStream, routes = audioRoutes)
            AppNavigationBar(workspaceNavigationState(companionState, tab=when(state.section) {"Bots"->MainTab.BOTS;"Chats"->MainTab.THREADS;"Device"->MainTab.DEVICE;else->MainTab.GATEWAY}),false,
                onTab={ tab ->
                    if (!state.sample && connection.runtime == AgentRuntime.HERMES && tab == MainTab.DEVICE) {
                        changeConversation { onHermesDestination(connection.endpoint, MainTab.DEVICE) }
                    } else {
                        coordinator.section(when(tab) {MainTab.BOTS->"Bots";MainTab.THREADS->"Chats";MainTab.DEVICE->"Device";else->"Connections"})
                    }
                },
                onMore={showMore=true},onVoice=openVoice)
        }
    }
    if (profiles) app.hermes.companion.profiles.ProfileBottomSheet(
        profiles = profileBots.map { ProfileRef(it.id, it.name, it.name, model = it.model) },
        activeProfileId = state.thread?.takeUnless { it.group }?.botId ?: state.selectedBotId,
        onSelect = { id ->
            if (!state.busy && !state.loadingHistory && id != state.thread?.botId)
                profileBots.find { it.id == id }?.let { bot -> changeConversation { coordinator.open(bot) } }
            profiles = false
        },
        onOpenAll = { profiles = false; coordinator.section("Bots") }, onDismiss = { profiles = false },
        hostName = connection.name, switching = state.busy || state.loadingHistory,
        switchingLabel = if (state.busy) "Finish or stop the current turn before switching." else "Loading conversation…",
        onOpenDashboard = if (connection.runtime == AgentRuntime.HERMES && !state.sample) ({ changeConversation { onHermesTools(connection.endpoint) } }) else null,
    )
    if (pendingVoiceChange != null) {
        AlertDialog(onDismissRequest = { pendingVoiceChange = null }, containerColor = CompanionColor.VoidElevated,
            title = { Text("End voice to switch conversations?") },
            text = { Text("Voice is attached to ${companionState.voiceSessionTitle.ifBlank { companionState.openSession?.title ?: "this conversation" }}. Your conversation and draft stay saved.") },
            confirmButton = { TextButton(onClick = {
                val action = pendingVoiceChange; pendingVoiceChange = null
                showVoiceControls = false; onStopVoiceStream(); action?.invoke()
            }) { Text("End voice and switch") } },
            dismissButton = { TextButton(onClick = { pendingVoiceChange = null }) { Text("Stay here") } })
    }
    if (showVoiceControls && voiceActive) VoiceControlsSheet(companionState,
        onDismiss = { showVoiceControls = false }, onMute = onToggleVoiceMicrophone,
        routes = audioRoutes, onInterrupt = onStopVoicePlayback,
        onStop = { showVoiceControls = false; onStopVoiceStream() },
        onConversation = { showVoiceControls = false; onReturnToVoiceConversation() })
    if (showMore) {
        NavigationMoreSheet(workspaceNavigationState(companionState),
            onTab = { tab ->
                if (!state.sample && connection.runtime == AgentRuntime.HERMES) {
                    changeConversation { onHermesDestination(connection.endpoint, tab) }
                } else {
                    coordinator.section((moreDestinations + hostsDestination).find { it.tab == tab }?.label ?: "Connections")
                }
            },
            onSettings = {
                if (!state.sample && connection.runtime == AgentRuntime.HERMES) {
                    changeConversation { onHermesDestination(connection.endpoint, MainTab.GATEWAY) }
                } else {
                    coordinator.section("Settings")
                }
            }, onDismiss = { showMore = false },
            onAppearance = { showAppearance = true }, onConnections = { coordinator.section("Connections") },
            modifier = Modifier.testTag("backend.more"), connectionsModifier = Modifier.testTag("backend.more.connections"))
    }
    if (state.sample && state.section == "Voice" && state.thread == null) {
        VoiceControlsSheet(sampleVoiceState(demoMicMuted, demoRoute),
            onDismiss = { coordinator.section("Bots") }, onMute = { demoMicMuted = !demoMicMuted },
            routes = AudioRouteActions(onSelect = { demoRoute = it ?: SAMPLE_SPEAKER }), onStop = { coordinator.section("Bots") },
            onConversation = { state.bots.find { it.name == "Coder" }?.let(coordinator::open) ?: coordinator.section("Chats") })
    }
    }
    sampleInfo?.let { message ->
        AlertDialog(onDismissRequest = { sampleInfo = null }, containerColor = CompanionColor.VoidElevated,
            title = { Text(if (state.sample) "Sample workspace" else "Device controls") }, text = { Text(message, style = CompanionType.Body) },
            confirmButton = { TextButton(onClick = { sampleInfo = null }) { Text("Close") } })
    }
    if (showAppearance) {
        app.hermes.companion.settings.AppearanceDestination { showAppearance = false }
    }
    if(notices) {
        val context=androidx.compose.ui.platform.LocalContext.current
        val text=remember { listOf("companion-notices.txt", "licenses/OFL-Geist.txt", "licenses/OFL-GeistMono.txt", "licenses/Apache-2.0-MaterialSymbols.txt",
            "licenses/CC-BY-4.0-Parakeet.txt", "licenses/Apache-2.0-MIT-SherpaOnnx.txt")
            .joinToString("\n\n") { asset -> context.assets.open(asset).bufferedReader().use { it.readText() } } }
        AlertDialog(onDismissRequest={notices=false},containerColor=CompanionColor.VoidElevated,
            title={Text("Open-source notices")},text={Text(text,style=CompanionType.Caption,modifier=Modifier.heightIn(max=420.dp).verticalScroll(rememberScrollState()))},
            confirmButton={TextButton(onClick={notices=false}) {Text("Close")}})
    }
    editor?.let { BackendEditor(it=="group",state,coordinator,{editor=null}) }
}

// Keep the large default-argument constructor outside Compose-generated DEX methods.
private fun workspaceNavigationState(source: CompanionState? = null, tab: MainTab = MainTab.BOTS) =
    CompanionState(tab = tab, hostUpdates = source?.hostUpdates.orEmpty())

@Composable private fun CapabilityRow(label:String,available:Boolean) {
    Row(Modifier.fillMaxWidth().heightIn(min=32.dp).testTag("backend.capability.$label"),horizontalArrangement=Arrangement.spacedBy(12.dp),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
        Text(label,style=CompanionType.Body,modifier=Modifier.weight(1f))
        Text(if(available) "Available" else "Not enabled",style=CompanionType.Caption.copy(color=if(available) CompanionColor.Text else CompanionColor.TextDim))
    }
}

/** "Lab · Hermes", or just "Hermes" when the connection is named after its runtime. */
internal fun connectionLabel(connection: app.companion.backend.AgentConnection): String =
    if (connection.name.equals(connection.runtime.label, ignoreCase = true)) connection.name
    else "${connection.name} · ${connection.runtime.label}"

/**
 * Header status. Sample data is never "Connected". Offline means the host could not be reached on
 * connect or refresh, even while cached bots are shown; a failed action never changes the status.
 */
internal fun workspaceStatus(state: BackendWorkspaceState): ConnectionStatus = when {
    state.sample -> ConnectionStatus.SAMPLE
    state.connecting -> ConnectionStatus.CONNECTING
    state.unreachable -> ConnectionStatus.OFFLINE
    else -> ConnectionStatus.CONNECTED
}
