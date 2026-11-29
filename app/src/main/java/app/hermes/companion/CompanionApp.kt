package app.hermes.companion

import android.app.Application
import app.hermes.companion.data.local.CompanionDatabase
import app.hermes.companion.data.local.DeviceCredStore
import app.hermes.companion.data.local.OperatorCredStore
import app.hermes.companion.data.local.OutboxStore
import app.hermes.companion.data.local.StickyStore
import app.hermes.companion.data.local.TranscriptCache
import app.hermes.companion.data.remote.DashboardClient
import app.hermes.companion.data.remote.HostClientPool
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class CompanionApp : Application(), app.hermes.companion.calls.CallsRuntimeProvider {
    override val callsRuntime: app.hermes.companion.calls.CallsRuntime by lazy {
        object : app.hermes.companion.calls.CallsRuntime {
            override val store get() = callsStore
            override val calls get() = incomingCalls
            override val launchNonce get() = this@CompanionApp.launchNonce
        }
    }
    internal var conversationState: MutableStateFlow<CompanionState>? = null
    internal var conversationChat: ChatSessionManager? = null
    internal var voiceController: app.hermes.companion.voice.VoiceSessionController? = null
    /** The on-device speech model: its download state, and the transcriber a call or dictation opens. */
    val speechModels: app.hermes.companion.voice.stt.SpeechModelManager by lazy {
        app.hermes.companion.voice.stt.SpeechModelManager(java.io.File(noBackupFilesDir, "stt"), appScope,
            memoryOk = {
                // Loading takes about a gigabyte; do not start unless the phone has that much free right now.
                val info = android.app.ActivityManager.MemoryInfo()
                getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(info)
                app.hermes.companion.voice.stt.SpeechSupport.enoughMemory(info.availMem, info.lowMemory)
            },
            isMetered = { getSystemService(android.net.ConnectivityManager::class.java).isActiveNetworkMetered })
    }
    val voiceJournal by lazy { app.hermes.companion.data.local.VoiceJournal.encrypted(this) }
    val nativeBotOperations by lazy { app.hermes.companion.data.local.NativeBotOperationStore.encrypted(this) }
    /** One DashboardClient per host (A8.5): token, cookies and sockets never cross hosts. */
    private val handsStore by lazy { app.hermes.hands.client.EncryptedHandsConnectionStore(this) }
    val handsClient by lazy {
        app.hermes.hands.client.HandsClient(handsStore, companionVersion = BuildConfig.VERSION_CODE)
    }
    /** Hands' server-sent events. Collected only while notification forwarding needs them; see [HandsEventBridge]. */
    val handsEvents by lazy { app.hermes.hands.client.HandsEventStream(handsStore) }
    val clients: HostClientPool = HostClientPool { DashboardClient() }
    fun clientFor(origin: String): DashboardClient = clients.forOrigin(origin)
    lateinit var sticky: StickyStore
        private set
    lateinit var sessionMutations: app.hermes.companion.data.local.SessionMutationStore
        private set
    lateinit var roomDeliveries: app.hermes.companion.data.local.RoomDeliveryStore
        private set
    lateinit var drafts: app.hermes.companion.data.local.ComposerDraftStore
        private set
    lateinit var cache: TranscriptCache
        private set
    lateinit var outbox: OutboxStore
        private set
    lateinit var deviceCreds: DeviceCredStore
        private set
    lateinit var operatorCreds: OperatorCredStore
        private set
    lateinit var deviceNode: DeviceNodeCoordinator
        private set
    /** What the user allowed for incoming calls (off by default) and the history behind the limits. Phone only. */
    val callsStore by lazy { app.hermes.companion.calls.CallsStore(this) }
    /** Call push through the user's own ntfy server. Off until a server is set. */
    val callPush: app.hermes.companion.calls.CallPush by lazy {
        app.hermes.companion.calls.UnifiedPushCalls(
            store = callsStore, port = app.hermes.companion.calls.AndroidPushPort(this), scope = appScope,
            api = { origin -> deviceCreds.load(origin)?.let { cred -> clientFor(origin).also { it.companionAuth = "${cred.deviceId}:${cred.credential}" }.let { app.hermes.companion.data.remote.CallsApi(it) } } },
            origins = { deviceCreds.loadAll().map { it.origin } },
            onInvitation = { origin, id -> incomingCalls.onNotice(origin, id) },
        )
    }
    /** Hermes calls you: receives a notice, checks the phone's own consent and limits, rings. */
    val incomingCalls: app.hermes.companion.calls.IncomingCalls by lazy {
        val notifier = app.hermes.companion.calls.AndroidCallNotifier(this)
        app.hermes.companion.calls.IncomingCalls(
            store = callsStore, scope = appScope, notifier = notifier,
            api = { origin ->
                deviceCreds.load(origin)?.let { cred ->
                    // The lane may not be open yet (a push woke the app): the credential must still reach the host.
                    clientFor(origin).also { it.companionAuth = "${cred.deviceId}:${cred.credential}" }.let { app.hermes.companion.data.remote.CallsApi(it) }
                }
            },
            deviceId = { origin -> deviceCreds.load(origin)?.deviceId },
            inCall = { voiceController?.isActive == true },
            dndActive = { app.hermes.companion.calls.IncomingCalls.dndActive(this) },
            endCall = { voiceController?.stopStream() },
            connecting = { conversationState?.value?.voiceCallPhase == app.hermes.companion.model.NativeCallPhase.CONNECTING },
        )
    }

    // The guard is a backstop: an unexpected failure in background work is logged, not fatal. See AppCoroutineGuard.
    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + AppCoroutineGuard)

    /**
     * Per-process secret stamped on PendingIntents this app creates (wake notification,
     * stay-connected notification). An intent carrying it is ours; anything else that reaches
     * MainActivity with a deep link or origin extra is external and needs user confirmation.
     */
    val launchNonce: String = java.util.UUID.randomUUID().toString()
    var watchJob: Job? = null
    var hudJob: Job? = null
    var fleetHealthJob: Job? = null
    /** When false, fleet health waits on this flow instead of spinning (A8.4). */
    val fleetHealthForeground = MutableStateFlow(true)
    /** ntfy wake subscriptions, one per host with a topic. */
    val wakeJobs: MutableMap<String, Job> = mutableMapOf()

    override fun onCreate() {
        super.onCreate()
        sticky = StickyStore(this)
        drafts = app.hermes.companion.data.local.ComposerDraftStore.encrypted(this)
        roomDeliveries = app.hermes.companion.data.local.RoomDeliveryStore.encrypted(this)
        sessionMutations = app.hermes.companion.data.local.SessionMutationStore.create(this)
        val db = CompanionDatabase.create(this)
        cache = TranscriptCache(db)
        outbox = OutboxStore(db)
        deviceCreds = DeviceCredStore.encrypted(this)
        operatorCreds = OperatorCredStore.encrypted(this)
        deviceNode = DeviceNodeCoordinator(this, clients, deviceCreds, sticky, appScope)
        // Create the five notification channels up front (A27.1). On the hot path a ping would
        // otherwise race channel creation, and the user could not find them in Settings to tune
        // until one had already fired.
        runCatching { WakeNotifier.ensureChannels(this) }
        // Calls: a Do Not Disturb change resyncs the host's copy of the policy while the app runs. The phone re-checks DND at ring time anyway.
        runCatching {
            androidx.core.content.ContextCompat.registerReceiver(this, object : android.content.BroadcastReceiver() {
                override fun onReceive(context: android.content.Context, intent: android.content.Intent) {
                    if (callsStore.policy().enabled) appScope.launch { incomingCalls.syncPolicy(deviceCreds.loadAll().map { it.origin }) }
                }
            }, android.content.IntentFilter(android.app.NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED), androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        }
        // Calls: after a kill, free the host of a call that was answered and never ended, and count rings that ran out unseen.
        appScope.launch { runCatching { incomingCalls.recoverAfterRestart() } }
        // Calls: bring the push registration back after a restart. Does nothing until the user sets a ntfy server.
        runCatching { if (callsStore.pushServer.isNotBlank()) callPush.refresh() }
        if (sticky.stayConnected || sticky.notifStreamEnabled) {
            val stay = android.content.Intent(this, StayConnectedService::class.java)
            runCatching { androidx.core.content.ContextCompat.startForegroundService(this, stay) }
        }
    }

    /** Display name for a host: gateway-book name, else bare host. */
    fun hostName(origin: String?): String {
        if (origin.isNullOrBlank()) return ""
        return operatorCreds.hostName(origin)
    }
}
