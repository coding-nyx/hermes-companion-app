package app.hermes.companion.calls

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.runtime.staticCompositionLocalOf
import app.hermes.companion.CompanionApp
import app.hermes.companion.data.remote.DashboardException
import app.hermes.companion.domain.CallGuard
import app.hermes.companion.domain.CallRecord
import app.hermes.companion.domain.OriginPolicy
import app.hermes.companion.domain.QuietHours
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class CallAgentRow(val origin: String, val profile: String, val name: String, val on: Boolean, val pausedUntilMs: Long = 0L)
data class CallScheduleRow(val origin: String, val id: String, val on: Boolean, val name: String = scheduleTitle(id))

/** A job id made readable when the host gave no name: "daily-brief" becomes "Daily brief". */
fun scheduleTitle(id: String): String = id.replace(Regex("[-_]+"), " ").trim().replaceFirstChar { it.titlecase() }.ifBlank { id }
data class CallHostRow(val origin: String, val name: String, val agents: List<CallAgentRow>, val schedules: List<CallScheduleRow>, val hostOff: Boolean = false)
data class CallHistoryRow(val agent: String, val reason: String, val outcome: String, val atMs: Long)

enum class FullScreenAccess { ALLOWED, NEEDS_PERMISSION, NOT_NEEDED }

/** What Settings > Incoming calls shows. Plain data, so renders and tests drive the real page. */
data class IncomingCallsSettingsUi(
    val enabled: Boolean = false,
    val quiet: QuietHours = QuietHours(),
    val hosts: List<CallHostRow> = emptyList(),
    val fullScreen: FullScreenAccess = FullScreenAccess.NOT_NEEDED,
    val notificationsAllowed: Boolean = true,
    val history: List<CallHistoryRow> = emptyList(),
    val testBusy: Boolean = false,
    val testNotice: String? = null,
    val pushServer: String = "",
    val pushStatus: String = "",
    val canTest: Boolean = false,
)

/** Every switch here is the user's, on this phone. Nothing in the host or an invitation reaches these. */
interface CallsSettingsHost {
    val ui: StateFlow<IncomingCallsSettingsUi>
    fun opened() {}
    fun setEnabled(on: Boolean) {}
    fun setAgent(origin: String, profile: String, on: Boolean) {}
    fun setSchedule(origin: String, id: String, on: Boolean) {}
    fun setQuiet(quiet: QuietHours) {}
    fun sendTest() {}
    fun openFullScreenSettings() {}
    fun openNotificationSettings() {}
    fun setPushServer(url: String) {}
    fun clearHistory() {}

    object None : CallsSettingsHost { override val ui: StateFlow<IncomingCallsSettingsUi> = MutableStateFlow(IncomingCallsSettingsUi()) }
}

/** Where the Settings page finds its host. The default does nothing, so previews and tests need no app. */
val LocalCallsSettings = staticCompositionLocalOf<CallsSettingsHost> { CallsSettingsHost.None }

