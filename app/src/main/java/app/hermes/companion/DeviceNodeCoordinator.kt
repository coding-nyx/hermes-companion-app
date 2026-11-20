package app.hermes.companion

import android.os.Build

import android.content.Intent
import android.util.Base64
import androidx.core.content.ContextCompat
import app.hermes.companion.data.local.DeviceCredStore
import app.hermes.companion.data.local.NotificationOutboxStore
import app.hermes.companion.data.local.StickyStore
import app.hermes.companion.data.remote.DashboardClient
import app.hermes.companion.data.remote.DashboardException
import app.hermes.companion.data.remote.HostClientPool
import app.hermes.companion.device.CompanionAccessibilityService
import app.hermes.companion.device.DeviceObservationException
import app.hermes.companion.device.ScreenObservation
import app.hermes.companion.device.DirectToolbox
import app.hermes.companion.device.HandsBridge
import app.hermes.companion.device.HandsKeepAwake
import app.hermes.companion.device.DevicePrivacy
import app.hermes.companion.device.FileToolbox
import app.hermes.companion.device.IntentToolbox
import app.hermes.companion.device.HandsService
import app.hermes.companion.device.NotifActions
import app.hermes.companion.device.NotifStreamBus
import app.hermes.companion.device.SpeechToolbox
import app.hermes.companion.device.SystemToolbox
import app.hermes.companion.device.NotifStreamEvent
import app.hermes.companion.device.StopStreamReceiver
import app.hermes.companion.device.TelephonyToolbox
import app.hermes.companion.domain.NotificationDeliveryPolicy
import app.hermes.companion.domain.NotificationCapturePolicy
import app.hermes.companion.domain.NotificationStreamPolicy
import app.hermes.companion.domain.WakePolicy
import app.hermes.companion.domain.CompactTree
import app.hermes.companion.domain.DeviceArming
import app.hermes.companion.domain.DeviceAudit
import app.hermes.companion.domain.DeviceAuditRow
import app.hermes.companion.domain.DeviceGestures
import app.hermes.companion.domain.JsonText
import app.hermes.companion.domain.DeviceLanePolicy
import app.hermes.companion.domain.JsonArgs
import app.hermes.companion.domain.OriginPolicy
import app.hermes.companion.domain.PairingPolicy
import app.hermes.companion.domain.SwipeSpec
import app.hermes.companion.model.DeviceArm
import app.hermes.companion.model.DeviceCommand
import app.hermes.companion.model.DeviceCred
import app.hermes.companion.model.DeviceResult
import app.hermes.companion.model.PairingPhase
import app.hermes.companion.model.ScreenSafeArea
import app.hermes.companion.model.SnapshotNode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock

/** Everything the phone knows about itself as a device node. Mirrored into the UI by the ViewModel. */
data class DeviceNodeState(
    val pairingPhase: PairingPhase = PairingPhase.IDLE,
    val pairingCode: String = "",
    val deviceId: String? = null,
    val deviceLabel: String = "",
    val deviceProfileId: String? = null,
    val laneOpen: Boolean = false,
    val a11yBound: Boolean = false,
    val a11yListed: Boolean? = null,
    val a11yOffRequested: Boolean = false,
    val foregroundApp: String = "",
    val lastAudit: String = "",
    val arm: DeviceArm = DeviceArm.DISARMED,
    val armPending: Boolean = false,
    val protectedCustom: List<String> = emptyList(),
    val protectedError: String? = null,
    /** Hosts this phone is paired with (normalised origins) and the lanes currently open (A8.5). */
    val pairedHosts: List<String> = emptyList(),
    val openLanes: Set<String> = emptySet(),
    val notifStreamEnabled: Boolean = false,
    val notifStreamApps: Set<String> = emptySet(),
    val notifStreamContent: String = "metadata",
    val notifStreamRetentionMinutes: Int = 15,
    val notifStreamCalls: Boolean = true,
    val notifStreamDelivery: String = "Off",
    val notifStreamOrigin: String? = null,
    val notifStreamProfile: String? = null,
    val nlsBound: Boolean = false,
    val notifLastAgeMs: Long? = null,
)

/**
 * Application-scoped device node (A7.4).
 *
 * Owns arming, the idle auto-disarm timer, the kill-switch foreground service, the device WSS
 * lane, command policy + execution, the audit line and pairing. All of it runs in the app scope,
 * so an armed phone still auto-disarms after [DeviceLanePolicy.IDLE_DISARM_MS] when MainActivity
 * and its ViewModel are long gone. The phone is the source of truth: Hermes can never re-arm.
 */
