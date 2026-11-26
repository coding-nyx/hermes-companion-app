package app.hermes.hands

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.hermes.companion.design.ActionButton
import app.hermes.companion.design.ActionKind
import app.hermes.companion.design.CompanionColor
import app.hermes.companion.design.CompanionSpace
import app.hermes.companion.design.CompanionType
import app.hermes.companion.design.GroupSurface
import app.hermes.companion.design.GroupedSection
import app.hermes.companion.design.PageToolbar
import app.hermes.companion.design.PreferenceToggle
import app.hermes.companion.design.SheetHeading
import app.hermes.companion.design.StatusStrip
import app.hermes.hands.ui.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class NotificationChoices(
    val enabled: Boolean,
    val clientId: String?,
    val packages: Set<String>,
    val content: String,
    val retentionMinutes: Int,
    val includeCalls: Boolean,
)

/** Authority changes are rendered only after existing agent work has been revoked/drained. */
class NotificationSettingsActivity : ComponentActivity() {
    private val runtime get() = (application as HandsApplication).runtime
    private var approvalId: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.setHideOverlayWindows(true)
        enableEdgeToEdge()
        approvalId = savedInstanceState?.getString("local_approval_id")

        setContent {
            val current by runtime.localAuthorization.collectAsStateWithLifecycle()
            val notificationState by runtime.notifications.state.collectAsStateWithLifecycle()
            var preparing by remember { mutableStateOf(approvalId == null) }
            var failure by remember { mutableStateOf<String?>(null) }
            val revision by runtime.tokens.revision.collectAsStateWithLifecycle()
            val clients = remember(revision) { runtime.tokens.clients() }

            LaunchedEffect(Unit) {
                if (approvalId == null) {
                    var owned: String? = null
                    try {
                        approvalId = withContext(Dispatchers.IO) {
                            runtime.beginLocalAuthorization().also { owned = it }
                        }
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        owned?.let(runtime::endLocalAuthorization)
                        throw cancelled
                    } catch (error: Exception) {
                        owned?.let(runtime::endLocalAuthorization)
                        failure = error.message ?: "Could not prepare approval."
                    } finally {
                        preparing = false
                    }
                }
            }

            LaunchedEffect(current, preparing) {
                if (!preparing && approvalId != null && runtime.localAuthorization.value != approvalId && !isFinishing) {
                    finish()
                }
            }

            HandsTheme {
                if (preparing || approvalId == null) {
                    Column(
                        Modifier
                            .fillMaxSize()
                            .background(CompanionColor.Void)
                            .safeDrawingPadding(),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        PageToolbar("Notification sharing", "Local approval")
                        Column(Modifier.padding(horizontal = CompanionSpace.Page), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            Text(failure ?: "Stopping control before approval…", style = CompanionType.Body)
                            ActionButton("Cancel", { finish() })
                        }
                    }
                } else {
                    val accessGranted = MobilePermissions.states(this).firstOrNull { it.id == "notifications" }?.granted == true
                    NotificationConsentScreen(
                        initial = notificationState,
                        clients = clients,
                        accessGranted = accessGranted,
                        onSave = { choice ->
                            runCatching {
                                runtime.configureNotifications(
                                    choice.enabled,
                                    choice.clientId,
                                    choice.packages,
                                    choice.content,
                                    choice.retentionMinutes,
                                    choice.includeCalls,
                                    checkNotNull(approvalId),
                                )
                                finish()
                            }.onFailure {
                                failure = it.message ?: "Could not save notification sharing."
                            }
                        },
                        onClose = { finish() },
                        failure = failure,
                    )
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        approvalId?.let { outState.putString("local_approval_id", it) }
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) approvalId?.let(runtime::endLocalAuthorization)
        super.onDestroy()
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
fun NotificationConsentScreen(
    initial: HandsNotificationState,
    clients: List<ClientTokens.Client>,
    accessGranted: Boolean,
    onSave: (NotificationChoices) -> Unit,
    onClose: () -> Unit,
    failure: String? = null,
) {
    HandsTheme {
        NotificationConsentContent(
            initial = initial,
            clients = clients,
            accessGranted = accessGranted,
            onSave = onSave,
            onClose = onClose,
            failure = failure,
        )
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun NotificationConsentContent(
    initial: HandsNotificationState,
    clients: List<ClientTokens.Client>,
    accessGranted: Boolean,
    onSave: (NotificationChoices) -> Unit,
    onClose: () -> Unit,
    failure: String? = null,
) {
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(initial.enabled) }
    val defaultRecipient = initial.clientId?.takeIf { id -> clients.any { it.id == id } }
        ?: clients.firstOrNull()?.id
    var recipient by remember { mutableStateOf(defaultRecipient) }
    var packages by remember { mutableStateOf(initial.packages.ifEmpty { setOf("*") }) }
    var specificApps by remember { mutableStateOf(initial.packages.filter { it != "*" }.toSet()) }
    var content by remember { mutableStateOf(if (initial.content.isBlank()) "full" else initial.content) }
    var retention by remember { mutableIntStateOf(initial.retentionMinutes) }
    var calls by remember { mutableStateOf(initial.includeCalls) }
    var choosingApps by remember { mutableStateOf(false) }

    val hasValidRecipient = clients.any { it.id == recipient }
    val canSave = !enabled || (accessGranted && packages.isNotEmpty() && hasValidRecipient)

    Column(
        Modifier
            .fillMaxSize()
            .background(CompanionColor.Void)
            .safeDrawingPadding()
            .testTag("hands.notifications.consent"),
    ) {
        val closeApps = {
            packages = specificApps
            choosingApps = false
        }
        SheetHeading(
            title = if (choosingApps) "Choose apps" else "Notification sharing",
            onClose = if (choosingApps) closeApps else onClose,
            modifier = Modifier.padding(start = CompanionSpace.Page, end = 4.dp, top = 4.dp),
        )
        Column(
            Modifier
                .weight(1f)
                .clipToBounds()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = CompanionSpace.Page, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {

            if (choosingApps) {
                HandsNotificationAppPicker(
                    selected = specificApps,
                    onSelect = { pkg, selected ->
                        specificApps = if (selected) specificApps + pkg else specificApps - pkg
                        packages = specificApps
                    },
                    onDone = {
                        packages = specificApps
                        choosingApps = false
                    },
                )
            } else {
                Text(
                    text = "Choose exactly who receives notifications and what they may read. Agents cannot expand this approval.",
                    style = CompanionType.Secondary,
                )

                // Shortcut when notification access is not granted in Android settings
                if (!accessGranted) {
                    StatusStrip(
                        "Allow notification access in Android settings before notifications can be shared.",
                        tone = CompanionColor.Warn,
                        actionLabel = "Open settings",
                        onAction = {
                            runCatching {
                                context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            }
                        },
                    )
                }

                GroupSurface {
                    PreferenceToggle(
                        title = "Share notifications",
                        on = enabled,
                        onToggle = { enabled = !enabled },
                        summary = "Stream incoming notifications to the chosen agent.",
                        modifier = Modifier.testTag("hands.notifications.enabled"),
                    )
                }

                GroupedSection("Recipient") {
                    if (clients.isEmpty()) {
                        Text(
                            text = "No approved client. Connect an app or agent from the Clients tab first.",
                            style = CompanionType.Secondary,
                            modifier = Modifier.padding(vertical = 4.dp),
                        )
                    } else {
                        clients.forEach { client ->
                            ChoiceRow(
                                title = client.label,
                                selected = recipient == client.id,
                                onClick = { recipient = client.id },
                                modifier = Modifier.testTag("hands.notifications.client.${client.id}"),
                            )
                        }
                    }
                }

                val isAllApps = "*" in packages
                GroupedSection("Scope") {
                    ChoiceRow(
                        title = "All notifications",
                        detail = "Every app except protected and suppressed apps",
                        selected = isAllApps,
                        onClick = { packages = setOf("*") },
                        modifier = Modifier.testTag("hands.notifications.scope.all"),
                    )

                    ChoiceRow(
                        title = "Specific apps only",
                        detail = if (isAllApps) {
                            if (specificApps.isEmpty()) "Tap to choose apps" else "${specificApps.size} apps chosen"
                        } else {
                            if (packages.isEmpty()) "Choose at least 1 app" else "${packages.size} selected"
                        },
                        selected = !isAllApps,
                        onClick = {
                            if (isAllApps) {
                                packages = specificApps
                            }
                            choosingApps = true
                        },
                        modifier = Modifier.testTag("hands.notifications.apps"),
                    )
                }

                GroupedSection("Allowed content") {
                    listOf(
                        "metadata" to "App and event only",
                        "title" to "Include title",
                        "full" to "Include title and message",
                    ).forEach { (mode, label) ->
                        ChoiceRow(
                            title = label,
                            selected = content == mode,
                            onClick = { content = mode },
                            modifier = Modifier.testTag("hands.notifications.content.$mode"),
                        )
                    }
                    HorizontalDivider(color = CompanionColor.Line)
                    PreferenceToggle(
                        title = "Call notifications",
                        on = calls,
                        onToggle = { calls = !calls },
                        summary = "Call alerts only; not call audio or complete call state.",
                    )
                }

                GroupedSection("Keep for") {
                    listOf(2, 15, 60).forEach { minutes ->
                        ChoiceRow(
                            title = "$minutes minutes",
                            selected = retention == minutes,
                            onClick = { retention = minutes },
                        )
                    }
                }

                Text(
                    text = "The inbox is passive and bounded. No agent wakes or chat injection happens automatically. Hands and Companion service events and Telegram clients are excluded. Changing approval discards queued events.",
                    style = CompanionType.Caption,
                )

                failure?.let {
                    StatusStrip(it, tone = CompanionColor.Danger)
                }

                // Explanatory guidance if Save is disabled while sharing is toggled ON
                if (enabled && !canSave) {
                    InsetWell {
                        Text(
                            text = "To start sharing",
                            style = CompanionType.BodyEmphasis,
                        )
                        if (!accessGranted) {
                            Text("• Allow notification access above", style = CompanionType.Secondary.copy(color = CompanionColor.Text))
                        }
                        if (clients.isEmpty()) {
                            Text("• Connect an agent on the Clients tab", style = CompanionType.Secondary.copy(color = CompanionColor.Text))
                        } else if (!hasValidRecipient) {
                            Text("• Choose a recipient above", style = CompanionType.Secondary.copy(color = CompanionColor.Text))
                        }
                        if (packages.isEmpty()) {
                            Text("• Choose at least 1 app, or All notifications", style = CompanionType.Secondary.copy(color = CompanionColor.Text))
                        }
                    }
                }

                // Action Buttons
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    ActionButton(
                        label = "Save sharing",
                        onClick = { onSave(NotificationChoices(enabled, recipient, packages, content, retention, calls)) },
                        modifier = Modifier.testTag("hands.notifications.save"),
                        kind = ActionKind.PRIMARY,
                        enabled = canSave,
                    )
                    ActionButton(
                        label = "Cancel",
                        onClick = onClose,
                    )
                }
            }
        }
    }
}