/** The real host: reads and writes [CallsStore], tells every paired host after each change, and sends the test call. */
class AppCallsSettings(
    private val store: CallsStore,
    private val calls: IncomingCalls,
    private val push: CallPush,
    /** Hosts this phone is paired with (canonical origins). */
    private val origins: () -> List<String>,
    private val hostName: (String) -> String,
    /** The conversation host the user is on now, and that host's agents (profile id to display name). */
    private val activeHost: () -> Pair<String?, Map<String, String>>,
    private val context: Context,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
) : CallsSettingsHost {
    constructor(app: CompanionApp, context: Context, scope: CoroutineScope) : this(
        app.callsStore, app.incomingCalls, app.callPush, { app.deviceCreds.loadAll().map { it.origin } }, { app.hostName(it) },
        { app.conversationState?.value?.let { s -> s.origin to s.profiles.associate { p -> p.id to p.displayName } } ?: (null to emptyMap()) },
        context, scope)
    private val _ui = MutableStateFlow(IncomingCallsSettingsUi())
    override val ui: StateFlow<IncomingCallsSettingsUi> = _ui
    private var testNotice: String? = null
    private var testBusy = false

    init {
        scope.launch { calls.history.collect { rebuild() } }
        scope.launch { push.state.collect { rebuild() } }
        rebuild()
    }

    override fun opened() {
        rebuild()
        scope.launch { calls.syncPolicy(origins()); rebuild() }
    }

    /** Synchronized: a late host sync and a switch tapped meanwhile must not write an older snapshot over a newer one. */
    @Synchronized private fun rebuild() {
        val policy = store.policy()
        val history = store.history()
        val now = clock()
        val (activeOrigin, activeAgents) = activeHost()
        val hosts = origins().map { origin ->
            val consent = policy.consentFor(origin)
            val view = store.hostView(origin)
            val known = (view?.knownAgents.orEmpty().associate { it.profile to it.agent }) +
                (if (activeOrigin?.let(OriginPolicy::canonicalize) == OriginPolicy.canonicalize(origin)) activeAgents else emptyMap())
            val names = (consent.agents + known.keys + (view?.pausedAgents?.keys.orEmpty())).sorted()
            CallHostRow(
                origin = origin, name = hostName(origin).ifBlank { origin },
                agents = names.map { profile ->
                    CallAgentRow(origin, profile, known[profile] ?: profile, profile in consent.agents,
                        CallGuard.pausedUntil(history, origin, profile, consent.pauseClearedAtMs[profile] ?: 0L).takeIf { it > now } ?: 0L)
                },
                schedules = (consent.schedules + view?.knownSchedules.orEmpty().map { it.id }).sorted().map { id ->
                    CallScheduleRow(origin, id, id in consent.schedules, view?.knownSchedules.orEmpty().firstOrNull { it.id == id }?.name?.takeIf { it.isNotBlank() } ?: scheduleTitle(id))
                },
                hostOff = view?.hostEnabled == false,
            )
        }
        val nm = context.getSystemService(NotificationManager::class.java)
        _ui.value = IncomingCallsSettingsUi(
            enabled = policy.enabled, quiet = policy.quiet, hosts = hosts,
            fullScreen = when {
                Build.VERSION.SDK_INT < 34 -> FullScreenAccess.NOT_NEEDED
                nm?.canUseFullScreenIntent() == true -> FullScreenAccess.ALLOWED
                else -> FullScreenAccess.NEEDS_PERMISSION
            },
            notificationsAllowed = nm?.areNotificationsEnabled() != false,
            history = history.take(20).map { CallHistoryRow(it.agent, it.reason, outcomeText(it), it.atMs) },
            testBusy = testBusy, testNotice = testNotice,
            pushServer = store.pushServer, pushStatus = push.statusText(),
            canTest = policy.enabled && hosts.isNotEmpty(),
        )
    }

    private fun outcomeText(record: CallRecord): String = when (record.outcome) {
        "answered" -> "Answered"
        "declined" -> "Declined"
        "missed", "expired" -> "Missed"
        "failed" -> "Couldn't connect"
        "blocked" -> when (record.detail) {
            "quiet_hours" -> "Held back: quiet hours"
            "dnd" -> "Held back: Do Not Disturb"
            "agent_not_allowed", "consent_off" -> "Held back: not allowed"
            "agent_paused" -> "Held back: paused"
            "local_cap", "cooldown" -> "Held back: too many calls"
            "busy" -> "Held back: you were busy"
            "notifications_off" -> "Held back: notifications are off"
            else -> "Held back"
        }
        else -> record.outcome.replaceFirstChar { it.titlecase() }
    }

    private fun changed() {
        rebuild()
        scope.launch { calls.syncPolicy(origins()); rebuild() }
    }

    override fun setEnabled(on: Boolean) {
        store.setEnabled(on)
        if (!on) calls.onCancelAll()
        changed()
    }

    override fun setAgent(origin: String, profile: String, on: Boolean) { store.setAgent(origin, profile, on, clock()); changed() }
    override fun setSchedule(origin: String, id: String, on: Boolean) { store.setSchedule(origin, id, on); changed() }
    override fun setQuiet(quiet: QuietHours) { store.setQuiet(quiet); changed() }

    override fun sendTest() {
        if (testBusy) return
        val origin = activeHost().first?.let { current -> origins().firstOrNull { OriginPolicy.canonicalize(it) == OriginPolicy.canonicalize(current) } }
            ?: origins().firstOrNull() ?: return
        testBusy = true; testNotice = null; rebuild()
        scope.launch {
            // The phone's own switch comes first: the host would refuse anyway, and the user should see why.
            calls.syncPolicy(listOf(origin))
            val result = calls.requestTest(origin)
            testBusy = false
            testNotice = result.fold({ "Your host is ringing this phone." }, { testFailure(it) })
            rebuild()
        }
    }

    private fun testFailure(error: Throwable): String = when ((error as? DashboardException)?.message) {
        "consent_off" -> "Turn on incoming calls first."
        "calls_disabled" -> "Calls are switched off on this host."
        "device_unreachable" -> "Your host can't reach this phone right now. Open Hermes Deck and try again."
        "rate_limited" -> "Wait a moment before another test call."
        "dnd" -> "Do Not Disturb is on, so the call was held back."
        "busy" -> "A call is already ringing."
        else -> "The host couldn't ring this phone. Check the connection and try again."
    }

    override fun openFullScreenSettings() {
        val intent = if (Build.VERSION.SDK_INT >= 34) Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:${context.packageName}"))
        else Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    override fun openNotificationSettings() {
        runCatching {
            context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    override fun setPushServer(url: String) { push.setServer(url); rebuild() }

    override fun clearHistory() { store.clearHistory(); calls.refreshHistory(); rebuild() }
}