class DeviceNodeCoordinator(
    private val app: CompanionApp,
    private val clients: HostClientPool,
    private val deviceCreds: DeviceCredStore,
    private val sticky: StickyStore,
    private val scope: CoroutineScope,
) {
    init { DevicePrivacy.initialize(app) }
    private val _state = MutableStateFlow(
        DeviceNodeState(
            protectedCustom = sticky.protectedPackages.sorted(),
            pairedHosts = deviceCreds.loadAll().map { it.origin },
            notifStreamEnabled = sticky.notifStreamEnabled,
            notifStreamApps = sticky.notifStreamApps,
            notifStreamContent = sticky.notifStreamContent,
            notifStreamRetentionMinutes = sticky.notifStreamRetentionMinutes,
            notifStreamCalls = sticky.notifStreamCalls,
            notifStreamOrigin = sticky.notifStreamTargetOrigin(),
            notifStreamProfile = sticky.notifStreamTargetOrigin()?.let { sticky.notifStreamProfileFor(it) },
            nlsBound = NotifStreamBus.listenerBound,
        ),
    )
    val state: StateFlow<DeviceNodeState> = _state

    /** Pairing failures and the like; the UI surfaces them in its shared error slot. */
    private val _errors = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val errors: SharedFlow<String> = _errors

    @Volatile
    private var origin: String? = null
    private val lanes = mutableMapOf<String, Job>()
    private fun client(origin: String): DashboardClient = clients.forOrigin(origin)
    private var idleJob: Job? = null
    private val handsKeepAwake by lazy { HandsKeepAwake(app) }
    private var pairJob: Job? = null
    /**
     * Set when a command changed the stream config and therefore owes a lane re-registration.
     * The refresh tears down and reopens the lane, which would kill the response path for the
     * very command that asked for it — so [handleCommand] runs it *after* the reply is sent.
     */
    private var pendingLaneRefresh = false
    @Volatile private var lastRefs: Set<String> = emptySet()
    @Volatile private var lastNodes: List<SnapshotNode> = emptyList()
    @Volatile private var lastObservation: ScreenObservation? = null
    private val screenCommands = kotlinx.coroutines.sync.Mutex()
    private val screenActions = setOf("device.snapshot", "device.screenshot", "device.click", "device.type",
        "device.swipe", "device.scroll", "device.press", "device.open_app")
    private val screenMutations = screenActions - setOf("device.snapshot", "device.screenshot")

    private fun invalidateScreenRefs() {
        lastObservation = null
        lastRefs = emptySet()
        lastNodes = emptyList()
    }

    private fun captureScreen(service: CompanionAccessibilityService): ScreenObservation {
        invalidateScreenRefs()
        val observation = service.snapshot()
        // The resolved active window, rather than the last event sender, owns this content.
        if (DeviceLanePolicy.isProtected(observation.app, _state.value.protectedCustom.toSet())) {
            throw DeviceObservationException("protected_package", "active window belongs to a protected app")
        }
        lastNodes = CompactTree.clip(observation.nodes)
        lastRefs = CompactTree.refsOf(lastNodes)
        lastObservation = observation
        return observation
    }

    private fun requireCurrentRefs(service: CompanionAccessibilityService, args: String) {
        val observation = lastObservation
            ?: throw DeviceObservationException("stale_ref", "obtain a new snapshot before using refs")
        val refs = listOfNotNull(jsonField(args, "ref"), jsonField(args, "from_ref"), jsonField(args, "to_ref"))
        if (refs.any { it !in lastRefs } || !service.validateObservation(observation.windowId, observation.generation)) {
            invalidateScreenRefs()
            throw DeviceObservationException("stale_ref", "screen changed; obtain a new snapshot before using refs")
        }
        if (DeviceLanePolicy.isProtected(observation.app, _state.value.protectedCustom.toSet())) {
            invalidateScreenRefs()
            throw DeviceObservationException("protected_package", "active window belongs to a protected app")
        }
    }
    private val rateHits = mutableListOf<Long>()
    private var auditRows: List<DeviceAuditRow> = emptyList()
    private data class PendingNotification(val event: NotifStreamEvent, val origin: String, val profile: String, val deviceId: String, val credentialHash: String, val deliveryId: String = java.util.UUID.randomUUID().toString(), var lastAttemptMs: Long = 0L, var persisted: Boolean = false)
    private val outbox = NotificationOutboxStore(app)
    private data class OutboxSnapshot(val version: Long, val json: String?, val ids: Set<String>)
    private val outboxWrites = kotlinx.coroutines.channels.Channel<OutboxSnapshot>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private var lastStreamError = ""
    private var deliveredCount = 0
    private var droppedCount = 0
    private var expiredCount = 0
    private var overflowCount = 0
    private var rejectedCount = 0
    private val pendingNotifs = ArrayDeque<PendingNotification>()
    private val pendingNotifCap = 128
    private fun streamTtlMs() = sticky.notifStreamRetentionMinutes * 60_000L
    private var lastNotifAtMs: Long? = null

    init {
        // Volume chord, notification tap (DisarmReceiver) and HandsService teardown all land here.
        HandsBridge.onDisarm = { disarm() }
        CompanionAccessibilityService.onConnectionChanged = { refreshAccessibilityState() }
        refreshAccessibilityState()
        syncNotifBusConfig(invalidate = false)
        scope.launch(Dispatchers.IO) {
            for (snapshot in outboxWrites) {
                try {
                    if (snapshot.json == null) outbox.clear() else outbox.write(snapshot.json)
                    withContext(Dispatchers.Main.immediate) {
                        if (snapshot.version == sticky.notifStreamConsentVersion) {
                            pendingNotifs.filter { it.deliveryId in snapshot.ids }.forEach { it.persisted = true }
                            val target = sticky.notifStreamTargetOrigin()
                            val profile = target?.let { sticky.notifStreamProfileFor(it) }
                            val cred = target?.let { deviceCreds.load(it) }
                            if (target != null && profile != null && cred != null) flushPending(target, cred.deviceId, profile)
                        }
                    }
                } catch (_: Exception) {
                    withContext(Dispatchers.Main.immediate) {
                        if (snapshot.version == sticky.notifStreamConsentVersion) {
                            setNotifStreamEnabled(false)
                            _state.update { it.copy(notifStreamDelivery = "Paused: encrypted queue storage unavailable") }
                        }
                    }
                }
            }
        }
        scope.launch {
            while (isActive) {
                delay(5_000)
                val captureOverflow = NotifStreamBus.droppedBeforeQueue.getAndSet(0).toInt()
                droppedCount += captureOverflow; overflowCount += captureOverflow
                val before = pendingNotifs.size
                pendingNotifs.removeAll { !sticky.notifStreamEnabled || !NotificationCapturePolicy.fresh(it.event.capturedAtMs, System.currentTimeMillis(), streamTtlMs()) }
                if (before != pendingNotifs.size) { droppedCount += before - pendingNotifs.size; expiredCount += before - pendingNotifs.size; persistOutbox() }
                _state.update { it.copy(nlsBound = NotifStreamBus.listenerBound) }
                if (!sticky.notifStreamEnabled) continue
                val target = sticky.notifStreamTargetOrigin() ?: continue
                val profile = sticky.notifStreamProfileFor(target) ?: continue
                val cred = deviceCreds.load(target) ?: continue
                if (sticky.notifStreamEnabled) startLane(target)
                flushPending(target, cred.deviceId, profile)
            }
        }
        StopStreamReceiver.onStopStream = { setNotifStreamEnabled(false) }
        // Open lanes at process start, not on UI bind.
        //
        // `startAllLanes()` used to be reachable only from `bind()`, whose sole caller is the
        // ViewModel — so a process revived in the background by StayConnectedService (START_STICKY)
        // held no lane at all, and the phone was unreachable until a human opened the app. Observed
        // on the S22: correct build installed and the process alive, yet the host saw no lane for
        // ~34 minutes until MainActivity was launched.
        //
        // Gated on the same opt-in that starts StayConnectedService, so a phone the user has not
        // asked to stay connected keeps the old lazy behaviour instead of dialling every paired
        // host on every transient process start. Safe with respect to arming: a fresh process is
        // DISARMED, and the idle timer and kill-switch notification only exist once armed, so this
        // cannot leave a UI-less lane sitting armed.
        if (sticky.stayConnected) startAllLanes()
        else if (sticky.notifStreamEnabled) sticky.notifStreamTargetOrigin()?.let { startLane(it) }
        scope.launch {
            restoreOutbox()
            NotifStreamBus.events.collect { ev ->
                forwardNotif(ev)
            }
        }
        scope.launch {
            while (isActive) {
                delay(2_000)
                refreshAccessibilityState()
                val bound = NotifStreamBus.listenerBound
                if (bound != _state.value.nlsBound) {
                    _state.update { it.copy(nlsBound = bound) }
                    pushStreamStatus()
                }
            }
        }
    }

    /** Every paired host keeps its lane, so Hermes on lab can still move the phone while hub is active. */
    fun startAllLanes() {
        deviceCreds.loadAll().forEach { startLane(it.origin) }
    }

    /** Bounce open lanes so register re-sends metadata / custom denylist. */
    private fun refreshLaneRegistrations() {
        val open = _state.value.openLanes.toList()
        val byKey = deviceCreds.loadAll().associateBy { deviceLaneKey(it.origin) }
        for (key in open) {
            val cred = byKey[key] ?: continue
            stopLane(cred.origin)
            startLane(cred.origin)
        }
    }

    // ---- operator lifecycle -------------------------------------------------------------

    /** Operator connected to [origin]: restore pairing from the stored credential, open the lane. */
    fun bind(origin: String) {
        this.origin = origin
        // A pre-A8.5 pairing was stored without an origin; it belongs to the host it was made on.
        if (deviceCreds.load(origin) == null) deviceCreds.adoptLegacy(origin)
        _state.update {
            it.withCred(deviceCreds.load(origin), origin).copy(
                pairedHosts = deviceCreds.loadAll().map { c -> c.origin },
                laneOpen = deviceLaneKey(origin) in it.openLanes,
            )
        }
        startAllLanes()
        if (_state.value.arm != DeviceArm.DISARMED) syncHands(armed = true)
    }

    /** Chat UI lifetime must not stop the explicitly consented background notification lane. */
    fun unbind() {
        val streamTarget = if (sticky.notifStreamEnabled) sticky.notifStreamTargetOrigin() else null
        lanes.keys.toList().filter { it != streamTarget?.let(::deviceLaneKey) }.forEach { stopLane(it) }
        if (streamTarget != null) startLane(streamTarget)
        origin = null
    }

    // ---- arming -----------------------------------------------------------------------------

    private val armLock = Any()
    private val armEpoch = java.util.concurrent.atomic.AtomicLong()
    private val fileLock = kotlinx.coroutines.sync.Mutex()
    private var armJob: Job? = null
    @Volatile private var directOnlyArm = false

    fun arm(directOnly: Boolean = false) = synchronized(armLock) {
        if (DevicePrivacy.active) {
            _errors.tryEmit("End private entry on this phone before arming Hands.")
            return@synchronized
        }
        if (!directOnly && CompanionAccessibilityService.explicitlyOff(app)) {
            _errors.tryEmit("Hermes accessibility is switched off. Use TURN ON in Device before ARM.")
            return@synchronized
        }
        if (_state.value.arm != DeviceArm.DISARMED || armJob?.isActive == true) return@synchronized
        _state.update { it.copy(armPending = true) }
        armJob = scope.launch {
            val automatic = !directOnly && CompanionAccessibilityService.canWriteSecureSettings(app)
            if (automatic) {
                val enabled = synchronized(armLock) { isActive && CompanionAccessibilityService.ensureEnabled(app) }
                val connected = enabled && withTimeoutOrNull(5_000) {
                    while (!CompanionAccessibilityService.bound) delay(50)
                    true
                } == true
                if (!connected) {
                    synchronized(armLock) {
                        if (isActive) {
                            disarm()
                            _errors.tryEmit("Accessibility did not connect. Enable Hermes in Android Accessibility settings, then retry ARM.")
                        }
                    }
                    return@launch
                }
            } else if (!directOnly && !CompanionAccessibilityService.bound) {
                _errors.tryEmit("Armed with direct tools only. Enable Hermes in Android Accessibility settings for screen control.")
            }
            synchronized(armLock) {
                if (!isActive) return@synchronized
                directOnlyArm = directOnly
                _state.update { it.copy(arm = DeviceArming.arm(it.arm), armPending = false, a11yBound = CompanionAccessibilityService.bound) }
                bumpIdle()
                syncHands(armed = true)
            }
        }
    }

    internal suspend fun awaitArm() { armJob?.join() }

    private fun revokeArm() {
        invalidateScreenRefs()
        app.secureEntry.cancelPending()
        armEpoch.incrementAndGet()
        armJob?.cancel()
        armJob = null
        idleJob?.cancel()
        idleJob = null
        _state.update { it.copy(arm = DeviceArming.disarm(), armPending = false) }
        directOnlyArm = false
        handsKeepAwake.release()
        syncHands(armed = false)
    }

    /** Explicit local OFF is durable and cannot be undone by remote ARM or keep-on. */
    fun turnAccessibilityOff(): Boolean = synchronized(armLock) {
        CompanionAccessibilityService.setExplicitlyOff(app, true)
        revokeArm()
        val requested = CompanionAccessibilityService.requestOff(app)
        refreshAccessibilityState()
        if (!requested) _errors.tryEmit("Hermes is disarmed. Disable Hermes in Android Accessibility settings to switch the service off.")
        requested
    }

    /** ON enables the service only, never command consent. false means open Android Settings. */
    fun turnAccessibilityOn(): Boolean = synchronized(armLock) {
        CompanionAccessibilityService.setExplicitlyOff(app, false)
        val requested = CompanionAccessibilityService.ensureEnabled(app) || CompanionAccessibilityService.bound
        refreshAccessibilityState()
        requested
    }

    fun refreshAccessibilityState() {
        _state.update { it.copy(
            a11yBound = CompanionAccessibilityService.bound,
            a11yListed = CompanionAccessibilityService.listed(app),
            a11yOffRequested = CompanionAccessibilityService.explicitlyOff(app),
        ) }
    }

    fun disarm() = synchronized(armLock) {
        // Revoke command consent before touching settings, even when permission was revoked.
        revokeArm()
        if (CompanionAccessibilityService.canWriteSecureSettings(app)) {
            if (!CompanionAccessibilityService.disable(app)) {
                runCatching { CompanionAccessibilityService.instance?.disableSelf() }
                _errors.tryEmit("Disarmed. Could not update accessibility settings; switch Hermes off in Android Accessibility settings.")
            }
        } else if (CompanionAccessibilityService.bound) {
            _errors.tryEmit("Disarmed. To switch off the service, disable Hermes in Android Accessibility settings.")
        }
    }

    /** Recovery must never undo DISARM, including background keep-alive and Activity resume. */
    fun recoverAccessibility() = synchronized(armLock) {
        if (!directOnlyArm && !CompanionAccessibilityService.explicitlyOff(app) && _state.value.arm != DeviceArm.DISARMED && sticky.keepA11yOn && !CompanionAccessibilityService.bound) {
            CompanionAccessibilityService.ensureEnabled(app)
        }
    }

    fun setA11yBound(bound: Boolean) {
        recoverAccessibility()
        refreshAccessibilityState()
        _state.update { st ->
            st.copy(
                a11yBound = CompanionAccessibilityService.bound,
                foregroundApp = CompanionAccessibilityService.foregroundApp,
            )
        }
    }

    internal fun screenControlAvailable(): Boolean = !directOnlyArm && CompanionAccessibilityService.bound

    internal fun accessibilityStatus(): String {
        refreshAccessibilityState()
        val st = _state.value
        return org.json.JSONObject()
            .put("a11y_bound", st.a11yBound)
            .put("listed", st.a11yListed ?: org.json.JSONObject.NULL)
            .put("explicitly_off", st.a11yOffRequested)
            .put("can_write_secure_settings", CompanionAccessibilityService.canWriteSecureSettings(app))
            .put("armed", st.arm != DeviceArm.DISARMED)
            .put("screen_control_available", st.arm != DeviceArm.DISARMED && screenControlAvailable())
            .toString()
    }

    /** Remote ON is an explicit request; a failure must not clear a saved OFF preference. */
    internal fun enableAccessibilityForAgent(): Boolean = synchronized(armLock) {
        if (_state.value.arm == DeviceArm.DISARMED) return@synchronized false
        if (!CompanionAccessibilityService.canWriteSecureSettings(app) && !CompanionAccessibilityService.bound) {
            return@synchronized false
        }
        val wasOff = CompanionAccessibilityService.explicitlyOff(app)
        val requested = turnAccessibilityOn()
        if (!requested) {
            CompanionAccessibilityService.setExplicitlyOff(app, wasOff)
            refreshAccessibilityState()
        }
        requested
    }

    private fun bumpIdle() = synchronized(armLock) {
        // Passive/status commands may arrive while disarmed. They must never hold the screen
        // or create an idle job which could later interfere with a newly armed session.
        if (_state.value.arm == DeviceArm.DISARMED) return@synchronized
        handsKeepAwake.renew()
        idleJob?.cancel()
        idleJob = scope.launch {
            delay(DeviceLanePolicy.IDLE_DISARM_MS)
            disarm()
        }
    }

    /**
     * Kill-switch notification follows the arm state, whether or not an Activity is alive, and names
     * the hosts whose lanes are live (falling back to the paired hosts) — A8.5.
     */
    private fun syncHands(armed: Boolean) {
        if (armed) {
            val st = _state.value
            val hosts = (st.openLanes.ifEmpty { st.pairedHosts.toSet() }).map { app.hostName(it) }.filter { it.isNotBlank() }
            runCatching { ContextCompat.startForegroundService(app, HandsService.start(app, hosts)) }
        } else {
            runCatching { app.stopService(Intent(app, HandsService::class.java)) }
        }
    }

    // ---- protected packages -----------------------------------------------------------------

    fun addProtectedPackage(raw: String) {
        val pkg = DeviceLanePolicy.normalizePackage(raw)
        if (pkg == null) {
            _state.update { it.copy(protectedError = "not a package id") }
            return
        }
        if (sticky.protectedPackages.contains(pkg)) {
            _state.update { it.copy(protectedError = "already in blocklist") }
            return
        }
        val next = (sticky.protectedPackages + pkg).toSortedSet()
        setNotifStreamEnabled(false, deferLaneRefresh = true)
        sticky.protectedPackages = next
        _state.update { it.copy(protectedCustom = next.toList(), protectedError = null) }
        syncNotifBusConfig()
        refreshLaneRegistrations()
    }

    fun removeProtectedPackage(pkg: String) {
        val next = (sticky.protectedPackages - pkg).toSortedSet()
        setNotifStreamEnabled(false, deferLaneRefresh = true)
        sticky.protectedPackages = next
        _state.update { it.copy(protectedCustom = next.toList(), protectedError = null) }
        syncNotifBusConfig()
        refreshLaneRegistrations()
    }


    /** Cancels old streamed work before the local form can accept a value. */
    fun pauseForPrivateEntry() {
        armEpoch.incrementAndGet()
        invalidateScreenRefs()
        // Explicit sharing consent is invalidated and must be re-enabled on the phone.
        sticky.notifStreamEnabled = false
        syncNotifBusConfig()
        _state.update { it.copy(notifStreamEnabled = false, notifStreamDelivery = "Paused for private entry") }
        pushStreamStatus()
        publishPrivacyStatus()
        syncStayForStream()
    }

    fun publishPrivacyStatus() {
        val fields = ""","privacy_active":${DevicePrivacy.active}"""
        deviceCreds.loadAll().forEach { cred -> clients.existing(cred.origin)?.sendDeviceStatus(cred.deviceId, fields) }
    }

    // ---- notification stream (A13.2) --------------------------------------------------------

    /**
     * @param deferLaneRefresh when true, record that lanes need re-registering instead of doing
     *   it now. Command handlers pass true so their reply is not lost with the bounced lane.
     */
    fun setNotifStreamEnabled(enabled: Boolean, deferLaneRefresh: Boolean = false) {
        val target = sticky.notifStreamTargetOrigin()
        if (enabled && DevicePrivacy.active) {
            _errors.tryEmit("Notification sharing is paused during private entry.")
            return
        }
        if (enabled && (target == null || sticky.notifStreamProfileFor(target).isNullOrBlank() || sticky.notifStreamApps.isEmpty() || deviceCreds.load(target) == null)) {
            _errors.tryEmit("Choose apps, a paired gateway and a profile before sharing.")
            return
        }
        if (enabled) StayConnectedService.backgroundTimedOut = false // explicit phone UI consent
        sticky.notifStreamEnabled = enabled
        syncNotifBusConfig()
        val origin = sticky.notifStreamTargetOrigin()
        _state.update {
            it.copy(
                notifStreamEnabled = enabled,
                notifStreamOrigin = origin,
                notifStreamProfile = origin?.let { o -> sticky.notifStreamProfileFor(o) },
                nlsBound = NotifStreamBus.listenerBound,
            )
        }
        syncStayForStream()
        if (deferLaneRefresh) pendingLaneRefresh = true else refreshLaneRegistrations()
        pushStreamStatus()
        StayConnectedService.refresh(app)
    }

    fun pauseForBackgroundLimit() {
        droppedCount += pendingNotifs.size
        sticky.notifStreamEnabled = false
        syncNotifBusConfig()
        _state.update { it.copy(notifStreamEnabled = false,
            notifStreamDelivery = "Paused: Android background-service time limit reached. Open the app and confirm sharing again.") }
    }

    fun setNotifStreamTarget(origin: String?, profileId: String?, deferLaneRefresh: Boolean = false) {
        // Any route edit pauses collection and discards old-route events; resume needs UI consent.
        setNotifStreamEnabled(false, deferLaneRefresh = true)
        val cleanOrigin = origin?.trim()?.takeIf { it.isNotBlank() }
        sticky.notifStreamOrigin = cleanOrigin
        val target = sticky.notifStreamTargetOrigin()
        if (target != null) {
            sticky.setNotifStreamProfile(target, profileId)
        }
        _state.update {
            it.copy(
                notifStreamOrigin = target,
                notifStreamProfile = target?.let { o -> sticky.notifStreamProfileFor(o) },
            )
        }
        syncStayForStream()
        if (deferLaneRefresh) pendingLaneRefresh = true else refreshLaneRegistrations()
        pushStreamStatus()
        StayConnectedService.refresh(app)
    }


    fun setNotifStreamApp(pkg: String, selected: Boolean) {
        if (!Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+").matches(pkg)) return
        setNotifStreamEnabled(false, deferLaneRefresh = true)
        sticky.notifStreamApps = if (selected) sticky.notifStreamApps + pkg else sticky.notifStreamApps - pkg
        refreshStreamChoices()
    }

    fun setNotifStreamContent(mode: String) {
        if (mode !in setOf("metadata", "title", "full")) return
        setNotifStreamEnabled(false, deferLaneRefresh = true)
        sticky.notifStreamContent = mode
        refreshStreamChoices()
    }

    fun setNotifStreamRetention(minutes: Int) {
        if (minutes !in setOf(2, 15, 60)) return
        setNotifStreamEnabled(false, deferLaneRefresh = true)
        sticky.notifStreamRetentionMinutes = minutes
        refreshStreamChoices()
    }

    fun toggleNotifStreamCalls() {
        setNotifStreamEnabled(false, deferLaneRefresh = true)
        sticky.notifStreamCalls = !sticky.notifStreamCalls
        refreshStreamChoices()
    }

    private fun refreshStreamChoices() {
        syncNotifBusConfig()
        _state.update { it.copy(notifStreamApps = sticky.notifStreamApps, notifStreamContent = sticky.notifStreamContent, notifStreamRetentionMinutes = sticky.notifStreamRetentionMinutes, notifStreamCalls = sticky.notifStreamCalls) }
        refreshLaneRegistrations()
    }

    private fun syncNotifBusConfig(invalidate: Boolean = true) {
        if (invalidate) {
            sticky.notifStreamConsentVersion = sticky.notifStreamConsentVersion + 1
            pendingNotifs.clear()
            outboxWrites.trySend(OutboxSnapshot(sticky.notifStreamConsentVersion, null, emptySet()))
        }
        NotifStreamBus.configure(
            enabled = sticky.notifStreamEnabled,
            protectedPackages = sticky.protectedPackages,
            selfPackageName = app.packageName,
            apps = sticky.notifStreamApps,
            content = sticky.notifStreamContent,
            calls = sticky.notifStreamCalls,
            version = sticky.notifStreamConsentVersion,
        )
    }

    /** Keep an FGS alive while stream is on even if stay-connected is off. */
    private fun syncStayForStream() {
        val need = (sticky.notifStreamEnabled || sticky.stayConnected) && !StayConnectedService.backgroundTimedOut
        val intent = Intent(app, StayConnectedService::class.java)
        if (need) {
            runCatching { ContextCompat.startForegroundService(app, intent) }
        } else if (!sticky.stayConnected) {
            runCatching { app.stopService(intent) }
        }
    }

    private fun laneCapabilities(): List<String> {
        val base = DeviceLanePolicy.CAPABILITIES.toMutableList()
        if (!sticky.notifStreamEnabled) {
            base.remove("device.notifications")
        } else if ("device.notifications" !in base) {
            base.add("device.notifications")
        }
        return base
    }

    private fun streamEventAllowed(ev: NotifStreamEvent): Boolean =
        !DevicePrivacy.active && sticky.notifStreamEnabled &&
            ev.consentVersion == NotifStreamBus.consentVersion &&
            NotificationCapturePolicy.fresh(ev.capturedAtMs, System.currentTimeMillis(), streamTtlMs()) &&
            NotificationCapturePolicy.selected(ev.packageName, sticky.notifStreamApps, ev.category, sticky.notifStreamCalls) &&
            NotificationStreamPolicy.shouldForward(ev.packageName, sticky.protectedPackages, app.packageName)

    private fun forwardNotif(ev: NotifStreamEvent) {
        if (!streamEventAllowed(ev)) return
        val target = sticky.notifStreamTargetOrigin() ?: return
        val profile = sticky.notifStreamProfileFor(target) ?: return
        val cred = deviceCreds.load(target) ?: return
        val now = System.currentTimeMillis()
        lastNotifAtMs = now
        while (pendingNotifs.size >= pendingNotifCap) { pendingNotifs.removeFirst(); droppedCount++; overflowCount++ }
        pendingNotifs.addLast(PendingNotification(ev, target, profile, cred.deviceId, credentialHash(cred)))
        if (!persistOutbox()) return
        flushPending(target, cred.deviceId, profile)
    }

    private fun credentialHash(cred: DeviceCred): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(cred.credential.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun persistOutbox(): Boolean {
        val rows = org.json.JSONArray()
        pendingNotifs.forEach { q ->
            rows.put(org.json.JSONObject().put("origin", q.origin).put("profile", q.profile).put("device", q.deviceId)
                .put("credential_hash", q.credentialHash).put("delivery_id", q.deliveryId)
                .put("event", org.json.JSONObject(buildNotifJson(q)).put("post_time", q.event.postTimeMs)
                    .put("captured_at", q.event.capturedAtMs).put("version", q.event.consentVersion)))
        }
        // Conflation keeps only the latest complete snapshot. Single IO consumer preserves
        // ordering; new events are not transmitted until that snapshot is durable.
        return outboxWrites.trySend(OutboxSnapshot(sticky.notifStreamConsentVersion,
            if (pendingNotifs.isEmpty()) null else rows.toString(), pendingNotifs.map { it.deliveryId }.toSet())).isSuccess
    }

    private suspend fun restoreOutbox() {
        try {
            if (!sticky.notifStreamEnabled) { persistOutbox(); return }
            val generation = sticky.notifStreamConsentVersion
            val raw = withContext(Dispatchers.IO) { outbox.read() }
            if (generation != sticky.notifStreamConsentVersion || !sticky.notifStreamEnabled) return
            val rows = org.json.JSONArray(raw ?: "[]")
            for (i in 0 until minOf(rows.length(), pendingNotifCap)) {
                val q = rows.getJSONObject(i); val e = q.getJSONObject("event")
                val ev = NotifStreamEvent(e.getString("key"), e.getString("package"), e.getString("title"), e.getString("text"),
                    e.getString("category"), e.getBoolean("ongoing"), e.getBoolean("clearable"), e.getLong("post_time"),
                    e.getLong("version"), e.getLong("captured_at"), e.getString("content_mode"))
                if (NotificationCapturePolicy.fresh(ev.capturedAtMs, System.currentTimeMillis(), streamTtlMs()) && ev.consentVersion == sticky.notifStreamConsentVersion)
                    pendingNotifs.addLast(PendingNotification(ev, q.getString("origin"), q.getString("profile"), q.getString("device"), q.getString("credential_hash"), q.getString("delivery_id"), persisted = true))
            }
            persistOutbox()
        } catch (_: Exception) {
            pendingNotifs.clear(); persistOutbox()
            _state.update { it.copy(notifStreamDelivery = "Old encrypted queue could not be restored") }
        }
    }

    private fun flushPending(origin: String, deviceId: String, profile: String) {
        if (DevicePrivacy.active || !sticky.notifStreamEnabled) return
        if (DirectToolbox.nlsStatus(app)["nls_bound"] != true) {
            // A temporary service disconnect is not revocation. The secure setting is.
            droppedCount += pendingNotifs.size
            setNotifStreamEnabled(false)
            _state.update { it.copy(notifStreamDelivery = "Paused: notification access was revoked; queue discarded") }
            return
        }
        val target = sticky.notifStreamTargetOrigin() ?: return
        if (WakePolicy.topicOwnerKey(origin) != WakePolicy.topicOwnerKey(target) || sticky.notifStreamProfileFor(target) != profile) return
        val client = clients.existing(origin)
        val cred = deviceCreds.load(origin)
        val before = pendingNotifs.size
        pendingNotifs.removeAll { q ->
            val invalid = !streamEventAllowed(q.event) || cred == null || !NotificationDeliveryPolicy.sameScope(q.origin, q.profile, q.deviceId, q.credentialHash,
                    origin, profile, deviceId, credentialHash(cred))
            if (invalid) {
                droppedCount++
                if (!NotificationCapturePolicy.fresh(q.event.capturedAtMs, System.currentTimeMillis(), streamTtlMs())) expiredCount++
            }
            invalid
        }
        if (pendingNotifs.size != before) persistOutbox()
        if (client == null || !client.deviceLaneOpen()) {
            _state.update { it.copy(notifStreamDelivery = "Offline · ${pendingNotifs.size} queued · $droppedCount expired/dropped") }
            return
        }
        if (!client.passiveNotificationStreamSupported()) {
            droppedCount += pendingNotifs.size
            setNotifStreamEnabled(false)
            _state.update { it.copy(notifStreamDelivery = "Paused: update the gateway extension for private streaming · $droppedCount discarded") }
            return
        }
        val now = System.currentTimeMillis()
        val countBeforeAck = pendingNotifs.size
        val iterator = pendingNotifs.iterator()
        while (iterator.hasNext()) {
            val queued = iterator.next()
            val action = NotificationDeliveryPolicy.next(queued.persisted, client.consumeNotificationAcknowledgment(queued.deliveryId), queued.lastAttemptMs, now)
            if (action == NotificationDeliveryPolicy.Action.WAIT_FOR_STORAGE) continue
            if (action == NotificationDeliveryPolicy.Action.ACKNOWLEDGED) {
                iterator.remove(); deliveredCount++; continue
            }
            val rejection = client.consumeNotificationRejection(queued.deliveryId)
            if (rejection != null) {
                lastStreamError = when (rejection) {
                    "policy_blocked" -> "gateway policy blocked an event"
                    "dedupe_capacity" -> "gateway inbox busy"
                    else -> "gateway rejected an event"
                }
                if (rejection != "dedupe_capacity") { iterator.remove(); droppedCount++; rejectedCount++; continue }
            }
            if (action == NotificationDeliveryPolicy.Action.WAIT_FOR_RETRY) continue
            queued.lastAttemptMs = now
            if (!client.sendDeviceEvent("notification", deviceId, profile, queued.event.postTimeMs, buildNotifJson(queued))) break
        }
        if (pendingNotifs.size != countBeforeAck) persistOutbox()
        _state.update { it.copy(notifLastAgeMs = lastNotifAtMs?.let { now - it }, nlsBound = NotifStreamBus.listenerBound,
            notifStreamDelivery = "$deliveredCount acknowledged · ${pendingNotifs.size} queued · $droppedCount discarded ($expiredCount expired, $overflowCount overflow, $rejectedCount rejected)" + if (lastStreamError.isBlank()) "" else " · Last issue: $lastStreamError") }
    }

    private fun buildNotifJson(q: PendingNotification): String {
        val ev = q.event
        return """{"delivery_id":${jsonQuote(q.deliveryId)},"key":${jsonQuote(ev.key)},"package":${jsonQuote(ev.packageName)},"title":${jsonQuote(ev.title)},"text":${jsonQuote(ev.text)},"category":${jsonQuote(ev.category)},"ongoing":${ev.ongoing},"clearable":${ev.clearable},"passive":true,"content_mode":${jsonQuote(ev.contentMode)}}"""
    }

    private fun pushStreamStatus() {
        val target = sticky.notifStreamTargetOrigin() ?: return
        val cred = deviceCreds.load(target) ?: return
        val client = clients.existing(target) ?: return
        if (!client.deviceLaneOpen()) return
        val fields =
            ""","notifications_stream":${sticky.notifStreamEnabled},"notifications_listener_bound":${NotifStreamBus.listenerBound}"""
        client.sendDeviceStatus(cred.deviceId, fields)
    }


    /** Friendly label for this phone on the bound host (A6.7). */
    fun renameDeviceLabel(name: String) {
        val origin = origin ?: return
        val id = _state.value.deviceId ?: return
        val clean = name.trim()
        if (clean.isBlank()) {
            _state.update { it.copy(protectedError = "name required") }
            return
        }
        scope.launch {
            runCatching { client(origin).renameDevice(origin, id, clean) }
                .onSuccess {
                    _state.update { it.copy(deviceLabel = clean, protectedError = null) }
                }
                .onFailure { e ->
                    _errors.tryEmit(e.message ?: "rename failed")
                }
        }
    }

    // ---- pairing ------------------------------------------------------------------------------

    fun startPair(profile: String) {
        val origin = origin ?: return
        if (_state.value.pairingPhase == PairingPhase.WAITING) return
        val code = PairingPolicy.issue()
        pairJob?.cancel()
        pairJob = scope.launch {
            val started = System.currentTimeMillis()
            _state.update { it.copy(pairingPhase = PairingPhase.WAITING, pairingCode = code) }
            try {
                var status = client(origin).offerPair(origin, code, profile)
                val auto = runCatching { client(origin).approvePair(origin, code) }.getOrNull()
                if (auto != null && auto.approved) {
                    status = auto
                }
                while (isActive) {
                    if (status.approved) {
                        deviceCreds.save(
                            DeviceCred(
                                deviceId = status.deviceId,
                                profileId = status.profileId.ifBlank { profile },
                                credential = status.credential,
                                origin = origin,
                            ),
                        )
                        _state.update {
                            it.copy(
                                pairingPhase = PairingPhase.PAIRED,
                                pairingCode = "",
                                deviceId = status.deviceId,
                                deviceProfileId = status.profileId.ifBlank { profile },
                                pairedHosts = deviceCreds.loadAll().map { c -> c.origin },
                            )
                        }
                        startLane(origin)
                        return@launch
                    }
                    if (PairingPolicy.expired(started)) {
                        _state.update { it.copy(pairingPhase = PairingPhase.IDLE, pairingCode = "") }
                        _errors.tryEmit("code expired")
                        return@launch
                    }
                    delay(PairingPolicy.POLL_MS)
                    status = runCatching { client(origin).pollPair(origin, code) }.getOrNull() ?: status
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(pairingPhase = PairingPhase.IDLE, pairingCode = "") }
                _errors.tryEmit(e.message ?: "pair failed")
            }
        }
    }

    fun pairWithCode(targetOrigin: String, targetCode: String, profile: String = "default") {
        val cleanOrigin = targetOrigin.trim().trimEnd('/')
        val cleanCode = targetCode.trim().uppercase()
        if (cleanOrigin.isBlank() || cleanCode.isBlank()) return
        if (!OriginPolicy.cleartextAllowed(cleanOrigin)) {
            _errors.tryEmit(OriginPolicy.CLEARTEXT_DENIED)
            return
        }
        // A failed link pair must not leave the node pointed at a host it never paired with.
        val previousOrigin = this.origin
        this.origin = cleanOrigin
        pairJob?.cancel()
        pairJob = scope.launch {
            val started = System.currentTimeMillis()
            _state.update {
                it.copy(
                    pairingPhase = PairingPhase.WAITING,
                    pairingCode = cleanCode,
                    deviceProfileId = profile,
                )
            }
            try {
                // `hermes companion qr` issues the code on the host (pending, or approved without
                // --no-approve). Offer only a code the host doesn't know: re-offering a pending one
                // is code_in_use.
                var status = runCatching { client(cleanOrigin).pollPair(cleanOrigin, cleanCode) }.getOrNull()
                if (status == null) {
                    status = client(cleanOrigin).offerPair(cleanOrigin, cleanCode, profile)
                }
                if (!status.approved) {
                    val auto = runCatching { client(cleanOrigin).approvePair(cleanOrigin, cleanCode) }.getOrNull()
                    if (auto != null && auto.approved) {
                        status = auto
                    }
                }
                while (isActive) {
                    if (status != null && status.approved) {
                        deviceCreds.save(
                            DeviceCred(
                                deviceId = status.deviceId,
                                profileId = status.profileId.ifBlank { profile },
                                credential = status.credential,
                                origin = cleanOrigin,
                            ),
                        )
                        _state.update {
                            it.copy(
                                pairingPhase = PairingPhase.PAIRED,
                                pairingCode = "",
                                deviceId = status.deviceId,
                                deviceProfileId = status.profileId.ifBlank { profile },
                                pairedHosts = deviceCreds.loadAll().map { c -> c.origin },
                            )
                        }
                        startLane(cleanOrigin)
                        return@launch
                    }
                    if (PairingPolicy.expired(started)) {
                        _state.update { it.copy(pairingPhase = PairingPhase.IDLE, pairingCode = "") }
                        if (this@DeviceNodeCoordinator.origin == cleanOrigin) this@DeviceNodeCoordinator.origin = previousOrigin
                        _errors.tryEmit("code expired")
                        return@launch
                    }
                    delay(PairingPolicy.POLL_MS)
                    status = runCatching { client(cleanOrigin).pollPair(cleanOrigin, cleanCode) }.getOrNull() ?: status
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(pairingPhase = PairingPhase.IDLE, pairingCode = "") }
                if (this@DeviceNodeCoordinator.origin == cleanOrigin) this@DeviceNodeCoordinator.origin = previousOrigin
                _errors.tryEmit(e.message ?: "pair failed")
            }
        }
    }

    fun approvePair() {
        val origin = origin ?: return
        val code = _state.value.pairingCode.ifBlank { return }
        scope.launch {
            try {
                val status = client(origin).approvePair(origin, code)
                if (status.approved) {
                    val profile = _state.value.deviceProfileId ?: "default"
                    deviceCreds.save(
                        DeviceCred(
                            deviceId = status.deviceId,
                            profileId = status.profileId.ifBlank { profile },
                            credential = status.credential,
                            origin = origin,
                        ),
                    )
                    _state.update {
                        it.copy(
                            pairingPhase = PairingPhase.PAIRED,
                            pairingCode = "",
                            deviceId = status.deviceId,
                            deviceProfileId = status.profileId.ifBlank { profile },
                            pairedHosts = deviceCreds.loadAll().map { c -> c.origin },
                        )
                    }
                    startLane(origin)
                }
            } catch (e: Exception) {
                _errors.tryEmit(e.message ?: "approve failed")
            }
        }
    }

    fun cancelPair() {
        pairJob?.cancel()
        pairJob = null
        _state.update { it.copy(pairingPhase = PairingPhase.IDLE, pairingCode = "") }
    }

    fun revokePair() {
        pairJob?.cancel()
        pairJob = null
        val origin = origin
        val id = _state.value.deviceId
        scope.launch {
            if (!origin.isNullOrBlank() && !id.isNullOrBlank()) {
                runCatching { client(origin).revokeDevice(origin, id) }
            }
            // Only this host's pairing goes; other hosts keep their lanes.
            if (!origin.isNullOrBlank()) {
                deviceCreds.clear(origin)
                stopLane(origin)
            }
            val remaining = deviceCreds.loadAll().map { it.origin }
            val stillPaired = remaining.isNotEmpty()
            if (!stillPaired) {
                idleJob?.cancel()
                idleJob = null
            }
            _state.update {
                it.copy(
                    pairingPhase = PairingPhase.IDLE,
                    pairingCode = "",
                    deviceId = null,
                    deviceProfileId = null,
                    laneOpen = false,
                    pairedHosts = remaining,
                    arm = if (stillPaired) it.arm else DeviceArm.DISARMED,
                )
            }
            if (!stillPaired) disarm() else if (_state.value.arm != DeviceArm.DISARMED) syncHands(true)
        }
    }

    fun repair(profile: String? = null) {
        val orig = origin ?: return
        pairJob?.cancel()
        pairJob = null
        stopLane(orig)
        deviceCreds.clear(orig)
        val remaining = deviceCreds.loadAll().map { it.origin }
        _state.update {
            it.copy(
                pairingPhase = PairingPhase.IDLE,
                pairingCode = "",
                deviceId = null,
                deviceProfileId = null,
                laneOpen = false,
                pairedHosts = remaining,
            )
        }
        startPair(profile ?: _state.value.deviceProfileId ?: "default")
    }

    // ---- device lane ------------------------------------------------------------------------

    private fun startLane(laneOrigin: String) {
        val key = deviceLaneKey(laneOrigin)
        if (key.isBlank()) return
        val cred = deviceCreds.load(laneOrigin) ?: return
        if (lanes[key]?.isActive == true) return
        lanes[key] = scope.launch {
            var backoff = 1_000L
            while (isActive) {
                try {
                    val label = android.provider.Settings.Global.getString(
                        app.contentResolver,
                        "device_name",
                    ).orEmpty().ifBlank {
                        Build.MODEL.orEmpty().ifBlank { "Android" }
                    }
                    client(laneOrigin).openDeviceLane(
                        laneOrigin,
                        cred,
                        deviceName = _state.value.deviceLabel.ifBlank { label },
                        model = Build.MODEL.orEmpty(),
                        manufacturer = Build.MANUFACTURER.orEmpty(),
                        osVersion = "Android ${Build.VERSION.RELEASE}",
                        protectedPackages = sticky.protectedPackages,
                        capabilities = laneCapabilities(),
                        // Room wake (A22.5): the relay pings this topic when a room needs the operator.
                        wakeTopic = sticky.ntfyTopicFor(laneOrigin).orEmpty(),
                    )
                    client(laneOrigin).sendDeviceStatus(cred.deviceId, ""","privacy_active":${DevicePrivacy.active}""")
                    // After lane is up, push stream status + flush buffered notifs for this target.
                    if (WakePolicy.topicOwnerKey(laneOrigin) == WakePolicy.topicOwnerKey(sticky.notifStreamTargetOrigin().orEmpty())) {
                        pushStreamStatus()
                        sticky.notifStreamProfileFor(laneOrigin)?.let { flushPending(laneOrigin, cred.deviceId, it) }
                    }
                    if (_state.value.deviceLabel.isBlank()) {
                        _state.update { it.copy(deviceLabel = label) }
                    }
                    markLane(key, open = true)
                    backoff = 1_000L
                    dispatchArmCommands(
                        client(laneOrigin).deviceCommands(),
                        armBusy = { command -> client(laneOrigin).replyDevice(DeviceLanePolicy.fail(command.commandId, "arm_pending")) },
                        filesBusy = { command -> client(laneOrigin).replyDevice(DeviceLanePolicy.fail(command.commandId, "file_busy")) },
                        handle = { handleCommand(laneOrigin, it) },
                    )
                } catch (c: CancellationException) {
                    throw c
                } catch (d: DashboardException) {
                    markLane(key, open = false)
                    if (d.code == "http_401" || d.code == "device_ticket") {
                        deviceCreds.clear(laneOrigin)
                        if (laneOrigin == origin) {
                            _state.update {
                                it.copy(
                                    deviceId = null,
                                    deviceProfileId = null,
                                    laneOpen = false,
                                    pairingPhase = PairingPhase.IDLE,
                                    pairingCode = "",
                                )
                            }
                            _errors.tryEmit("host rejected device (unauthorized) · please tap PAIR")
                        }
                        client(laneOrigin).closeDeviceLane()
                        return@launch
                    }
                } catch (_: Throwable) {
                    markLane(key, open = false)
                }
                client(laneOrigin).closeDeviceLane()
                markLane(key, open = false)
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(30_000L)
            }
        }
    }

    private fun markLane(key: String, open: Boolean) {
        if (!open) app.secureEntry.onLaneClosed(key)
        _state.update {
            val lanesNow = if (open) it.openLanes + key else it.openLanes - key
            it.copy(
                openLanes = lanesNow,
                laneOpen = origin?.let { o -> deviceLaneKey(o) in lanesNow } ?: false,
            )
        }
        // The kill-switch notification names live lanes; keep it current while armed.
        if (_state.value.arm != DeviceArm.DISARMED) syncHands(armed = true)
        if (sticky.notifStreamEnabled || sticky.stayConnected) StayConnectedService.refresh(app)
    }

    private fun stopLane(laneOrigin: String) {
        val key = deviceLaneKey(laneOrigin)
        lanes.remove(key)?.cancel()
        clients.existing(laneOrigin)?.closeDeviceLane()
        invalidateScreenRefs()
        markLane(key, open = false)
    }

    private suspend fun handleCommand(laneOrigin: String, command: DeviceCommand) {
        val privacyEpoch = DevicePrivacy.epoch.get()
        val commandArmEpoch = armEpoch.get()
        val st = _state.value
        val args = command.argumentsJson
        if (DevicePrivacy.active && !DevicePrivacy.allows(command.action, args)) {
            client(laneOrigin).replyDevice(DeviceLanePolicy.fail(command.commandId, "privacy_active"))
            return
        }
        val ref = jsonField(args, "ref") ?: jsonField(args, "from_ref")
        val target = jsonField(args, "package")
        val fg = CompanionAccessibilityService.foregroundApp
        // Read the binding live, like foregroundApp above. `_state.a11yBound` is only
        // refreshed while MainActivity is observing the setting, so a grant revoked while the
        // app sits in the background leaves it stale — and a stale `true` let the L1 lane
        // through to return an empty tree with ok:true instead of refusing a11y_unavailable.
        val a11yLive = screenControlAvailable()
        val stopControl = command.action == "device.disarm" || command.action == "device.accessibility.disable"
        if (!stopControl && !DeviceGestures.allowRate(System.currentTimeMillis(), rateHits)) {
            noteAudit(command.action, fg, false, "rate_limited")
            client(laneOrigin).replyDevice(DeviceLanePolicy.fail(command.commandId, "rate_limited"))
            return
        }
        val code = DeviceLanePolicy.reject(
            arm = st.arm,
            a11yBound = a11yLive,
            action = command.action,
            foregroundApp = fg,
            ref = ref,
            lastRefs = lastRefs,
            targetPackage = target,
            extraProtected = st.protectedCustom.toSet(),
            privateEntryActive = DevicePrivacy.active,
            secureEntryAction = if (command.action == "device.secure_entry") jsonField(args, "action") else null,
        )
        if (code != null) {
            noteAudit(command.action, target ?: fg, false, code)
            client(laneOrigin).replyDevice(DeviceLanePolicy.fail(command.commandId, code))
            return
        }
        bumpIdle()
        val exec = DeviceArming.beginExec(st.arm)
        if (exec != st.arm) _state.update { it.copy(arm = exec, foregroundApp = fg) }
        val result = if (command.action in setOf("device.arm", "device.disarm", "device.accessibility.enable", "device.accessibility.disable", "device.secure_entry")) {
            // Start/cancel on the lane's Main context before yielding to another command.
            execute(command, laneOrigin)
        } else withContext(Dispatchers.Default) {
            try {
                if (command.action in screenActions) screenCommands.withLock {
                    // Consent can change while a command waits behind another host's capture.
                    if (_state.value.arm == DeviceArm.DISARMED || armEpoch.get() != commandArmEpoch) DeviceLanePolicy.fail(command.commandId, "disarmed")
                    else try { execute(command, laneOrigin) }
                    finally { if (command.action in screenMutations) invalidateScreenRefs() }
                } else execute(command, laneOrigin)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (observation: DeviceObservationException) {
                invalidateScreenRefs()
                val detail = observation.message.orEmpty() +
                    (observation.androidErrorCode?.let { " (android_error_code=$it)" } ?: "")
                DeviceLanePolicy.fail(command.commandId, observation.code, detail)
            } catch (failure: Exception) {
                if (command.action in screenActions) invalidateScreenRefs()
                DeviceLanePolicy.fail(command.commandId, "command_failed", failure.message ?: "command failed")
            }
        }
        noteAudit(command.action, target ?: fg, result.ok, result.errorCode)
        // A command that started before the shield must never deliver its late snapshot,
        // screenshot, clipboard, file bytes or provider data after privacy begins.
        val safeResult = when {
            (DevicePrivacy.active || DevicePrivacy.epoch.get() != privacyEpoch) &&
                command.action != "device.secure_entry" && !DevicePrivacy.allows(command.action, args) -> DeviceLanePolicy.fail(command.commandId, "privacy_active")
            command.action in screenActions && (_state.value.arm == DeviceArm.DISARMED || armEpoch.get() != commandArmEpoch) -> {
                invalidateScreenRefs()
                DeviceLanePolicy.fail(command.commandId, "disarmed")
            }
            else -> result
        }
        client(laneOrigin).replyDevice(safeResult)
        // Only now is it safe to bounce the lane: the reply has already gone out. Refreshing
        // inside execute() made every stream.set look like a timeout to the caller even though
        // it had applied.
        if (pendingLaneRefresh) {
            pendingLaneRefresh = false
            refreshLaneRegistrations()
        }
        _state.update {
            it.copy(
                arm = DeviceArming.endExec(it.arm),
                foregroundApp = CompanionAccessibilityService.foregroundApp,
            )
        }
    }

    private suspend fun execute(command: DeviceCommand, laneOrigin: String): DeviceResult {
        val service = CompanionAccessibilityService.instance
        val args = command.argumentsJson
        if (DevicePrivacy.active && !DevicePrivacy.allows(command.action, args)) {
            return DeviceLanePolicy.fail(command.commandId, "privacy_active")
        }
        return when (command.action) {
            "device.secure_entry" -> try {
                DeviceLanePolicy.ok(command.commandId, app.secureEntry.command(deviceLaneKey(laneOrigin), args).toString())
            } catch (e: Exception) {
                val allowed = setOf("invalid_args", "privacy_active", "privacy_unavailable", "disarmed", "protected_package", "a11y_unavailable", "stale_ref", "request_not_found")
                val code = e.message?.takeIf { it in allowed } ?: "invalid_args"
                DeviceLanePolicy.fail(command.commandId, code)
            }
            "device.accessibility.status" -> DeviceLanePolicy.ok(command.commandId, accessibilityStatus())
            "device.accessibility.enable" -> {
                if (!enableAccessibilityForAgent()) {
                    if (_state.value.arm == DeviceArm.DISARMED) DeviceLanePolicy.fail(command.commandId, "disarmed")
                    else DeviceLanePolicy.fail(command.commandId, "permission_denied",
                        "Could not request Accessibility ON. Automatic enabling requires WRITE_SECURE_SETTINGS; enable it manually in Android Accessibility settings")
                } else {
                    DeviceLanePolicy.ok(command.commandId, org.json.JSONObject(accessibilityStatus())
                        .put("requested", true).toString())
                }
            }
            "device.accessibility.disable" -> {
                if (!turnAccessibilityOff()) {
                    DeviceLanePolicy.fail(command.commandId, "permission_denied",
                        "Hands is disarmed and Accessibility OFF is saved; Android could not disable the service automatically. Disable Hermes in Android Accessibility settings")
                } else {
                    DeviceLanePolicy.ok(command.commandId, org.json.JSONObject(accessibilityStatus())
                        .put("requested", true).toString())
                }
            }
            "device.files.access", "device.files.enable", "device.files" -> {
                val epoch = armEpoch.get()
                val job = kotlin.coroutines.coroutineContext[Job]
                val needsLock = command.action == "device.files"
                if (needsLock && !fileLock.tryLock()) return DeviceLanePolicy.fail(command.commandId, "file_busy")
                val files = FileToolbox(app,
                    armed = { _state.value.arm != DeviceArm.DISARMED && armEpoch.get() == epoch && job?.isActive != false },
                    protected = { _state.value.protectedCustom.toSet() })
                try { runCatching {
                    when (command.action) {
                        "device.files.access" -> files.access()
                        "device.files.enable" -> files.enable()
                        else -> files.execute(args)
                    }.toString()
                }.fold(
                    onSuccess = { DeviceLanePolicy.ok(command.commandId, it) },
                    onFailure = { DeviceLanePolicy.fail(command.commandId, FileToolbox.errorCode(it), it.message ?: "file operation failed") },
                ) } finally { if (needsLock) fileLock.unlock() }
            }
            "device.noop" -> DeviceLanePolicy.ok(command.commandId)
            "device.snapshot" -> {
                if (service == null) return DeviceLanePolicy.fail(command.commandId, "a11y_unavailable")
                val observation = captureScreen(service)
                val (w, h) = service.displaySize()
                val safeArea = service.safeArea()
                DeviceLanePolicy.ok(
                    command.commandId,
                    org.json.JSONObject(CompactTree.json(observation.nodes, app = observation.app, width = w, height = h, safeArea = safeArea,
                        capturedAtMs = observation.capturedAtMs, windowId = observation.windowId, generation = observation.generation))
                        .put("snapshot_id", observation.snapshotId).toString(),
                )
            }
            "device.click" -> {
                if (service == null) return DeviceLanePolicy.fail(command.commandId, "a11y_unavailable")
                val id = jsonField(args, "ref")
                val query = jsonField(args, "text")
                if (!id.isNullOrBlank()) requireCurrentRefs(service, args) else captureScreen(service)
                val node = when {
                    !id.isNullOrBlank() -> lastNodes.find { it.ref == id }
                    !query.isNullOrBlank() -> CompactTree.findClickable(lastNodes, query)
                    else -> null
                }
                val xy = jsonXy(args) ?: run {
                    val x = jsonNumber(args, "x")
                    val y = jsonNumber(args, "y")
                    if (x != null && y != null) x to y else null
                }
                val safeArea = service?.safeArea() ?: ScreenSafeArea()
                val (w, h) = service?.displaySize() ?: (0 to 0)
                if (xy != null) {
                    val (x, y) = xy
                    if ((safeArea.top > 0 && y < safeArea.top) ||
                        (safeArea.bottom > 0 && h > 0 && y > (h - safeArea.bottom)) ||
                        (safeArea.left > 0 && x < safeArea.left) ||
                        (safeArea.right > 0 && w > 0 && x > (w - safeArea.right))
                    ) {
                        return DeviceLanePolicy.fail(command.commandId, "safe_area_violation", "click within system safe area")
                    }
                }
                val ok = when {
                    node != null -> service?.click(node) == true
                    xy != null -> service?.clickAt(xy.first, xy.second) == true
                    else -> false
                }
                if (ok) DeviceLanePolicy.ok(
                    command.commandId,
                    """{"clicked":${jsonQuote(node?.ref ?: id ?: "${xy?.first},${xy?.second}")}}""",
                )
                else {
                    val code = when {
                        !id.isNullOrBlank() -> "stale_ref"
                        !query.isNullOrBlank() -> "no_match"
                        xy != null -> "click_failed"
                        else -> "stale_ref"
                    }
                    val message = when (code) {
                        "stale_ref" -> "ref is not from the last snapshot — snapshot again"
                        "no_match" -> "no unique clickable node matching '$query'"
                        else -> "click did not land"
                    }
                    DeviceLanePolicy.fail(command.commandId, code, message)
                }
            }
            "device.type" -> {
                if (service == null) return DeviceLanePolicy.fail(command.commandId, "a11y_unavailable")
                captureScreen(service)
                val text = jsonField(args, "text").orEmpty()
                val ok = service?.type(text) == true
                if (ok) DeviceLanePolicy.ok(command.commandId)
                else DeviceLanePolicy.fail(
                    command.commandId,
                    "no_focus",
                    "no focused field — click an input, then mobile_type",
                )
            }
            "device.press" -> {
                if (service == null) return DeviceLanePolicy.fail(command.commandId, "a11y_unavailable")
                captureScreen(service)
                val key = jsonField(args, "key").orEmpty()
                val ok = service?.press(key) == true
                if (ok) DeviceLanePolicy.ok(command.commandId, """{"key":${jsonQuote(key)}}""")
                else DeviceLanePolicy.fail(command.commandId, "a11y_unavailable")
            }
            "device.swipe" -> {
                if (service == null) return DeviceLanePolicy.fail(command.commandId, "a11y_unavailable")
                if (jsonField(args, "from_ref") != null || jsonField(args, "to_ref") != null) requireCurrentRefs(service, args)
                else captureScreen(service)
                val spec = swipeSpec(args, service) ?: return DeviceLanePolicy.fail(command.commandId, "stale_ref")
                val ok = service?.swipe(spec) == true
                if (ok) DeviceLanePolicy.ok(command.commandId)
                else DeviceLanePolicy.fail(command.commandId, "a11y_unavailable")
            }
            "device.scroll" -> {
                if (service == null) return DeviceLanePolicy.fail(command.commandId, "a11y_unavailable")
                val direction = jsonField(args, "direction").orEmpty()
                val id = jsonField(args, "ref")
                if (!id.isNullOrBlank()) requireCurrentRefs(service, args) else captureScreen(service)
                val node = lastNodes.find { it.ref == id }
                val (cx, cy) = if (node != null && node.bounds.size >= 4) {
                    (node.bounds[0] + node.bounds[2]) / 2f to (node.bounds[1] + node.bounds[3]) / 2f
                } else {
                    val (w, h) = service?.displaySize() ?: (1080 to 2400)
                    w / 2f to h / 2f
                }
                val spec = DeviceGestures.scroll(direction, cx, cy)
                    ?: return DeviceLanePolicy.fail(command.commandId, "stale_ref")
                val ok = service?.swipe(spec) == true
                if (ok) DeviceLanePolicy.ok(command.commandId, """{"direction":${jsonQuote(direction)}}""")
                else DeviceLanePolicy.fail(command.commandId, "a11y_unavailable")
            }
            "device.open_app" -> {
                invalidateScreenRefs()
                val pkg = jsonField(args, "package").orEmpty()
                val ok = pkg.isNotBlank() && service?.openApp(pkg) == true
                if (ok) DeviceLanePolicy.ok(command.commandId, """{"package":${jsonQuote(pkg)}}""")
                else DeviceLanePolicy.fail(command.commandId, "stale_ref", "app not launchable")
            }
            "device.apps" -> {
                val rows = service?.apps().orEmpty().joinToString(",") { (pkg, label) ->
                    """{"package":${jsonQuote(pkg)},"label":${jsonQuote(label)}}"""
                }
                DeviceLanePolicy.ok(command.commandId, """{"apps":[$rows]}""")
            }
            "device.wait" -> {
                val ms = DeviceGestures.waitMs(jsonLong(args, "ms") ?: 0L)
                delay(ms)
                DeviceLanePolicy.ok(command.commandId, """{"ms":$ms}""")
            }
            "device.arm" -> {
                withContext(Dispatchers.Main.immediate) {
                    arm(directOnly = jsonBool(args, "direct_only") == true)
                    awaitArm()
                }
                val armedState = _state.value
                if (armedState.arm == DeviceArm.DISARMED) {
                    DeviceLanePolicy.fail(command.commandId, "arm_failed", "the phone refused to arm")
                } else {
                    // Report which lanes this session actually has, so the agent does not plan a
                    // snapshot it cannot run. L0 works with or without accessibility; L1 needs it.
                    val a11y = CompanionAccessibilityService.bound
                    val lanes = if (screenControlAvailable()) "l0+l1" else "l0"
                    DeviceLanePolicy.ok(
                        command.commandId,
                        """{"armed":true,"a11y_bound":$a11y,"lanes":${jsonQuote(lanes)}}""",
                    )
                }
            }
            "device.disarm" -> {
                disarm()
                DeviceLanePolicy.ok(command.commandId, """{"armed":false}""")
            }
            "device.screenshot" -> {
                if (service == null) return DeviceLanePolicy.fail(command.commandId, "a11y_unavailable")
                val maxEdge = (jsonLong(args, "max_edge")?.toInt() ?: DeviceGestures.SCREENSHOT_MAX_PX)
                    .coerceIn(64, DeviceGestures.SCREENSHOT_MAX_PX)
                val shot = service.screenshotPng(maxEdge)
                    ?: throw DeviceObservationException("privacy_active", "Screen capture is blocked during private entry")
                if (DeviceLanePolicy.isProtected(shot.app, _state.value.protectedCustom.toSet())) {
                    throw DeviceObservationException("protected_package", "active window belongs to a protected app")
                }
                val b64 = Base64.encodeToString(shot.bytes, Base64.NO_WRAP)
                val (screenWidth, screenHeight) = service.displaySize()
                DeviceLanePolicy.ok(
                    command.commandId,
                    """{"mime":"image/png","w":${shot.width},"h":${shot.height},"app":${jsonQuote(shot.app)},"window_id":${shot.windowId},"captured_at_ms":${shot.capturedAtMs},"generation":${shot.generation},"window_bounds":[${shot.bounds.joinToString(",")}],"coordinate_space":${jsonQuote(shot.coordinateSpace)},"screen_size":{"w":$screenWidth,"h":$screenHeight},"png_b64":"$b64"}""",
                )
            }
            // ---------- L0 (direct API) tools ----------
            "device.audio.volume.get" -> {
                val stream = jsonField(args, "stream")
                val rows = DirectToolbox.audioVolumeGet(app, stream)
                if (rows.isEmpty() && !stream.isNullOrBlank()) {
                    return DeviceLanePolicy.fail(command.commandId, "invalid_stream", "unknown stream '$stream'")
                }
                val payload = rows.joinToString(",") { row ->
                    val sName = (row["stream"] as? String) ?: ""
                    val cVal = (row["current"] as? Int) ?: 0
                    val mVal = (row["max"] as? Int) ?: 0
                    """{"stream":${jsonQuote(sName)},"current":$cVal,"max":$mVal}"""
                }
                DeviceLanePolicy.ok(command.commandId, """{"streams":[$payload]}""")
            }
            "device.audio.volume.set" -> {
                val stream = jsonField(args, "stream").orEmpty()
                val level = jsonLong(args, "level")?.toInt()
                val step = jsonLong(args, "step")?.toInt()
                if (stream.isBlank()) {
                    return DeviceLanePolicy.fail(command.commandId, "missing_stream", "stream required")
                }
                if (level == null && step == null) {
                    return DeviceLanePolicy.fail(command.commandId, "missing_level", "level or step required")
                }
                val row = DirectToolbox.audioVolumeSet(app, stream, level, step)
                    ?: return DeviceLanePolicy.fail(command.commandId, "invalid_stream", "unknown stream '$stream'")
                val sName = (row["stream"] as? String) ?: stream
                val cVal = (row["current"] as? Int) ?: 0
                val mVal = (row["max"] as? Int) ?: 0
                DeviceLanePolicy.ok(
                    command.commandId,
                    """{"stream":${jsonQuote(sName)},"current":$cVal,"max":$mVal}""",
                )
            }
            "device.audio.ringer" -> {
                val mode = jsonField(args, "mode")
                if (mode.isNullOrBlank()) {
                    val cur = DirectToolbox.ringerGet(app)
                    return DeviceLanePolicy.ok(command.commandId, """{"mode":${jsonQuote(cur)}}""")
                }
                val out = DirectToolbox.ringerSet(app, mode)
                    ?: return DeviceLanePolicy.fail(command.commandId, "invalid_mode", "use normal|vibrate|silent")
                if (out.startsWith("denied")) {
                    return DeviceLanePolicy.fail(
                        command.commandId,
                        "policy_denied",
                        "grant Do Not Disturb access in Settings to allow silent",
                    )
                }
                DeviceLanePolicy.ok(command.commandId, """{"mode":${jsonQuote(out)}}""")
            }
            "device.media.sessions" -> {
                val rows = DirectToolbox.mediaSessions(app)
                if (rows.isEmpty() && !NotifStreamBus.listenerBound) {
                    return DeviceLanePolicy.fail(
                        command.commandId,
                        "nls_unavailable",
                        "grant notification access in Settings, then retry",
                    )
                }
                val payload = rows.joinToString(",") { row ->
                    val pkg = (row["package"] as? String) ?: ""
                    val active = (row["is_active"] as? Boolean) ?: false
                    val state = (row["playback_state"] as? String) ?: "none"
                    """{"package":${jsonQuote(pkg)},"is_active":$active,"playback_state":${jsonQuote(state)}}"""
                }
                DeviceLanePolicy.ok(command.commandId, """{"sessions":[$payload]}""")
            }
            "device.media.now_playing" -> {
                val handle = jsonField(args, "session_id").orEmpty()
                if (handle.isBlank()) {
                    return DeviceLanePolicy.fail(command.commandId, "missing_session", "session_id required")
                }
                val row = DirectToolbox.mediaNowPlaying(app, handle)
                    ?: return DeviceLanePolicy.fail(
                        command.commandId,
                        "no_session",
                        "no active session for '$handle'",
                    )
                val keys = listOf("title", "artist", "album", "duration_ms")
                val body = keys.joinToString(",") { k ->
                    val v = row[k]
                    if (v is String) "\"$k\":${jsonQuote(v)}"
                    else if (v is Long) "\"$k\":$v"
                    else "\"$k\":${v ?: "null"}"
                }
                DeviceLanePolicy.ok(command.commandId, """{"package":${jsonQuote(handle)},$body}""")
            }
            "device.media.control" -> {
                val handle = jsonField(args, "session_id").orEmpty()
                val action = jsonField(args, "action").orEmpty()
                if (handle.isBlank() || action.isBlank()) {
                    return DeviceLanePolicy.fail(
                        command.commandId,
                        "missing_args",
                        "session_id and action required",
                    )
                }
                val pos = jsonLong(args, "position_ms")
                val out = DirectToolbox.mediaControl(app, handle, action, pos)
                val ok = (out["ok"] as? Boolean) ?: false
                if (!ok) {
                    return DeviceLanePolicy.fail(
                        command.commandId,
                        (out["error"] as? String) ?: "control_failed",
                        "media control failed",
                    )
                }
                DeviceLanePolicy.ok(
                    command.commandId,
                    """{"package":${jsonQuote(handle)},"action":${jsonQuote(action)}}""",
                )
            }
            "device.clipboard.get" -> {
                // Blocked is not the same as empty: Android 10+ withholds the clip from any
                // app that is neither focused nor the default IME, which is Companion's normal
                // state. Report that as a distinct error so the agent falls back to reading the
                // focused field over the a11y lane instead of trusting an empty string.
                when (val read = DirectToolbox.clipboardGet(app)) {
                    is DirectToolbox.ClipRead.Text ->
                        DeviceLanePolicy.ok(command.commandId, """{"text":${jsonQuote(read.text)}}""")
                    is DirectToolbox.ClipRead.Empty ->
                        DeviceLanePolicy.ok(command.commandId, """{"text":""}""")
                    is DirectToolbox.ClipRead.NotText ->
                        DeviceLanePolicy.fail(
                            command.commandId,
                            "clipboard_not_text",
                            read.mime ?: "clip has no text/plain item",
                        )
                    is DirectToolbox.ClipRead.Blocked ->
                        DeviceLanePolicy.fail(
                            command.commandId,
                            "clipboard_read_blocked",
                            "Android 10+ blocks clipboard reads unless the app is focused or the default IME",
                        )
                }
            }
            "device.clipboard.set" -> {
                val text = jsonField(args, "text").orEmpty()
                val ok = DirectToolbox.clipboardSet(app, text)
                if (!ok) return DeviceLanePolicy.fail(command.commandId, "clipboard_failed")
                DeviceLanePolicy.ok(command.commandId, """{"length":${text.length}}""")
            }
            "device.device.info" -> {
                val info = DirectToolbox.deviceInfo(app)
                val body = info.entries.joinToString(",") { (k, v) ->
                    if (v is String) "\"$k\":${jsonQuote(v)}"
                    else "\"$k\":$v"
                }
                DeviceLanePolicy.ok(command.commandId, "{$body}")
            }
            // ---------- Stream + NLS controls (L0) ----------
            "device.notifications.nls" -> {
                val n = DirectToolbox.nlsStatus(app)
                val body = n.entries.joinToString(",") { (k, v) ->
                    if (v is String) "\"$k\":${jsonQuote(v)}"
                    else "\"$k\":$v"
                }
                DeviceLanePolicy.ok(command.commandId, "{$body}")
            }
            "device.notifications.nls.enable" -> {
                val n = DirectToolbox.nlsEnable(app)
                val body = n.entries.joinToString(",") { (k, v) ->
                    if (v is String) "\"$k\":${jsonQuote(v)}"
                    else "\"$k\":$v"
                }
                DeviceLanePolicy.ok(command.commandId, "{$body}")
            }
            "device.notifications.stream" -> {
                val target = sticky.notifStreamTargetOrigin()
                val profile = target?.let { sticky.notifStreamProfileFor(it) }
                DeviceLanePolicy.ok(
                    command.commandId,
                    "{" +
                        "\"enabled\":${sticky.notifStreamEnabled}," +
                        "\"origin\":${jsonQuote(sticky.notifStreamOrigin.orEmpty())}," +
                        "\"target_origin\":${jsonQuote(target.orEmpty())}," +
                        "\"profile\":${jsonQuote(profile.orEmpty())}," +
                        "\"nls_bound\":${NotifStreamBus.listenerBound}" +
                    "}",
                )
            }
            "device.sms.list", "device.calls.log", "device.contacts.search" -> {
                // One shape for the three provider reads: run off the main thread, render rows,
                // and turn a missing grant into a named permission_denied rather than an empty
                // list an agent would read as "you have no messages".
                val limit = jsonLong(args, "limit")?.toInt() ?: 20
                runCatching {
                    when (command.action) {
                        "device.sms.list" -> "messages" to TelephonyToolbox.smsList(
                            app,
                            limit = limit,
                            address = jsonField(args, "address"),
                            query = jsonField(args, "query"),
                            sinceMs = jsonLong(args, "since_ms"),
                            box = jsonField(args, "box"),
                        )
                        "device.calls.log" -> "calls" to TelephonyToolbox.callLog(
                            app,
                            limit = limit,
                            type = jsonField(args, "type"),
                            sinceMs = jsonLong(args, "since_ms"),
                        )
                        else -> "contacts" to TelephonyToolbox.contactsSearch(
                            app,
                            query = jsonField(args, "query"),
                            limit = limit,
                        )
                    }
                }.fold(
                    onSuccess = { (key, rows) ->
                        val body = rows.joinToString(",") { row -> jsonObject(row) }
                        DeviceLanePolicy.ok(command.commandId, """{"$key":[$body],"count":${rows.size}}""")
                    },
                    onFailure = { t ->
                        DeviceLanePolicy.fail(
                            command.commandId,
                            TelephonyToolbox.errorCode(t),
                            TelephonyToolbox.errorMessage(t),
                        )
                    },
                )
            }
            // L2 intent handoffs: alarm, timer, play-from-search, calendar insert, share,
            // settings deep link, uninstall. Args are read through a typed accessor over the
            // flat argument map.
            "device.alarm.set", "device.timer.set", "device.media.play_search",
            "device.calendar.add", "device.share", "device.settings.open",
            "device.apps.uninstall" -> {
                val typed = IntentToolbox.Args { key -> jsonField(args, key) ?: JsonArgs.numberArg(args, key) }
                runCatching { IntentToolbox.launchTask(app, command.action, typed) }.fold(
                    onSuccess = { info -> DeviceLanePolicy.ok(command.commandId, jsonObject(info)) },
                    onFailure = { t ->
                        DeviceLanePolicy.fail(
                            command.commandId,
                            IntentToolbox.errorCode(t),
                            t.message ?: "handoff failed",
                        )
                    },
                )
            }
            // L0 read surfaces. Each raises a named failure rather than returning empty data.
            "device.calendar.list", "device.location.last", "device.battery",
            "device.power.state", "device.thermal", "device.apps.usage",
            "device.audio.dnd", "device.audio.dnd.set" -> {
                runCatching {
                    when (command.action) {
                        "device.calendar.list" -> "events" to SystemToolbox.calendarList(
                            app,
                            fromMs = jsonLong(args, "from_ms"),
                            toMs = jsonLong(args, "to_ms"),
                            limit = jsonLong(args, "limit")?.toInt() ?: 20,
                        )
                        "device.apps.usage" -> "apps" to SystemToolbox.appUsage(
                            app,
                            sinceMs = jsonLong(args, "since_ms"),
                            limit = jsonLong(args, "limit")?.toInt() ?: 20,
                        )
                        "device.location.last" -> null to SystemToolbox.locationLast(app)
                        "device.battery" -> null to SystemToolbox.battery(app)
                        "device.power.state" -> null to SystemToolbox.powerState(app)
                        "device.thermal" -> null to SystemToolbox.thermal(app)
                        "device.audio.dnd" -> null to SystemToolbox.dndGet(app)
                        else -> null to SystemToolbox.dndSet(
                            app,
                            jsonField(args, "mode") ?: throw IllegalArgumentException("mode required"),
                        )
                    }
                }.fold(
                    onSuccess = { (listKey, payload) ->
                        val body = if (listKey == null) {
                            @Suppress("UNCHECKED_CAST")
                            jsonObject(payload as Map<String, Any?>)
                        } else {
                            @Suppress("UNCHECKED_CAST")
                            val rows = payload as List<Map<String, Any?>>
                            """{"$listKey":[${rows.joinToString(",") { jsonObject(it) }}],"count":${rows.size}}"""
                        }
                        DeviceLanePolicy.ok(command.commandId, body)
                    },
                    onFailure = { t ->
                        DeviceLanePolicy.fail(
                            command.commandId,
                            SystemToolbox.errorCode(t),
                            SystemToolbox.errorMessage(t),
                        )
                    },
                )
            }
            "device.voice.speak" -> {
                val text = jsonField(args, "text").orEmpty()
                if (text.isBlank()) {
                    return DeviceLanePolicy.fail(command.commandId, "missing_args", "text required")
                }
                runCatching {
                    SpeechToolbox.speak(
                        app,
                        text = text,
                        queue = jsonBool(args, "queue") ?: false,
                        rate = jsonNumber(args, "rate"),
                        pitch = jsonNumber(args, "pitch"),
                        waitMs = jsonLong(args, "wait_ms") ?: 0L,
                    )
                }.fold(
                    onSuccess = { info -> DeviceLanePolicy.ok(command.commandId, jsonObject(info)) },
                    onFailure = { t ->
                        DeviceLanePolicy.fail(
                            command.commandId,
                            SpeechToolbox.errorCode(t),
                            t.message ?: "speak failed",
                        )
                    },
                )
            }
            "device.voice.stop" -> {
                val had = SpeechToolbox.stop()
                DeviceLanePolicy.ok(command.commandId, """{"stopped":$had}""")
            }
            "device.voice.status" -> {
                DeviceLanePolicy.ok(command.commandId, jsonObject(SpeechToolbox.status(app)))
            }
            "device.sms.send" -> {
                val to = jsonField(args, "address").orEmpty()
                val body = jsonField(args, "body").orEmpty()
                if (to.isBlank() || body.isEmpty()) {
                    return DeviceLanePolicy.fail(
                        command.commandId,
                        "missing_args",
                        "address and a non-empty body required",
                    )
                }
                runCatching { TelephonyToolbox.smsSend(app, to, body) }.fold(
                    // Never echo the body: it is a private message to a real person.
                    onSuccess = { parts ->
                        DeviceLanePolicy.ok(
                            command.commandId,
                            """{"sent":true,"parts":$parts,"length":${body.length}}""",
                        )
                    },
                    onFailure = { t ->
                        DeviceLanePolicy.fail(
                            command.commandId,
                            TelephonyToolbox.errorCode(t),
                            TelephonyToolbox.errorMessage(t),
                        )
                    },
                )
            }
            "device.sms.compose", "device.calls.dial", "device.calls.place" -> {
                // L2 intent handoffs: these put an app on screen. compose/dial need no
                // permission at all — the messaging app or dialer opens pre-filled and the user
                // completes it, which is why they are the route to prefer over sms.send.
                val to = jsonField(args, "address").orEmpty().trim()
                if (to.isBlank()) {
                    return DeviceLanePolicy.fail(command.commandId, "missing_args", "address required")
                }
                val body = jsonField(args, "body").orEmpty()
                runCatching { IntentToolbox.launch(app, command.action, to, body) }.fold(
                    onSuccess = { info -> DeviceLanePolicy.ok(command.commandId, jsonObject(info)) },
                    onFailure = { t ->
                        DeviceLanePolicy.fail(
                            command.commandId,
                            IntentToolbox.errorCode(t),
                            t.message ?: "handoff failed",
                        )
                    },
                )
            }
            "device.notifications.actions" -> {
                val key = jsonField(args, "key").orEmpty()
                if (key.isBlank()) {
                    return DeviceLanePolicy.fail(command.commandId, "missing_args", "key required")
                }
                NotifActions.listActions(key).fold(
                    onSuccess = { rows ->
                        val body = rows.joinToString(",") { r ->
                            """{"index":${r.index},"title":${jsonQuote(r.title)},"accepts_text":${r.acceptsText}}"""
                        }
                        DeviceLanePolicy.ok(command.commandId, """{"actions":[$body]}""")
                    },
                    onFailure = { t ->
                        DeviceLanePolicy.fail(
                            command.commandId,
                            NotifActions.errorCode(t),
                            NotifActions.errorMessage(t),
                        )
                    },
                )
            }
            "device.notifications.action" -> {
                val key = jsonField(args, "key").orEmpty()
                val index = jsonLong(args, "index")?.toInt()
                if (key.isBlank() || index == null) {
                    return DeviceLanePolicy.fail(
                        command.commandId,
                        "missing_args",
                        "key and index required; list them with the notification actions tool",
                    )
                }
                NotifActions.fireAction(app, key, index).fold(
                    onSuccess = { title ->
                        DeviceLanePolicy.ok(
                            command.commandId,
                            """{"fired":${jsonQuote(title)},"index":$index}""",
                        )
                    },
                    onFailure = { t ->
                        DeviceLanePolicy.fail(
                            command.commandId,
                            NotifActions.errorCode(t),
                            NotifActions.errorMessage(t),
                        )
                    },
                )
            }
            "device.notifications.reply" -> {
                val key = jsonField(args, "key").orEmpty()
                val text = jsonField(args, "text")
                if (key.isBlank() || text.isNullOrEmpty()) {
                    return DeviceLanePolicy.fail(
                        command.commandId,
                        "missing_args",
                        "key and a non-empty text required",
                    )
                }
                NotifActions.reply(app, key, text).fold(
                    onSuccess = { title ->
                        // Never echo the body back: replies land in the user's private threads.
                        DeviceLanePolicy.ok(
                            command.commandId,
                            """{"replied":true,"action":${jsonQuote(title)},"length":${text.length}}""",
                        )
                    },
                    onFailure = { t ->
                        DeviceLanePolicy.fail(
                            command.commandId,
                            NotifActions.errorCode(t),
                            NotifActions.errorMessage(t),
                        )
                    },
                )
            }
            "device.notifications.dismiss" -> {
                val key = jsonField(args, "key").orEmpty()
                if (key.isBlank()) {
                    return DeviceLanePolicy.fail(command.commandId, "missing_args", "key required")
                }
                NotifActions.dismiss(key).fold(
                    onSuccess = { DeviceLanePolicy.ok(command.commandId, """{"dismissed":true}""") },
                    onFailure = { t ->
                        DeviceLanePolicy.fail(
                            command.commandId,
                            NotifActions.errorCode(t),
                            NotifActions.errorMessage(t),
                        )
                    },
                )
            }
            "device.notifications.snooze" -> {
                val key = jsonField(args, "key").orEmpty()
                val ms = jsonLong(args, "duration_ms")
                if (key.isBlank() || ms == null) {
                    return DeviceLanePolicy.fail(
                        command.commandId,
                        "missing_args",
                        "key and duration_ms required",
                    )
                }
                NotifActions.snooze(key, ms).fold(
                    onSuccess = { applied ->
                        DeviceLanePolicy.ok(command.commandId, """{"snoozed_ms":$applied}""")
                    },
                    onFailure = { t ->
                        DeviceLanePolicy.fail(
                            command.commandId,
                            NotifActions.errorCode(t),
                            NotifActions.errorMessage(t),
                        )
                    },
                )
            }
            "device.notifications.stream.set" -> {
                // `enabled` is declared as a boolean in the tool schema, so it arrives unquoted;
                // hasEnabled tracks presence separately from the parsed value so a malformed
                // value still reports invalid_enabled rather than missing_args.
                val hasEnabled = Regex("\"enabled\"\\s*:").containsMatchIn(args)
                val enabledParsed = jsonBool(args, "enabled")
                val originRaw = jsonField(args, "origin")
                val profileRaw = jsonField(args, "profile")
                if (!hasEnabled && originRaw == null && profileRaw == null) {
                    return DeviceLanePolicy.fail(
                        command.commandId,
                        "missing_args",
                        "pass enabled=false to stop sharing; enable and routing require the phone UI",
                    )
                }
                // Validate before touching anything: a rejected call must not have moved the target.
                if (hasEnabled && enabledParsed == null) {
                    return DeviceLanePolicy.fail(
                        command.commandId,
                        "invalid_enabled",
                        "enabled must be one of true/false",
                    )
                }
                if (enabledParsed == true || originRaw != null || profileRaw != null) {
                    return DeviceLanePolicy.fail(command.commandId, "phone_consent_required", "Choose apps and destination and enable sharing in the phone UI.")
                }
                setNotifStreamEnabled(false, deferLaneRefresh = true)
                val target = sticky.notifStreamTargetOrigin()
                val profile = target?.let { sticky.notifStreamProfileFor(it) }
                DeviceLanePolicy.ok(
                    command.commandId,
                    "{" +
                        "\"enabled\":${sticky.notifStreamEnabled}," +
                        "\"origin\":${jsonQuote(sticky.notifStreamOrigin.orEmpty())}," +
                        "\"target_origin\":${jsonQuote(target.orEmpty())}," +
                        "\"profile\":${jsonQuote(profile.orEmpty())}," +
                        "\"nls_bound\":${NotifStreamBus.listenerBound}" +
                    "}",
                )
            }
            else -> DeviceLanePolicy.fail(command.commandId, "capability_denied")
        }
    }

    private fun swipeSpec(args: String, service: CompanionAccessibilityService?): SwipeSpec? {
        val x1 = jsonNumber(args, "x1")
        val y1 = jsonNumber(args, "y1")
        val x2 = jsonNumber(args, "x2")
        val y2 = jsonNumber(args, "y2")
        if (x1 != null && y1 != null && x2 != null && y2 != null) {
            return DeviceGestures.swipe(x1, y1, x2, y2)
        }
        val from = lastNodes.find { it.ref == jsonField(args, "from_ref") }
        val to = lastNodes.find { it.ref == jsonField(args, "to_ref") }
        if (from != null && to != null && from.bounds.size >= 4 && to.bounds.size >= 4) {
            return DeviceGestures.swipe(
                (from.bounds[0] + from.bounds[2]) / 2f,
                (from.bounds[1] + from.bounds[3]) / 2f,
                (to.bounds[0] + to.bounds[2]) / 2f,
                (to.bounds[1] + to.bounds[3]) / 2f,
            )
        }
        val dx = jsonNumber(args, "dx")
        val dy = jsonNumber(args, "dy")
        if (dx != null && dy != null) {
            val (w, h) = service?.displaySize() ?: (1080 to 2400)
            val cx = w / 2f
            val cy = h / 2f
            return DeviceGestures.swipe(cx, cy, cx + dx, cy + dy)
        }
        return null
    }

    private fun noteAudit(action: String, app: String, ok: Boolean, code: String) {
        val row = DeviceAudit.row(action = action, app = app, ok = ok, code = code)
        auditRows = DeviceAudit.append(auditRows, row)
        val line = "${row.action} ${if (row.ok) "ok" else row.code} ${row.app}".trim()
        _state.update { it.copy(lastAudit = line, foregroundApp = CompanionAccessibilityService.foregroundApp) }
    }

    private fun jsonField(raw: String, key: String): String? = JsonArgs.string(raw, key)

    /**
     * Read a boolean argument.
     *
     * [jsonField] only matches a *quoted* value, so a real JSON boolean (`"enabled": true`) is
     * invisible to it — and the tool schemas declare these as booleans, so that is exactly what
     * a well-behaved caller sends. Accept both, plus the usual string spellings, so the wire
     * format and the schema agree.
     */
    private fun jsonBool(raw: String, key: String): Boolean? {
        val match = Regex("\"${Regex.escape(key)}\"\\s*:\\s*\"?([A-Za-z01]+)\"?").find(raw)
        return when (match?.groupValues?.getOrNull(1)?.lowercase()) {
            "true", "1", "yes", "on" -> true
            "false", "0", "no", "off" -> false
            else -> null
        }
    }

    /** Pixel coordinates / TTS rate: Float precision is plenty. Timestamps and counts use [jsonLong]. */
    private fun jsonNumber(raw: String, key: String): Float? = JsonArgs.double(raw, key)?.toFloat()

    private fun jsonLong(raw: String, key: String): Long? = JsonArgs.long(raw, key)

    private fun jsonXy(raw: String): Pair<Float, Float>? {
        val match = Regex("\"xy\"\\s*:\\s*\\[\\s*(-?\\d+(?:\\.\\d+)?)\\s*,\\s*(-?\\d+(?:\\.\\d+)?)").find(raw)
        val x = match?.groupValues?.getOrNull(1)?.toFloatOrNull() ?: return null
        val y = match.groupValues.getOrNull(2)?.toFloatOrNull() ?: return null
        return x to y
    }

    // Delegated to a tested, spec-correct encoder: the previous inline version escaped only
    // `\` and `"`, so a newline in an SMS body, notification text or snapshot label produced a
    // payload the host could not parse — surfacing as a timeout rather than an error.
    private fun jsonQuote(value: String): String = JsonText.quote(value)

    private fun jsonObject(row: Map<String, Any?>): String = JsonText.obj(row)
}

/** Pairing phase derives from the stored credential, but only for the origin it was issued by. */
private fun DeviceNodeState.withCred(cred: DeviceCred?, origin: String?): DeviceNodeState {
    val mismatch = cred != null && cred.origin.isNotBlank() && !origin.isNullOrBlank() &&
        deviceLaneKey(cred.origin) != deviceLaneKey(origin)
    if (cred == null || mismatch) {
        return copy(pairingPhase = PairingPhase.IDLE, pairingCode = "", deviceId = null, deviceProfileId = null)
    }
    return copy(
        pairingPhase = PairingPhase.PAIRED,
        pairingCode = "",
        deviceId = cred.deviceId,
        deviceProfileId = cred.profileId,
    )
}

/** Preserve proxy prefixes when identifying a paired device lane. */
internal fun deviceLaneKey(origin: String): String = WakePolicy.topicOwnerKey(origin).orEmpty()
