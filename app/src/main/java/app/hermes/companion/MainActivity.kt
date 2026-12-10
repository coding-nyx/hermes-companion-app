package app.hermes.companion

import app.hermes.companion.calls.AppCallsSettings
import app.hermes.companion.calls.IncomingCallActivity
import app.hermes.companion.calls.LocalCallsSettings
import app.hermes.companion.backend.BackendWorkspaceScreen
import android.Manifest
import android.app.KeyguardManager
import android.content.Intent
import android.content.ComponentName
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.WindowManager
import app.hermes.companion.domain.WakePolicy
import app.hermes.companion.model.ChatBlock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.fragment.app.FragmentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.content.FileProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import app.hermes.companion.device.LiveOverlay
import app.hermes.companion.settings.CompanionAppTheme
import app.hermes.companion.settings.SpeechModelDialog
import app.hermes.companion.settings.CompanionSystemBars
import app.hermes.companion.domain.DeviceLanePolicy
import app.hermes.companion.domain.PrivilegePolicy
import app.hermes.companion.model.DeviceArm
import app.hermes.companion.voice.VoiceInputManager
import app.hermes.companion.voice.WakeWordService

class MainActivity : FragmentActivity() {
    private val reconnectNonce = MutableStateFlow(0)

    /** Shared RequestPermission launcher — Activity-scoped to avoid Compose requestCode overflow. */
    private var pendingPermissionAction: (() -> Unit)? = null
    private var pendingPermissionDeny: (() -> Unit)? = null
    /** Android will no longer show the nearby-devices prompt, so the picker sends the user to Settings instead. */
    private var nearbyBlocked by mutableStateOf(false)
    private lateinit var permissionLauncher: ActivityResultLauncher<String>
    private lateinit var handsConnectLauncher: ActivityResultLauncher<Intent>

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        handsConnectLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                val token = result.data?.getStringExtra("hands_token")
                val endpoint = result.data?.getStringExtra("hands_endpoint")
                if (!token.isNullOrBlank() && !endpoint.isNullOrBlank()) lifecycleScope.launch {
                    (application as CompanionApp).deviceNode.connectExternalHands(token, endpoint)
                }
            }
        }
        permissionLauncher = registerForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) { granted ->
            if (granted) pendingPermissionAction?.invoke() else pendingPermissionDeny?.invoke()
            pendingPermissionAction = null
            pendingPermissionDeny = null
        }
        enableEdgeToEdge()

        // Enable display wake and show when locked for privileged companion access
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
            )
        }

        val app = application as CompanionApp
        // Only intents this process minted (wake / stay-connected notifications) carry the nonce.
        // Anything else is another app: origin extras are ignored and deep links need confirmation.
        val originExtra = if (trusted(intent, app)) intent.getStringExtra(EXTRA_ORIGIN) else null
        val autoConnect = intent.getBooleanExtra(EXTRA_AUTOCONNECT, originExtra != null)
        setContent {
            CompanionAppTheme {
              androidx.compose.runtime.CompositionLocalProvider(
                  LocalCallsSettings provides remember { AppCallsSettings(app, applicationContext, lifecycleScope) }) {
                CompanionSystemBars(window)
                val vm: CompanionViewModel = viewModel(factory = CompanionViewModel.factory(app))
                val openHands: () -> Unit = {
                    val launch = packageManager.getLaunchIntentForPackage("app.hermes.hands")
                    if (launch == null) vm.noteError("Hands is not installed.")
                    else runCatching { startActivity(launch) }.onFailure { vm.noteError("Could not open Hands.") }
                }
                val openHandsRecorder: () -> Unit = {
                    val launch = packageManager.getLaunchIntentForPackage("app.hermes.hands")
                    if (launch == null) vm.noteError("Hands is not installed.")
                    else runCatching {
                        startActivity(launch.putExtra("hands_page", "recorder"))
                    }.onFailure { vm.noteError("Could not open Hands.") }
                }
                val state by vm.state.collectAsStateWithLifecycle()
                fun isHandsInstalled() = packageManager.getLaunchIntentForPackage("app.hermes.hands") != null
                var handsInstalled by remember { mutableStateOf(isHandsInstalled()) }
                val backendState by vm.backendWorkspace.state.collectAsStateWithLifecycle()
                val reconnect by reconnectNonce.collectAsStateWithLifecycle()
                val overlay = remember { LiveOverlay(app) }
                // Activity-result pickers briefly ON_STOP the activity; skip biometric lock while outstanding.
                var pickerOutstanding by remember { mutableStateOf(false) }
                DisposableEffect(Unit) {
                    onDispose {
                        overlay.hide()
                    }
                }

                val lifecycleOwner = LocalLifecycleOwner.current
                LaunchedEffect(lifecycleOwner, state.externalHands) {
                    if (state.externalHands) lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                        while (true) {
                            app.handsClient.refresh()
                            delay(3_000)
                        }
                    }
                }
                DisposableEffect(lifecycleOwner, pickerOutstanding) {
                    val observer = LifecycleEventObserver { _, event ->
                        if (event == Lifecycle.Event.ON_START) vm.setFleetHealthForeground(true)
                        if (event == Lifecycle.Event.ON_STOP) {
                            vm.setFleetHealthForeground(false)
                            vm.cancelDictation()
                            if (!pickerOutstanding) vm.lockIfEnabled()
                        }
                        if (event == Lifecycle.Event.ON_RESUME) {
                            handsInstalled = isHandsInstalled()
                            app.deviceNode.refreshExternalHands()
                            vm.setOverlayGranted(LiveOverlay.allowed(this@MainActivity))
                            vm.setNotifyGranted(notifyAllowed())

                            if (state.lockedAccess) {
                                val km = getSystemService(KeyguardManager::class.java)
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                    km?.requestDismissKeyguard(this@MainActivity, null)
                                }
                            }
                        }
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
                }

                LaunchedEffect(reconnect, originExtra, autoConnect) {
                    val own = trusted(intent, app)
                    val origin = (if (own) intent.getStringExtra(EXTRA_ORIGIN) else null) ?: originExtra
                    val auto = own && intent.getBooleanExtra(EXTRA_AUTOCONNECT, autoConnect)
                    if (origin != null) {
                        vm.onOriginChange(origin)
                        if (auto) vm.connect(origin)
                    } else if (state.origin == null && state.originInput.isNotBlank()) {
                        vm.connect()
                    }
                }

                LaunchedEffect(reconnect, intent.dataString, intent.action) {
                    val rawUri = intent.dataString.orEmpty()
                    WakePolicy.parsePairDeepLink(rawUri)?.let { pairLink ->
                        // BROWSABLE: any page or app can fire this, and pairing grants the named host a
                        // device lane. Never pair on an external intent without the user confirming the host.
                        if (trusted(intent, app)) vm.pairWithLink(pairLink.origin, pairLink.code, pairLink.profile)
                        else vm.requestPairLink(pairLink.origin, pairLink.code, pairLink.profile)
                        intent.data = null
                        return@LaunchedEffect
                    }
                    WakePolicy.parseDeepLink(rawUri)?.let { link ->
                        if (trusted(intent, app)) {
                            vm.openNotificationLink(link.origin, link.profile, link.sessionId, link.roomId)
                        } else vm.requestDeepLink(link.origin, link.profile, link.sessionId, link.roomId)
                        // Consume so a config change does not replay the request.
                        intent.data = null
                    }
                }

                // An incoming call was answered on its own screen: take the user into that call's conversation and start voice.
                // The app lock still applies: voice never starts behind the lock overlay. The answer waits for the unlock, then continues.
                LaunchedEffect(reconnect, intent.action, state.appLocked) {
                    if (intent.action != IncomingCallActivity.ACTION_ANSWER_CALL || !trusted(intent, app)) return@LaunchedEffect
                    if (state.appLocked) return@LaunchedEffect
                    val id = intent.getStringExtra(IncomingCallActivity.EXTRA_ID).orEmpty()
                    intent.action = null
                    app.incomingCalls.answeredCall()?.takeIf { it.id == id }?.let { vm.answerCall(it) }
                }

                // Share-to-Companion: hold shared text until a conversation is open, then put it in
                // that conversation's draft. Never sent automatically; host and profile are untouched.
                var pendingShare by rememberSaveable { mutableStateOf<String?>(null) }
                LaunchedEffect(reconnect, intent.action) {
                    SharedText.from(intent)?.let { shared ->
                        pendingShare = shared
                        // Consume so a config change or recreation does not paste it twice.
                        intent.action = null
                        intent.removeExtra(Intent.EXTRA_TEXT)
                    }
                }
                LaunchedEffect(pendingShare, backendState.visible, backendState.thread?.id, backendState.loadingHistory,
                    state.origin, state.openSessionId, state.openRoomId) {
                    val shared = pendingShare ?: return@LaunchedEffect
                    if (vm.acceptSharedText(shared)) pendingShare = null
                }

                // Wake notifications are posted by SyncManager at application scope so they
                // still fire with the UI gone; nothing to do here.

                LaunchedEffect(state.stayConnected, state.notifStreamEnabled) {
                    val stay = Intent(app, StayConnectedService::class.java)
                    if (state.stayConnected || state.notifStreamEnabled) {
                        runCatching { ContextCompat.startForegroundService(app, stay) }
                    } else {
                        app.stopService(stay)
                    }
                }

                // HandsService follows arm state inside DeviceNodeCoordinator; the Activity only owns the overlay.
                LaunchedEffect(state.arm) {
                    if (state.arm == DeviceArm.DISARMED) overlay.hide() else overlay.show()
                }

                val photoPicker = rememberLauncherForActivityResult(
                    ActivityResultContracts.PickVisualMedia(),
                ) { uri ->
                    pickerOutstanding = false
                    uri?.let {
                        vm.queueAttachment(
                            it,
                            contentResolver.getType(it) ?: "image/jpeg",
                            displayName(it),
                        )
                    }
                }
                val videoPicker = rememberLauncherForActivityResult(
                    ActivityResultContracts.PickVisualMedia(),
                ) { uri ->
                    pickerOutstanding = false
                    uri?.let {
                        vm.queueAttachment(
                            it,
                            contentResolver.getType(it) ?: "video/mp4",
                            displayName(it),
                        )
                    }
                }
                val filePicker = rememberLauncherForActivityResult(
                    ActivityResultContracts.OpenDocument(),
                ) { uri ->
                    pickerOutstanding = false
                    uri?.let {
                        runCatching {
                            contentResolver.takePersistableUriPermission(
                                it,
                                Intent.FLAG_GRANT_READ_URI_PERMISSION,
                            )
                        }
                        vm.queueAttachment(
                            it,
                            contentResolver.getType(it) ?: "application/octet-stream",
                            displayName(it),
                        )
                    }
                }
                var cameraUri by remember { mutableStateOf<Uri?>(null) }
                val takePicture = rememberLauncherForActivityResult(
                    ActivityResultContracts.TakePicture(),
                ) { ok ->
                    pickerOutstanding = false
                    if (ok) cameraUri?.let { vm.queueAttachment(it, "image/jpeg", "camera.jpg") }
                }
                val launchCamera: () -> Unit = {
                    val file = java.io.File(cacheDir, "camera_${System.currentTimeMillis()}.jpg")
                    val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.files", file)
                    cameraUri = uri
                    takePicture.launch(uri)
                }
                val gate = remember { BiometricGate(this@MainActivity) }
                DisposableEffect(state.appLocked) {
                    if (state.appLocked) {
                        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    } else {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    }
                    onDispose { }
                }
                LaunchedEffect(state.appLocked) {
                    if (state.appLocked) {
                        gate.authenticate(
                            title = "Unlock Hermes Deck",
                            onSuccess = vm::unlock,
                            onFail = { msg -> if (msg.isNotBlank()) vm.noteError(msg) },
                        )
                    }
                }

                val withMicrophonePermission: (() -> Unit) -> Unit = { action ->
                    if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                        action()
                    } else {
                        pendingPermissionAction = action
                        pendingPermissionDeny = { vm.cancelDictation("Microphone permission denied") }
                        permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    }
                }
                // Headsets: Android lists Bluetooth audio devices only to an app that holds the nearby-devices permission.
                val audioRoutes = AudioRouteActions(
                    onSelect = vm::selectVoiceRoute,
                    onClearNotice = vm::clearVoiceRouteNotice,
                    onAllowBluetooth = {
                        if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
                            vm.refreshVoiceRoutes()
                        } else if (nearbyBlocked) {
                            startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
                        } else {
                            pendingPermissionAction = { nearbyBlocked = false; vm.refreshVoiceRoutes() }
                            // After a refusal Android stops showing the prompt once it no longer offers a rationale.
                            pendingPermissionDeny = { nearbyBlocked = !shouldShowRequestPermissionRationale(Manifest.permission.BLUETOOTH_CONNECT) }
                            permissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
                        }
                    },
                    nearbyBlocked = nearbyBlocked,
                )
                val withStudioMicrophonePermission: (() -> Unit) -> Unit = { action ->
                    val target = runCatching { studioVoiceTarget(vm.backendWorkspace.state.value) }
                        .onFailure { vm.noteError(it.message) }.getOrNull()
                    if (target != null) withMicrophonePermission {
                        if (target.stillSelected(vm.backendWorkspace.state.value)) action()
                    }
                }
                // Each start asks about the speech model first and the microphone second. Ending a call is never blocked.
                val toggleVoiceStream: () -> Unit = {
                    vm.cancelDictation()
                    if (vm.state.value.isVoiceStreamActive || !vm.speechBlocked()) withMicrophonePermission { vm.toggleVoiceStream() }
                }
                val dictate: () -> Unit = {
                    if (vm.state.value.isListeningVoice) vm.cancelDictation()
                    else if (!vm.speechBlocked()) withMicrophonePermission { vm.beginDictation() }
                }

                Box(Modifier.fillMaxSize()) {
                if (backendState.visible) BackendWorkspaceScreen(backendState,vm.backendWorkspace,
                    onExit = { if (state.origin == null) finish() else vm.backendWorkspace.hide() },onHermesTools = vm::openHermesControls, onHermesSoftware = vm::openHermesSoftware,
                    onHermesDestination = vm::openHermesDestination,
                    companionState = state,
                    onStartOrOpenVoice = {
                        if (vm.state.value.isVoiceStreamActive || !vm.speechBlocked()) withStudioMicrophonePermission { vm.startStudioVoice() }
                    },
                    onToggleVoiceMicrophone = vm::toggleVoiceMicrophone,
                    audioRoutes = audioRoutes,
                    onStopVoiceStream = { vm.stopVoiceStream() },
                    onReturnToVoiceConversation = vm::returnToStudioVoiceConversation,
                    onStopVoicePlayback = vm::stopVoicePlayback,
                    onVoiceClick = {
                        if (vm.state.value.isListeningVoice) vm.cancelDictation()
                        else if (!vm.speechBlocked()) withStudioMicrophonePermission { vm.beginStudioDictation() }
                    },
                    onCancelDictation = { vm.cancelDictation() },
                    onReadAloud = vm::readStudioMessageAloud,
                    onDismissVoiceNotice = vm::dismissVoiceNotice,
                    onRetryReadAloud = vm::retryReadAloud)
                else CompanionShell(
                    state = state,
                    onOriginChange = vm::onOriginChange,
                    onUsernameChange = vm::onUsernameChange,
                    onPasswordChange = vm::onPasswordChange,
                    onConnect = { vm.connect() },
                    onSelectConnectGateway = vm::selectConnectChoice,
                    onForgetConnectGateway = vm::forgetConnectChoice,
                    onSelectProfile = vm::selectProfile,
                    botActions = vm.botActions,
                    onTab = vm::selectTab,
                    onOpenSession = vm::openSession,
                    onNewThread = vm::newThread,
                    onResumeLocalDraft = vm::resumeLocalDraft,
                    onRenameSession = vm::renameSession,
                    onPinSession = vm::pinSession,
                    onArchiveSession = vm::archiveSession,
                    onBranchSession = vm::branchSession,
                    onSessionContext = vm::showSessionContext,
                    onDismissSessionContext = vm::dismissSessionContext,
                    onSessionControls = vm::showSessionControls,
                    onDismissSessionControls = vm::dismissSessionControls,
                    onSetSessionSetting = vm::setSessionSetting,
                    onRedirectSession = vm::redirectSession,
                    onNativeCommand = vm::dispatchNativeCommand,
                    onRetryMessage = vm::retryMessage,
                    onRetrySessions = vm::reloadSessions,
                    onThreadSort = vm::setThreadSort,
                    onToggleArchived = vm::setShowArchived,
                    onDismissError = { vm.noteError(null) },
                    onDismissVoiceNotice = vm::dismissVoiceNotice,
                    onRetryReadAloud = vm::retryReadAloud,
                    onRequestDelete = vm::requestDelete,
                    onConfirmDelete = vm::confirmDelete,
                    onCancelDelete = vm::cancelDelete,
                    onCloseChat = vm::closeChat,
                    onOpenRoom = vm::openRoom,
                    onNewRoom = { vm.toggleRoomCreate(true) },
                    onCreateRoom = vm::createRoom,
                    onRoomPause = vm::pauseRoom,
                    onRoomContinue = vm::continueRoom,
                    onRoomSummarize = { vm.summarizeRoom() },
                    onRoomAddParticipant = vm::addRoomParticipant,
                    onRoomRemoveParticipant = vm::removeRoomParticipant,
                    onRoomRename = vm::renameRoom,
                    onLinkHost = vm::linkHost,
                    onUnlinkPeer = vm::unlinkPeer,
                    onAgentRefresh = { vm.refreshAgentSessions(); vm.refreshAgentTools(force = true) },
                    onAgentToggleNew = vm::toggleAgentNew,
                    onAgentStart = { tool, cwd, prompt, mode -> vm.startAgent(tool, cwd, prompt, mode) },
                    onAgentSubmit = vm::agentSubmit,
                    onAgentBrowse = { path, hidden -> vm.browseAgentDirs(path, hidden) },
                    onAgentApprove = vm::agentApprove,
                    onAgentOpen = vm::openAgent,
                    onAgentClose = vm::closeAgent,
                    onAgentInput = vm::setAgentInput,
                    onAgentSendText = vm::agentSendText,
                    onAgentKey = vm::agentSendKey,
                    onAgentKill = vm::killAgent,
                    onAgentForget = vm::forgetAgent,
                    onAgentCols = vm::setAgentCols,
                    onDismissRoomCreate = { vm.toggleRoomCreate(false) },
                    onDeleteRoom = vm::deleteRoom,
                    onMention = vm::mentionRoom,
                    onDraftChange = vm::onDraftChange,
                    onSend = vm::send,
                    onInterrupt = vm::interrupt,
                    onApproval = { choice ->
                        val prompt = state.approval
                        if (prompt != null && PrivilegePolicy.requiresPresence(prompt.kind, prompt.command, choice)) {
                            gate.authenticate(
                                title = "Confirm ${prompt.kind}",
                                subtitle = prompt.command.take(120),
                                onSuccess = {
                                    dismissKeyguardIfNeeded()
                                    vm.respondApproval(choice)
                                },
                                onFail = { msg -> if (msg.isNotBlank()) vm.noteError(msg) },
                            )
                        } else {
                            vm.respondApproval(choice)
                        }
                    },
                    onLoadOlder = vm::loadOlder,
                    onRewind = vm::beginRewind,
                    onCancelRewind = vm::cancelRewind,
                    onRegenerate = vm::regenerate,
                    onPair = vm::startPair,
                    onPairLink = vm::requestPairLink,
                    onRepairPair = vm::repair,
                    onApprovePair = vm::approvePair,
                    onCancelPair = vm::cancelPair,
                    onRevokePair = vm::revokePair,
                    onArm = openHands,
                    onDisarm = vm::disarm,
                    onConnectHands = {
                        runCatching {
                            handsConnectLauncher.launch(Intent().setComponent(ComponentName("app.hermes.hands", "app.hermes.hands.ConnectActivity"))
                                .putExtra("caller_label", "Hermes Deck")
                                .putStringArrayListExtra("hands_protected_packages", ArrayList((app.sticky.protectedPackages + state.protectedCustom).toSortedSet())))
                        }.onFailure { vm.noteError("Install or open Hands, then connect it from Device.") }
                    },
                    onDisconnectHands = { app.deviceNode.disconnectExternalHands() },
                    onOpenHands = openHands,
                    onOpenHandsRecorder = openHandsRecorder,
                    handsInstalled = handsInstalled,
                    onCheckHandsInstalled = {
                        handsInstalled = isHandsInstalled()
                        if (!handsInstalled) vm.noteError("Hands still isn't installed on this phone.")
                    },
                    onEnableA11y = openHands,
                    onDisableA11y = openHands,
                    onEnableOverlay = openHands,
                    onRequestSmsPermission = openHands,
                    onOpenSmsSettings = openHands,
                    privateEntryActive = state.externalHandsPrivacy,
                    onOpenPrivateEntry = openHands,
                    onEnableNls = openHands,
                    onToggleNotifStream = vm::toggleNotifStream,
                    onSetStreamApp = vm::setNotifStreamApp,
                    onSetStreamContent = vm::setNotifStreamContent,
                    onToggleStreamCalls = vm::toggleNotifStreamCalls,
                    onSetStreamRetention = vm::setNotifStreamRetention,
                    onPickStreamOrigin = vm::setNotifStreamOrigin,
                    onPickStreamProfile = vm::setNotifStreamProfile,
                    onToggleTranscriptStream = vm::toggleTranscriptStream,
                    onPickTranscriptOrigin = vm::setTranscriptStreamOrigin,
                    onPickTranscriptProfile = vm::setTranscriptStreamProfile,
                    onEnableNotify = {
                        if (Build.VERSION.SDK_INT >= 33) {
                            pendingPermissionAction = {
                                vm.setNotifyGranted(notifyAllowed())
                            }
                            pendingPermissionDeny = {
                                vm.setNotifyGranted(notifyAllowed())
                            }
                            permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        } else {
                            vm.setNotifyGranted(true)
                        }
                    },
                    onNtfyTopicChange = vm::onNtfyTopicChange,
                    onSaveNtfy = vm::saveNtfy,
                    onToggleStay = vm::toggleStayConnected,
                    onToggleKeepA11y = vm::toggleKeepA11yOn,
                    onDisconnect = vm::disconnect,
                    onToggleAwakeOnVoice = vm::toggleAwakeOnVoice,
                    onToggleLockedAccess = vm::toggleLockedAccess,
                    onToggleBiometricLock = {
                        val enabling = !state.biometricLock
                        gate.authenticate(
                            title = if (enabling) "Enable biometric lock" else "Disable biometric lock",
                            onSuccess = { vm.setBiometricLock(enabling) },
                            onFail = { msg -> if (msg.isNotBlank()) vm.noteError(msg) },
                        )
                    },
                    onRenameDevice = vm::renameDeviceLabel,
                    onAddProtected = vm::addProtectedPackage,
                    onRemoveProtected = { pkg ->
                        gate.authenticate(
                            title = "Remove denylist rule",
                            subtitle = pkg,
                            onSuccess = { vm.removeProtectedPackage(pkg) },
                            onFail = { msg -> if (msg.isNotBlank()) vm.noteError(msg) },
                        )
                    },
                    onConfirmDeepLink = vm::confirmDeepLink,
                    onDismissDeepLink = vm::dismissDeepLink,
                    onConfirmPairLink = vm::confirmPairLink,
                    onDismissPairLink = vm::dismissPairLink,
                    onExecuteTerminal = vm::executeTerminal,
                    onClearTerminal = vm::clearTerminalLogs,
                    onRefreshGit = vm::loadGitStatus,
                    onSelectGitFile = vm::loadGitDiff,
                    onCloseGitDiff = vm::closeGitDiff,
                    onStageGitFile = vm::stageGitFile,
                    onCommitGit = vm::commitGit,
                    onRefreshCron = vm::loadCronJobs,
                    onTriggerCron = vm::triggerCronJob,
                    onToggleCron = vm::toggleCronJob,
                    onDeleteCron = vm::deleteCronJob,
                    onSwitchModel = vm::switchModel,
                    onRefreshModels = vm::loadModelCatalog,
                    onSelectGateway = vm::selectGateway,
                    onAddGateway = vm::addSavedGateway,
                    onConnectionMode = vm::setConnectionMode,
                    onBackendConnections = vm::showBackendConnections,
                    onExploreSample = vm.backendWorkspace::sample,
                    hermesUpdate = vm.hermesUpdateActions,
                    onReadAloud = vm::readMessageAloud,
                    onSpeechChoice = vm::setSpeechChoice,
                    speechModel = vm.speechModelActions,
                    onRefreshVoiceSettings = vm::loadVoiceSettings, onSaveVoiceSettings = vm::saveVoiceSettings,
                    onVoicePacing = vm::setVoicePacing, onStopVoicePlayback = vm::stopVoicePlayback, onLoadVoiceOptions = vm::loadVoiceOptions,
                    onVoiceClick = dictate,
                    onToggleVoiceStream = toggleVoiceStream,
                    audioRoutes = audioRoutes,
                    onToggleVoiceMicrophone = vm::toggleVoiceMicrophone,
                    onStopVoiceStream = { vm.stopVoiceStream() },
                    onReturnToVoiceConversation = vm::returnToVoiceConversation,
                    onToggleAttach = vm::toggleAttach,
                    onPickPhoto = {
                        pickerOutstanding = true
                        photoPicker.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                        )
                    },
                    onPickCamera = {
                        pickerOutstanding = true
                        if (ContextCompat.checkSelfPermission(
                                this@MainActivity,
                                Manifest.permission.CAMERA,
                            ) == PackageManager.PERMISSION_GRANTED
                        ) {
                            launchCamera()
                        } else {
                            pendingPermissionAction = { launchCamera() }
                            pendingPermissionDeny = { pickerOutstanding = false }
                            permissionLauncher.launch(Manifest.permission.CAMERA)
                        }
                    },
                    onPickVideo = {
                        pickerOutstanding = true
                        videoPicker.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly),
                        )
                    },
                    onPickFile = {
                        pickerOutstanding = true
                        filePicker.launch(arrayOf("*/*"))
                    },
                    onRemoveAttachment = vm::removeAttachment,
                    onOpenMedia = { openMedia(it) },
                    onFetchMedia = vm::fetchMedia,
                )
                if (state.appLocked) {
                    BiometricLockOverlay(
                        onUnlock = {
                            gate.authenticate(
                                title = "Unlock Hermes Deck",
                                onSuccess = vm::unlock,
                                onFail = { msg -> if (msg.isNotBlank()) vm.noteError(msg) },
                            )
                        },
                    )
                }
                // Dictation or a voice start that needs the speech model asks here, over either shell.
                if (state.speechModelPrompt && !state.appLocked) SpeechModelDialog(
                    state.speechModel, vm.speechModelActions, onDismiss = vm::dismissSpeechModelPrompt)
                }
              }
            }
        }
    }

    private fun dismissKeyguardIfNeeded() {
        val km = getSystemService(KeyguardManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && km?.isKeyguardLocked == true) {
            km.requestDismissKeyguard(this, null)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        reconnectNonce.value++
    }

    override fun onResume() {
        super.onResume()
        // Coming back from Settings after allowing nearby devices: list the Bluetooth headsets without another tap.
        (application as CompanionApp).voiceController?.refreshRoutes()
    }

    private fun trusted(intent: Intent?, app: CompanionApp): Boolean =
        intent?.getStringExtra(EXTRA_NONCE) == app.launchNonce

    private fun notifyAllowed(): Boolean {
        if (Build.VERSION.SDK_INT < 33) return true
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun displayName(uri: Uri): String {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val name = cursor.getString(0)
                if (!name.isNullOrBlank()) return name
            }
        }
        return uri.lastPathSegment ?: "file"
    }

    private fun openMedia(block: ChatBlock) {
        val url = block.url
        if (url.isBlank()) return
        val intent = when {
            url.startsWith("http") -> Intent(Intent.ACTION_VIEW, Uri.parse(url))
            java.io.File(url).isFile -> Intent(Intent.ACTION_VIEW).apply {
                val uri = FileProvider.getUriForFile(
                    this@MainActivity,
                    "$packageName.files",
                    java.io.File(url),
                )
                setDataAndType(uri, block.mime.ifBlank { "*/*" })
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            else -> return
        }
        runCatching { startActivity(intent) }
    }

    companion object {
        const val EXTRA_ORIGIN = "origin"
        const val EXTRA_AUTOCONNECT = "autoconnect"
        const val EXTRA_NONCE = "launch_nonce"
    }
}
