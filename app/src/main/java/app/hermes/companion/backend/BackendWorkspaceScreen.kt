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
    onHermesTools:(String)->Unit) {
    var editor by remember(state.connection?.owner) { mutableStateOf<String?>(null) }
    var options by remember { mutableStateOf(false) }
    var notices by remember { mutableStateOf(false) }
    var profiles by remember(state.connection?.owner) { mutableStateOf(false) }
    var showMore by remember { mutableStateOf(false) }
    var showAppearance by remember { mutableStateOf(false) }
    var searchVisible by remember(state.section) { mutableStateOf(false) }
    var demoMicMuted by remember { mutableStateOf(false) }
    var demoSpeaker by remember { mutableStateOf(true) }
    var sampleInfo by remember { mutableStateOf<String?>(null) }
    val profileBots = state.bots.filterNot { it.group }
    val headerThread = state.thread
    BackHandler(enabled=state.thread!=null) {coordinator.back()}
    if(state.connection==null) { ConnectionSetup(state,coordinator,onExit); return }
    val connection=requireNotNull(state.connection)
    Column(Modifier.fillMaxSize().background(CompanionColor.Void).statusBarsPadding().then(if (state.thread != null) Modifier.navigationBarsPadding() else Modifier).imePadding().testTag("backend.workspace")) {
        PageToolbar(state.thread?.title ?: when(state.section) {"Bots"->"Bots";"Chats"->"Chats";else->state.section},
            if(headerThread != null) (if(state.sample) {
                val bot = state.bots.find { it.id == headerThread.botId }
                if (headerThread.group) bot?.members.orEmpty().mapNotNull { id -> state.bots.find { it.id == id }?.name }.joinToString(" · ")
                else bot?.description.orEmpty()
            } else "${connection.name} · ${connection.runtime.label}") else "",
            titleSuffix = if (state.thread == null) when(state.section) { "Bots" -> state.bots.size.toString(); "Chats" -> state.threads.size.toString(); else -> "" } else "",
            leading=if(state.thread==null) null else ({ IconButton(onClick=coordinator::back,modifier=Modifier.size(48.dp).testTag("backend.chat.back").semantics {contentDescription="Back to bots"}) {ControlIcon(ControlGlyph.BACK)} }),
            actions={
                if (state.thread == null && state.section in setOf("Bots", "Chats")) {
                    IconButton(onClick = { searchVisible = !searchVisible }, modifier = Modifier.size(48.dp)
                        .testTag("backend.search.toggle").semantics { contentDescription = "Search ${state.section.lowercase()}" }) { MaterialSymbol("search", CompanionColor.Text) }
                    IconButton(onClick = { profiles = true }, enabled = !state.connecting && profileBots.isNotEmpty(),
                        modifier = Modifier.size(48.dp).testTag("context.agent").semantics { contentDescription = "Switch workspace or agent" }) { MaterialSymbol(if (state.section == "Chats") "tune" else "groups", CompanionColor.Text) }
                }
                if (state.thread != null) ProfileSwitchAction({ profiles = true }, !state.connecting && profileBots.isNotEmpty())
                if(state.thread!=null && state.busy && state.capabilities.interrupt) IconButton(onClick=coordinator::interrupt,
                    modifier=Modifier.size(48.dp).testTag("backend.chat.stop").semantics {contentDescription="Stop agent turn"}) {ControlIcon(ControlGlyph.CLOSE,CompanionColor.Warn)}
                if(state.thread==null && state.section in setOf("Bots","Chats") && (state.capabilities.createBot || state.capabilities.nativeGroups)) Box {
                    IconButton(onClick={options=true},modifier=Modifier.size(48.dp).testTag("backend.new").semantics {contentDescription="New conversation"}) { if (state.section == "Chats") MaterialSymbol("edit", CompanionColor.Text) else ControlIcon(ControlGlyph.PLUS) }
                    DropdownMenu(options,{options=false},containerColor=CompanionColor.VoidElevated) {
                        if(state.capabilities.createBot) DropdownMenuItem(text={Text("New bot")},onClick={options=false;editor="bot"},modifier=Modifier.testTag("backend.new.bot"))
                        if(state.capabilities.nativeGroups) DropdownMenuItem(text={Text("New group")},onClick={options=false;editor="group"},modifier=Modifier.testTag("backend.new.group"))
                        if(!state.capabilities.createBot && !state.capabilities.nativeGroups) DropdownMenuItem(text={Text("Create agents on this host, then refresh")},onClick={options=false})
                    }
                }
                if (state.thread == null && state.section == "Device") IconButton(onClick = { sampleInfo = "Hands owns mobile permissions and phone control. The sample workspace never controls this phone." },
                    modifier = Modifier.size(48.dp).semantics { contentDescription = "Device help" }) { MaterialSymbol("help", CompanionColor.Text) }
                if (state.thread != null || state.section !in setOf("Bots", "Chats", "Device")) IconButton(onClick={coordinator.section("Connections")},modifier=Modifier.size(48.dp).testTag("backend.connections").semantics {contentDescription="Connections"}) {ControlIcon(ControlGlyph.SETTINGS)}
            })
        if (state.thread == null) {
            Box(Modifier.testTag("backend.sample.banner")) {
                Row(Modifier.fillMaxWidth().heightIn(min = if (state.section == "Device" && androidx.compose.ui.platform.LocalDensity.current.fontScale < 1.3f) 36.dp else 48.dp)
                    .then(if (state.section in setOf("Bots", "Chats")) Modifier.testTag("backend.connections")
                        .clickable(role = Role.Button) { coordinator.section("Connections") }
                        .semantics { contentDescription = "Connections" } else Modifier)
                    .padding(horizontal = CompanionSpace.Page, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.size(6.dp).background(CompanionColor.TextMute, CircleShape))
                    Text(if (state.sample) when (state.section) {
                        "Bots" -> "Sample workspace · no requests reach your hosts"
                        "Chats" -> "Sample workspace · Recent activity"
                        "Device" -> "This phone · Sample workspace"
                        else -> "Sample workspace · local only"
                    } else "${connection.name} · ${connection.runtime.label}", style = CompanionType.Meta,
                        modifier = Modifier.weight(1f).testTag("toolbar.signature"))
                    if (state.section in setOf("Bots", "Chats")) MaterialSymbol("chevron_right", size = 16.dp)
                }
            }
            if (state.section == "Device") HorizontalDivider(color = CompanionColor.Line)
        }
        if(state.thread!=null) {
            val thread=requireNotNull(state.thread)
            if(state.uncertain) Column(Modifier.fillMaxWidth().padding(horizontal=CompanionSpace.Page)) {
                Text("Delivery is unconfirmed. Check history before sending another message.",style=CompanionType.Caption.copy(color=CompanionColor.Warn))
                Row { TextButton(onClick=coordinator::checkHistory) {Text("Check history")}; TextButton(onClick=coordinator::acknowledgeUncertain) {Text("I reviewed delivery")} }
            }
            ChatScreen(loading=state.loadingHistory,sendAvailable=state.capabilities.chat && !state.loadingHistory && !state.uncertain,messages=state.messages,draft=state.draft,streaming=state.busy,error=state.error,approval=state.approval,
                approvalBusy=state.approvalBusy,onRetryMessage=coordinator::retryMessage,onRetryHistory=coordinator::checkHistory,onDraftChange=coordinator::draft,onSend=coordinator::send,onInterrupt=coordinator::interrupt,onApproval=coordinator::approve,
                threadId="${connection.owner}:${thread.id}",assistantName=state.bots.find { it.id==thread.botId }?.name ?: thread.title,
                profiles=state.bots.map {ProfileRef(it.id,it.name,it.name.take(3).uppercase())}+state.bots.flatMap { it.memberLabels.map { (id,name)->ProfileRef(id,name,name.take(3).uppercase()) } },
                participants=if(thread.group) state.bots.find {it.id==thread.botId}?.members.orEmpty().map {RoomParticipant(it,it.take(3).uppercase())} else emptyList(),
                attachmentsAvailable=state.sample,modelsAvailable=state.sample,voiceAvailable=state.sample,
                onToggleAttach={ sampleInfo = "Attachments are a sample control here. Connect a host to attach files." },
                onOpenModelPicker={ sampleInfo = "Model · Default. Connect a host to choose from its available models." },
                onOpenReasoningPicker={ sampleInfo = "Reasoning · Default. Connect a host to choose its reasoning level." },
                onVoiceClick={ sampleInfo = "Dictation is a sample control here. This workspace never starts the microphone." },
                showComposerOptionsInRoom=state.sample,
                readAloudAvailable=false,commandsAvailable=false,mentionsAvailable=false,
                modifier=Modifier.weight(1f))
        } else {
            state.error?.let { StatusStrip(it,modifier=Modifier.padding(horizontal=CompanionSpace.Page)) }
            Box(Modifier.weight(1f)) {
                when(state.section) {
                    "Bots" -> BackendRoster(state,coordinator::open,coordinator::refresh,searchVisible=searchVisible)
                    "Chats" -> BackendThreadRoster(state,coordinator::openThread,searchVisible=searchVisible)
                    "Connections" -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                        Text("Connected to ${connection.name}",style=CompanionType.Title)
                        Text(if(state.sample) "Explore the shared bot, chat and group flows with local sample data." else connection.endpoint,style=CompanionType.Caption)
                        GroupSurface(padded=false) {
                            Column(Modifier.padding(horizontal=12.dp,vertical=6.dp)) {
                                CapabilityRow("Chat",state.capabilities.chat)
                                CapabilityRow("Native groups",state.capabilities.nativeGroups)
                                CapabilityRow("Approvals",state.capabilities.approvals)
                                CapabilityRow("Voice",state.capabilities.voice)
                                CapabilityRow("Phone tools",state.capabilities.device)
                            }
                        }
                        if(connection.runtime==AgentRuntime.HERMES && !state.sample) ActionButton("Open full Hermes controls",{onHermesTools(connection.endpoint)},modifier=Modifier.fillMaxWidth())
                        ActionButton("Appearance",{ showAppearance = true },modifier=Modifier.fillMaxWidth().testTag("backend.appearance"))
                        ActionButton("Add or switch connection",coordinator::disconnect,modifier=Modifier.fillMaxWidth().testTag("backend.add"))
                        SavedConnectionRows(state,coordinator)
                        ActionButton("Return to previous workspace",onExit,modifier=Modifier.fillMaxWidth())
                        TextButton(onClick={notices=true},modifier=Modifier.heightIn(min=48.dp)) { Text("Open-source notices") }
                    }
                    "Device" -> if (state.sample) SampleDeviceSurface(onExplain = { sampleInfo = it }) else BackendUnavailableSurface(state, connection, onHermesTools)
                    "Voice" -> if (!state.sample) BackendUnavailableSurface(state, connection, onHermesTools)
                    else -> SampleWorkspaceEmptySurface(state.section) { coordinator.section("Connections") }

                }
            }
            AppNavigationBar(CompanionState(tab=when(state.section) {"Bots"->MainTab.BOTS;"Chats"->MainTab.THREADS;"Device"->MainTab.DEVICE;else->MainTab.GATEWAY}),false,
                onTab={coordinator.section(when(it) {MainTab.BOTS->"Bots";MainTab.THREADS->"Chats";MainTab.DEVICE->"Device";else->"Connections"})},
                onMore={showMore=true},onVoice={coordinator.section("Voice")})
        }
    }
    if (profiles) app.hermes.companion.profiles.ProfileBottomSheet(
        profiles = profileBots.map { ProfileRef(it.id, it.name, it.name.take(3).uppercase(), model = it.model) },
        activeProfileId = state.thread?.takeUnless { it.group }?.botId,
        onSelect = { id ->
            if (!state.busy && !state.loadingHistory && id != state.thread?.botId)
                profileBots.find { it.id == id }?.let(coordinator::open)
            profiles = false
        },
        onOpenAll = { profiles = false; coordinator.section("Bots") }, onDismiss = { profiles = false },
        hostName = connection.name, switching = state.busy || state.loadingHistory,
        switchingLabel = if (state.busy) "Finish or stop the current turn before switching." else "Loading conversation…",
    )
    if (showMore) {
        NavigationMoreSheet(CompanionState(),
            onTab = { tab -> coordinator.section(moreDestinations.find { it.tab == tab }?.label ?: "Connections") },
            onSettings = { coordinator.section("Settings") }, onDismiss = { showMore = false },
            onAppearance = { showAppearance = true }, onConnections = { coordinator.section("Connections") },
            modifier = Modifier.testTag("backend.more"), connectionsModifier = Modifier.testTag("backend.more.connections"))
    }
    if (state.sample && state.section == "Voice" && state.thread == null) {
        VoiceControlsSheet(sampleVoiceState(demoMicMuted, demoSpeaker),
            onDismiss = { coordinator.section("Bots") }, onMute = { demoMicMuted = !demoMicMuted },
            onSpeaker = { demoSpeaker = !demoSpeaker }, onStop = { coordinator.section("Bots") },
            onConversation = { state.bots.find { it.name == "Coder" }?.let(coordinator::open) ?: coordinator.section("Chats") })
    }
    sampleInfo?.let { message ->
        AlertDialog(onDismissRequest = { sampleInfo = null }, containerColor = CompanionColor.VoidElevated,
            title = { Text("Sample workspace") }, text = { Text(message, style = CompanionType.Body) },
            confirmButton = { TextButton(onClick = { sampleInfo = null }) { Text("Close") } })
    }
    if (showAppearance) {
        app.hermes.companion.settings.AppearanceDestination { showAppearance = false }
    }
    if(notices) {
        val context=androidx.compose.ui.platform.LocalContext.current
        val text=remember { listOf("companion-notices.txt", "licenses/OFL-Geist.txt", "licenses/OFL-GeistMono.txt", "licenses/Apache-2.0-MaterialSymbols.txt")
            .joinToString("\n\n") { asset -> context.assets.open(asset).bufferedReader().use { it.readText() } } }
        AlertDialog(onDismissRequest={notices=false},containerColor=CompanionColor.VoidElevated,
            title={Text("Open-source notices")},text={Text(text,style=CompanionType.Caption,modifier=Modifier.heightIn(max=420.dp).verticalScroll(rememberScrollState()))},
            confirmButton={TextButton(onClick={notices=false}) {Text("Close")}})
    }
    editor?.let { BackendEditor(it=="group",state,coordinator,{editor=null}) }
}

@Composable private fun CapabilityRow(label:String,available:Boolean) {
    Row(Modifier.fillMaxWidth().heightIn(min=32.dp),horizontalArrangement=Arrangement.spacedBy(12.dp),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
        Text(label,style=CompanionType.Body,modifier=Modifier.weight(1f))
        Text(if(available) "Available" else "Not enabled",style=CompanionType.Caption.copy(color=if(available) CompanionColor.Text else CompanionColor.TextDim))
    }
}
