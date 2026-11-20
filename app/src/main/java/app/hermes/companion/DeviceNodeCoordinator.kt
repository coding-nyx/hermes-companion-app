package app.hermes.companion

import android.os.Build
import android.os.PowerManager
import android.os.SystemClock

import android.content.Intent
import android.provider.Settings
import android.util.Base64
import androidx.core.content.ContextCompat
import app.hermes.companion.data.local.DeviceCredStore
import app.hermes.companion.data.local.StickyStore
import app.hermes.companion.data.remote.DashboardClient
import app.hermes.companion.data.remote.DashboardException
import app.hermes.companion.data.remote.HostClientPool
import app.hermes.companion.device.CompanionAccessibilityService
import app.hermes.companion.device.DirectToolbox
import app.hermes.companion.device.HandsBridge
import app.hermes.companion.device.IntentToolbox
import app.hermes.companion.device.HandsService
import app.hermes.companion.device.NotifActions
import app.hermes.companion.device.NotifStreamBus
import app.hermes.companion.device.SpeechToolbox
import app.hermes.companion.device.SystemToolbox
import app.hermes.companion.device.NotifStreamEvent
import app.hermes.companion.device.StopStreamReceiver
import app.hermes.companion.device.TelephonyToolbox
import app.hermes.companion.domain.CompactTree
import app.hermes.companion.domain.DeviceArming
import app.hermes.companion.domain.DeviceAudit
import app.hermes.companion.domain.DeviceAuditRow
import app.hermes.companion.domain.DeviceGestures
import app.hermes.companion.domain.JsonText
import app.hermes.companion.domain.DeviceLanePolicy
import app.hermes.companion.domain.PairingPolicy
import app.hermes.companion.domain.ScreenHoldPolicy
import app.hermes.companion.domain.ScreenTimeoutController
import app.hermes.companion.domain.ScreenTimeoutPolicy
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Everything the phone knows about itself as a device node. Mirrored into the UI by the ViewModel. */
data class DeviceNodeState(
    val pairingPhase: PairingPhase = PairingPhase.IDLE,
    val pairingCode: String = "",
    val deviceId: String? = null,
    val deviceLabel: String = "",
    val deviceProfileId: String? = null,
    val laneOpen: Boolean = false,
    val a11yBound: Boolean = false,
    val foregroundApp: String = "",
    val lastAudit: String = "",
    val arm: DeviceArm = DeviceArm.DISARMED,
    val protectedCustom: List<String> = emptyList(),
    val protectedError: String? = null,
    /** Hosts this phone is paired with (normalised origins) and the lanes currently open (A8.5). */
    val pairedHosts: List<String> = emptyList(),
    val openLanes: Set<String> = emptySet(),
    val notifStreamEnabled: Boolean = false,
    val notifStreamOrigin: String? = null,
    val notifStreamProfile: String? = null,
    val nlsBound: Boolean = false,
    val notifLastAgeMs: Long? = null,
    val keepScreenOnWhileArmed: Boolean = false,
    val screenHoldActive: Boolean = false,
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
    private val _state = MutableStateFlow(
        DeviceNodeState(
            protectedCustom = sticky.protectedPackages.sorted(),
            pairedHosts = deviceCreds.loadAll().map { it.origin },
            notifStreamEnabled = sticky.notifStreamEnabled,
            notifStreamOrigin = sticky.notifStreamTargetOrigin(),
            notifStreamProfile = sticky.notifStreamTargetOrigin()?.let { sticky.notifStreamProfileFor(it) },
            nlsBound = NotifStreamBus.listenerBound,
            keepScreenOnWhileArmed = sticky.keepScreenOnWhileArmed,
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
    private var screenTimeoutRetryJob: Job? = null
    private var screenTimeoutRetriesScheduled = 0
    private val armLifecycleLock = Any()
    private var screenHoldJob: Job? = null
    private var screenHoldState = ScreenHoldPolicy.State()
    private var screenHoldLock: PowerManager.WakeLock? = null
    private val powerManager: PowerManager? by lazy {
        runCatching { app.getSystemService(PowerManager::class.java) }.getOrNull()
    }
    private val screenTimeoutController = ScreenTimeoutController(
        readCurrent = { currentScreenTimeout() },
        writeCurrent = { value ->
            Settings.System.canWrite(app) && runCatching {
                Settings.System.putInt(app.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, value)
            }.getOrDefault(false)
        },
        loadOwed = {
            sticky.screenTimeoutOwed()?.let { (previous, applied) ->
                ScreenTimeoutPolicy.OwedRestore(previousMs = previous, appliedMs = applied)
            }
        },
        saveOwed = { sticky.setScreenTimeoutOwed(it.previousMs, it.appliedMs) },
        clearOwed = sticky::clearScreenTimeoutOwed,
    )
    private var pairJob: Job? = null
    /**
     * Set when a command changed the stream config and therefore owes a lane re-registration.
     * The refresh tears down and reopens the lane, which would kill the response path for the
     * very command that asked for it — so [handleCommand] runs it *after* the reply is sent.
     */
    private var pendingLaneRefresh = false
    private var lastRefs: Set<String> = emptySet()
    private var lastNodes: List<SnapshotNode> = emptyList()
    private val rateHits = mutableListOf<Long>()
    private var auditRows: List<DeviceAuditRow> = emptyList()
    private val pendingNotifs = ArrayDeque<NotifStreamEvent>()
    private val pendingNotifCap = 32
    private var lastNotifAtMs: Long? = null

    init {
        // Volume chord, notification tap (DisarmReceiver) and HandsService teardown all land here.
        HandsBridge.onDisarm = { disarm() }
        reconcileScreenTimeout("startup recovery")
        syncNotifBusConfig()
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
        if (sticky.stayConnected || sticky.notifStreamEnabled) startAllLanes()
        scope.launch {
            NotifStreamBus.events.collect { ev ->
                forwardNotif(ev)
            }
        }
        scope.launch {
            while (isActive) {
                delay(2_000)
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
        val byKey = deviceCreds.loadAll().associateBy { HostClientPool.key(it.origin) }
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
                laneOpen = HostClientPool.key(origin) in it.openLanes,
            )
        }
        startAllLanes()
        if (_state.value.arm != DeviceArm.DISARMED) syncHands(armed = true)
    }

    /** Operator gone with nothing armed: drop every lane. Arm state is untouched. */
    fun unbind() {
        lanes.keys.toList().forEach { stopLane(it) }
        origin = null
    }

    // ---- arming -----------------------------------------------------------------------------

    fun arm() = synchronized(armLifecycleLock) {
        val wasDisarmed = _state.value.arm == DeviceArm.DISARMED
        val next = DeviceArming.arm(_state.value.arm)
        _state.update { it.copy(arm = next) }
        if (next != DeviceArm.DISARMED) {
            if (wasDisarmed) {
                applyScreenHold(ScreenHoldPolicy.Event.Arm(SystemClock.elapsedRealtime()))
                if (sticky.screenTimeoutOwed() != null) reconcileScreenTimeout("next arm")
                if (sticky.screenTimeoutOwed() == null) applyScreenTimeoutForArm()
            }
            bumpIdle()
            syncHands(armed = true)
        }
    }

    fun disarm() = disarm(ScreenHoldPolicy.Event.Disarm)

    private fun disarm(releaseEvent: ScreenHoldPolicy.Event) = synchronized(armLifecycleLock) {
        idleJob?.cancel()
        idleJob = null
        _state.update { it.copy(arm = DeviceArming.disarm()) }
        applyScreenHold(releaseEvent)
        reconcileScreenTimeout("disarm")
        syncHands(armed = false)
    }

    fun setA11yBound(bound: Boolean) {
        val on = bound || CompanionAccessibilityService.bound
        // Losing accessibility downgrades the session to the L0 lane; it does not end it.
        // Disarming here would take the direct-API tools down with the a11y tree, which is
        // the coupling the L0 lane exists to remove. The kill switch and the idle
        // auto-disarm timer stay exactly as they were.
        _state.update { st ->
            st.copy(
                a11yBound = on,
                foregroundApp = CompanionAccessibilityService.foregroundApp,
            )
        }
    }

    private fun bumpIdle() {
        if (_state.value.arm != DeviceArm.DISARMED) {
            applyScreenHold(ScreenHoldPolicy.Event.Command(SystemClock.elapsedRealtime()))
        }
        idleJob?.cancel()
        idleJob = scope.launch {
            delay(DeviceLanePolicy.IDLE_DISARM_MS)
            disarm(ScreenHoldPolicy.Event.IdleExpiry)
        }
    }

    private fun applyScreenHold(event: ScreenHoldPolicy.Event) {
        val out = ScreenHoldPolicy.transition(screenHoldState, event)
        screenHoldState = out.state
        _state.update { it.copy(screenHoldActive = out.state.active) }
        when (out.decision) {
            ScreenHoldPolicy.Decision.ACQUIRE, ScreenHoldPolicy.Decision.EXTEND -> {
                val remaining = (out.state.holdUntilMs ?: 0L) - SystemClock.elapsedRealtime()
                if (remaining > 0L) acquireScreenHold(remaining)
                screenHoldJob?.cancel()
                screenHoldJob = scope.launch {
                    delay(remaining.coerceAtLeast(0L))
                    applyScreenHold(ScreenHoldPolicy.Event.TimeReached(SystemClock.elapsedRealtime()))
                }
            }
            ScreenHoldPolicy.Decision.RELEASE -> releaseScreenHold()
            ScreenHoldPolicy.Decision.NONE -> Unit
        }
    }

    @Suppress("DEPRECATION")
    private fun acquireScreenHold(timeoutMs: Long): Boolean {
        val pm = powerManager ?: return false
        return runCatching {
            val lock = screenHoldLock ?: pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "hermes:screen-hold",
            ).also {
                it.setReferenceCounted(false)
                screenHoldLock = it
            }
            if (lock.isHeld) lock.release()
            lock.acquire(timeoutMs.coerceAtLeast(1L))
            true
        }.getOrDefault(false)
    }

    private fun releaseScreenHold() {
        screenHoldJob?.cancel()
        screenHoldJob = null
        runCatching { screenHoldLock?.takeIf { it.isHeld }?.release() }
    }

    fun setKeepScreenOnWhileArmed(enabled: Boolean) = synchronized(armLifecycleLock) {
        if (enabled && !Settings.System.canWrite(app)) {
            noteScreenTimeout("screen timeout permission required")
            return@synchronized
        }
        sticky.keepScreenOnWhileArmed = enabled
        _state.update { it.copy(keepScreenOnWhileArmed = enabled) }
        if (enabled && _state.value.arm != DeviceArm.DISARMED) applyScreenTimeoutForArm()
        else if (!enabled) reconcileScreenTimeout("setting disabled")
    }

    private fun currentScreenTimeout(): Int? = runCatching {
        Settings.System.getInt(app.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT)
    }.getOrNull()

    private fun applyScreenTimeoutForArm() {
        when (screenTimeoutController.arm(sticky.keepScreenOnWhileArmed)) {
            ScreenTimeoutController.Result.READ_UNAVAILABLE -> noteScreenTimeout("screen timeout unavailable")
            ScreenTimeoutController.Result.PERSIST_FAILED -> noteScreenTimeout("screen timeout restore could not be persisted")
            ScreenTimeoutController.Result.WRITE_FAILED -> {
                sticky.keepScreenOnWhileArmed = false
                _state.update { it.copy(keepScreenOnWhileArmed = false) }
                noteScreenTimeout("screen timeout permission unavailable")
            }
            else -> Unit
        }
    }

    private fun reconcileScreenTimeout(reason: String) {
        val result = screenTimeoutController.reconcile()
        val retryDelay = ScreenTimeoutController.restoreRetryDelayMs(result, screenTimeoutRetriesScheduled)
        if (retryDelay != null) {
            if (screenTimeoutRetryJob?.isActive != true) {
                val retryNumber = ++screenTimeoutRetriesScheduled
                noteScreenTimeout("screen timeout restore pending: $reason; retry $retryNumber/${ScreenTimeoutController.MAX_RESTORE_RETRIES}")
                screenTimeoutRetryJob = scope.launch {
                    delay(retryDelay)
                    screenTimeoutRetryJob = null
                    synchronized(armLifecycleLock) {
                        reconcileScreenTimeout("backoff retry $retryNumber")
                    }
                }
            }
            return
        }

        screenTimeoutRetryJob?.cancel()
        screenTimeoutRetryJob = null
        val retriesExhausted = result in setOf(
            ScreenTimeoutController.Result.READ_UNAVAILABLE,
            ScreenTimeoutController.Result.RESTORE_PENDING,
        )
        screenTimeoutRetriesScheduled = 0
        when (result) {
            ScreenTimeoutController.Result.RESTORED -> noteScreenTimeout("screen timeout restored: $reason")
            ScreenTimeoutController.Result.DROPPED_NOT_APPLIED -> noteScreenTimeout("screen timeout restore no longer needed")
            ScreenTimeoutController.Result.DROPPED_USER_CHANGED ->
                noteScreenTimeout("screen timeout changed by user; restore skipped")
            ScreenTimeoutController.Result.READ_UNAVAILABLE,
            ScreenTimeoutController.Result.RESTORE_PENDING -> if (retriesExhausted) {
                noteScreenTimeout("screen timeout restore pending: retries exhausted")
            }
            else -> Unit
        }
    }

    private fun noteScreenTimeout(message: String) {
        _state.update { it.copy(lastAudit = message) }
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
        sticky.protectedPackages = next
        _state.update { it.copy(protectedCustom = next.toList(), protectedError = null) }
        syncNotifBusConfig()
        refreshLaneRegistrations()
    }

    fun removeProtectedPackage(pkg: String) {
        val next = (sticky.protectedPackages - pkg).toSortedSet()
        sticky.protectedPackages = next
        _state.update { it.copy(protectedCustom = next.toList(), protectedError = null) }
        refreshLaneRegistrations()
    }


    // ---- notification stream (A13.2) --------------------------------------------------------

    /**
     * @param deferLaneRefresh when true, record that lanes need re-registering instead of doing
     *   it now. Command handlers pass true so their reply is not lost with the bounced lane.
     */
    fun setNotifStreamEnabled(enabled: Boolean, deferLaneRefresh: Boolean = false) {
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

    fun setNotifStreamTarget(origin: String?, profileId: String?, deferLaneRefresh: Boolean = false) {
        val cleanOrigin = origin?.trim()?.takeIf { it.isNotBlank() }
        sticky.notifStreamOrigin = cleanOrigin
        val target = sticky.notifStreamTargetOrigin()
        if (target != null && !profileId.isNullOrBlank()) {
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


    private fun syncNotifBusConfig() {
        NotifStreamBus.configure(
            enabled = sticky.notifStreamEnabled,
            protectedPackages = sticky.protectedPackages,
            selfPackageName = app.packageName,
        )
    }

    /** Keep an FGS alive while stream is on even if stay-connected is off. */
    private fun syncStayForStream() {
        val need = sticky.notifStreamEnabled || sticky.stayConnected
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

    private fun forwardNotif(ev: NotifStreamEvent) {
        if (!sticky.notifStreamEnabled) return
        lastNotifAtMs = System.currentTimeMillis()
        _state.update {
            it.copy(notifLastAgeMs = 0L, nlsBound = NotifStreamBus.listenerBound)
        }
        val target = sticky.notifStreamTargetOrigin() ?: run {
            bufferNotif(ev)
            return
        }
        val cred = deviceCreds.load(target) ?: run {
            bufferNotif(ev)
            return
        }
        val profile = sticky.notifStreamProfileFor(target) ?: cred.profileId
        val client = clients.existing(target)
        if (client == null || !client.deviceLaneOpen()) {
            bufferNotif(ev)
            return
        }
        val notifJson = buildNotifJson(ev)
        val ok = client.sendDeviceEvent(
            event = "notification",
            deviceId = cred.deviceId,
            profile = profile,
            tsMs = ev.postTimeMs,
            notificationJson = notifJson,
        )
        if (!ok) bufferNotif(ev)
        else flushPending(target, cred.deviceId, profile)
    }

    private fun bufferNotif(ev: NotifStreamEvent) {
        while (pendingNotifs.size >= pendingNotifCap) pendingNotifs.removeFirst()
        pendingNotifs.addLast(ev)
    }

    private fun flushPending(origin: String, deviceId: String, profile: String) {
        val client = clients.existing(origin) ?: return
        while (pendingNotifs.isNotEmpty() && client.deviceLaneOpen()) {
            val ev = pendingNotifs.removeFirst()
            val ok = client.sendDeviceEvent(
                event = "notification",
                deviceId = deviceId,
                profile = profile,
                tsMs = ev.postTimeMs,
                notificationJson = buildNotifJson(ev),
            )
            if (!ok) {
                pendingNotifs.addFirst(ev)
                break
            }
        }
    }

    private fun buildNotifJson(ev: NotifStreamEvent): String =
        """{"key":${jsonQuote(ev.key)},"package":${jsonQuote(ev.packageName)},"title":${jsonQuote(ev.title)},"text":${jsonQuote(ev.text)},"category":${jsonQuote(ev.category)},"ongoing":${ev.ongoing},"clearable":${ev.clearable}}"""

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
            if (!stillPaired) disarm()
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
            if (stillPaired && _state.value.arm != DeviceArm.DISARMED) syncHands(true)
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
        val key = HostClientPool.key(laneOrigin)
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
                    // After lane is up, push stream status + flush buffered notifs for this target.
                    if (HostClientPool.key(laneOrigin) == HostClientPool.key(sticky.notifStreamTargetOrigin().orEmpty())) {
                        pushStreamStatus()
                        flushPending(laneOrigin, cred.deviceId, sticky.notifStreamProfileFor(laneOrigin) ?: cred.profileId)
                    }
                    if (_state.value.deviceLabel.isBlank()) {
                        _state.update { it.copy(deviceLabel = label) }
                    }
                    markLane(key, open = true)
                    backoff = 1_000L
                    client(laneOrigin).deviceCommands().collect { handleCommand(laneOrigin, it) }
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
        _state.update {
            val lanesNow = if (open) it.openLanes + key else it.openLanes - key
            it.copy(
                openLanes = lanesNow,
                laneOpen = origin?.let { o -> HostClientPool.key(o) in lanesNow } ?: false,
            )
        }
        val lanesNow = _state.value.openLanes
        if (open && _state.value.arm != DeviceArm.DISARMED) {
            // A transient close releases the lock only when it was the final live lane; reconnect
            // restores it within the original cap and never grants fresh consent.
            applyScreenHold(ScreenHoldPolicy.Event.Command(SystemClock.elapsedRealtime()))
        } else if (!open && lanesNow.isEmpty()) {
            applyScreenHold(ScreenHoldPolicy.Event.LaneTeardown)
        }
        if (open && sticky.screenTimeoutOwed() != null) {
            synchronized(armLifecycleLock) { reconcileScreenTimeout("lane open") }
        }
        // The kill-switch notification names live lanes; keep it current while armed.
        if (_state.value.arm != DeviceArm.DISARMED) syncHands(armed = true)
        if (sticky.notifStreamEnabled || sticky.stayConnected) StayConnectedService.refresh(app)
    }

    private fun stopLane(laneOrigin: String) {
        val key = HostClientPool.key(laneOrigin)
        lanes.remove(key)?.cancel()
        clients.existing(laneOrigin)?.closeDeviceLane()
        lastRefs = emptySet()
        lastNodes = emptyList()
        markLane(key, open = false)
    }

    private suspend fun ensureInteractiveForL1(action: String): Boolean {
        if (!DeviceLanePolicy.isL1Action(action)) return true
        val pm = powerManager ?: return false
        if (runCatching { pm.isInteractive }.getOrDefault(false)) return true

        val remaining = (screenHoldState.holdUntilMs ?: 0L) - SystemClock.elapsedRealtime()
        if (!screenHoldState.active || remaining <= 0L || !acquireScreenHold(remaining)) return false
        delay(250L)
        if (!runCatching { pm.isInteractive }.getOrDefault(false)) return false
        // Force a fresh root lookup, but invalidate old refs: traversal refs can be reused by a
        // different post-wake window and must not authorize a click against that new surface.
        runCatching { CompanionAccessibilityService.instance?.snapshot() }
        lastNodes = emptyList()
        lastRefs = emptySet()
        return true
    }

    private fun beginAuthorizedExec(authorizedArm: DeviceArm, foregroundApp: String): Boolean {
        while (true) {
            val current = _state.value
            val exec = DeviceArming.beginExecIfAuthorized(authorizedArm, current.arm) ?: return false
            if (exec == current.arm) return true
            if (_state.compareAndSet(current, current.copy(arm = exec, foregroundApp = foregroundApp))) return true
        }
    }

    private suspend fun handleCommand(laneOrigin: String, command: DeviceCommand) {
        val st = _state.value
        val args = command.argumentsJson
        val ref = jsonField(args, "ref") ?: jsonField(args, "from_ref")
        val target = jsonField(args, "package")
        var fg = CompanionAccessibilityService.foregroundApp
        // Read the binding live, like foregroundApp above. `_state.a11yBound` is only
        // refreshed while MainActivity is observing the setting, so a grant revoked while the
        // app sits in the background leaves it stale — and a stale `true` let the L1 lane
        // through to return an empty tree with ok:true instead of refusing a11y_unavailable.
        var a11yLive = CompanionAccessibilityService.bound
        if (!DeviceGestures.allowRate(System.currentTimeMillis(), rateHits)) {
            noteAudit(command.action, fg, false, "rate_limited")
            client(laneOrigin).replyDevice(DeviceLanePolicy.fail(command.commandId, "rate_limited"))
            return
        }
        if (st.arm != DeviceArm.DISARMED && !ensureInteractiveForL1(command.action)) {
            noteAudit(command.action, target ?: fg, false, "screen_off")
            client(laneOrigin).replyDevice(DeviceLanePolicy.fail(command.commandId, "screen_off"))
            return
        }
        // Waking can replace the lockscreen/foreground window and the accessibility binding.
        // Authorize against the post-wake values, never those captured before the wake attempt.
        fg = CompanionAccessibilityService.foregroundApp
        a11yLive = CompanionAccessibilityService.bound
        val authorizedState = _state.value
        if (st.arm != DeviceArm.DISARMED && authorizedState.arm != st.arm) {
            noteAudit(command.action, target ?: fg, false, "disarmed")
            client(laneOrigin).replyDevice(DeviceLanePolicy.fail(command.commandId, "disarmed"))
            return
        }
        val code = DeviceLanePolicy.reject(
            arm = authorizedState.arm,
            a11yBound = a11yLive,
            action = command.action,
            foregroundApp = fg,
            ref = ref,
            lastRefs = lastRefs,
            targetPackage = target,
            extraProtected = authorizedState.protectedCustom.toSet(),
        )
        if (code != null) {
            noteAudit(command.action, target ?: fg, false, code)
            client(laneOrigin).replyDevice(DeviceLanePolicy.fail(command.commandId, code))
            return
        }
        if (!beginAuthorizedExec(authorizedState.arm, fg)) {
            noteAudit(command.action, target ?: fg, false, "disarmed")
            client(laneOrigin).replyDevice(DeviceLanePolicy.fail(command.commandId, "disarmed"))
            return
        }
        if (_state.value.arm != DeviceArm.DISARMED) bumpIdle()
        val result = withContext(Dispatchers.Default) {
            runCatching { execute(command) }.getOrElse { t ->
                DeviceLanePolicy.fail(command.commandId, "timeout", t.message ?: "command failed")
            }
        }
        noteAudit(command.action, target ?: fg, result.ok, result.errorCode)
        client(laneOrigin).replyDevice(result)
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

    private suspend fun execute(command: DeviceCommand): DeviceResult {
        val service = CompanionAccessibilityService.instance
        val args = command.argumentsJson
        return when (command.action) {
            "device.noop" -> DeviceLanePolicy.ok(command.commandId)
            "device.snapshot" -> {
                val (app, nodes) = service?.snapshot() ?: ("" to emptyList())
                lastNodes = CompactTree.clip(nodes)
                lastRefs = CompactTree.refsOf(lastNodes)
                val (w, h) = service?.displaySize() ?: (0 to 0)
                val safeArea = service?.safeArea() ?: ScreenSafeArea()
                DeviceLanePolicy.ok(
                    command.commandId,
                    CompactTree.json(lastNodes, app = app, width = w, height = h, safeArea = safeArea),
                )
            }
            "device.click" -> {
                val id = jsonField(args, "ref")
                val query = jsonField(args, "text")
                if (lastNodes.isEmpty() && (!id.isNullOrBlank() || !query.isNullOrBlank())) {
                    val (_, nodes) = service?.snapshot() ?: ("" to emptyList())
                    lastNodes = CompactTree.clip(nodes)
                    lastRefs = CompactTree.refsOf(lastNodes)
                }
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
                val key = jsonField(args, "key").orEmpty()
                val ok = service?.press(key) == true
                if (ok) DeviceLanePolicy.ok(command.commandId, """{"key":${jsonQuote(key)}}""")
                else DeviceLanePolicy.fail(command.commandId, "a11y_unavailable")
            }
            "device.swipe" -> {
                val spec = swipeSpec(args, service) ?: return DeviceLanePolicy.fail(command.commandId, "stale_ref")
                val ok = service?.swipe(spec) == true
                if (ok) DeviceLanePolicy.ok(command.commandId)
                else DeviceLanePolicy.fail(command.commandId, "a11y_unavailable")
            }
            "device.scroll" -> {
                val direction = jsonField(args, "direction").orEmpty()
                val id = jsonField(args, "ref")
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
                val ms = DeviceGestures.waitMs(jsonNumber(args, "ms")?.toLong() ?: 0L)
                delay(ms)
                DeviceLanePolicy.ok(command.commandId, """{"ms":$ms}""")
            }
            "device.arm" -> {
                arm()
                val armedState = _state.value
                if (armedState.arm == DeviceArm.DISARMED) {
                    DeviceLanePolicy.fail(command.commandId, "arm_failed", "the phone refused to arm")
                } else {
                    // Report which lanes this session actually has, so the agent does not plan a
                    // snapshot it cannot run. L0 works with or without accessibility; L1 needs it.
                    val a11y = CompanionAccessibilityService.bound
                    val lanes = if (a11y) "l0+l1" else "l0"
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
                val maxEdge = (jsonNumber(args, "max_edge")?.toInt() ?: DeviceGestures.SCREENSHOT_MAX_PX)
                    .coerceIn(64, DeviceGestures.SCREENSHOT_MAX_PX)
                val shot = service?.screenshotPng(maxEdge)
                    ?: return DeviceLanePolicy.fail(command.commandId, "timeout", "screenshot failed")
                val b64 = Base64.encodeToString(shot.first, Base64.NO_WRAP)
                DeviceLanePolicy.ok(
                    command.commandId,
                    """{"mime":"image/png","w":${shot.second},"h":${shot.third},"png_b64":"$b64"}""",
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
                val level = jsonNumber(args, "level")?.toInt()
                val step = jsonNumber(args, "step")?.toInt()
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
                val pos = jsonNumber(args, "position_ms")?.toLong()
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
                val limit = jsonNumber(args, "limit")?.toInt() ?: 20
                runCatching {
                    when (command.action) {
                        "device.sms.list" -> "messages" to TelephonyToolbox.smsList(
                            app,
                            limit = limit,
                            address = jsonField(args, "address"),
                            query = jsonField(args, "query"),
                            sinceMs = jsonNumber(args, "since_ms")?.toLong(),
                            box = jsonField(args, "box"),
                        )
                        "device.calls.log" -> "calls" to TelephonyToolbox.callLog(
                            app,
                            limit = limit,
                            type = jsonField(args, "type"),
                            sinceMs = jsonNumber(args, "since_ms")?.toLong(),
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
                val typed = IntentToolbox.Args { key -> jsonField(args, key) ?: jsonNumber(args, key)?.let { n ->
                    if (n == n.toLong().toFloat()) n.toLong().toString() else n.toString()
                } }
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
                            fromMs = jsonNumber(args, "from_ms")?.toLong(),
                            toMs = jsonNumber(args, "to_ms")?.toLong(),
                            limit = jsonNumber(args, "limit")?.toInt() ?: 20,
                        )
                        "device.apps.usage" -> "apps" to SystemToolbox.appUsage(
                            app,
                            sinceMs = jsonNumber(args, "since_ms")?.toLong(),
                            limit = jsonNumber(args, "limit")?.toInt() ?: 20,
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
                        waitMs = jsonNumber(args, "wait_ms")?.toLong() ?: 0L,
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
                val index = jsonNumber(args, "index")?.toInt()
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
                val ms = jsonNumber(args, "duration_ms")?.toLong()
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
                        "pass enabled=true|false and/or origin=… and/or profile=…",
                    )
                }
                // Setting the target first means setNotifStreamEnabled(…) later sees the
                // new target when it reconfigures the bus.
                if (originRaw != null || profileRaw != null) {
                    setNotifStreamTarget(originRaw, profileRaw, deferLaneRefresh = true)
                }
                if (hasEnabled) {
                    val parsed = enabledParsed ?: return DeviceLanePolicy.fail(
                        command.commandId,
                        "invalid_enabled",
                        "enabled must be one of true/false",
                    )
                    setNotifStreamEnabled(parsed, deferLaneRefresh = true)
                }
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

    private fun jsonField(raw: String, key: String): String? {
        val match = Regex("\"${Regex.escape(key)}\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"").find(raw)
        return match?.groupValues?.getOrNull(1)?.replace("\\\"", "\"")?.replace("\\\\", "\\")
    }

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

    private fun jsonNumber(raw: String, key: String): Float? {
        val match = Regex("\"${Regex.escape(key)}\"\\s*:\\s*(-?\\d+(?:\\.\\d+)?)").find(raw)
        return match?.groupValues?.getOrNull(1)?.toFloatOrNull()
    }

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
        HostClientPool.key(cred.origin) != HostClientPool.key(origin)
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
