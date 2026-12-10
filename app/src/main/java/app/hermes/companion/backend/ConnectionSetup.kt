package app.hermes.companion.backend

import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.companion.backend.*
import app.hermes.companion.design.*

/** The brand/runtime region and commit region own their space; only the form scrolls. */
@Composable
fun ConnectionSetup(state: BackendWorkspaceState, coordinator: BackendCoordinator, onExit: () -> Unit) {
    var signIn by remember(state.runtime) { mutableStateOf(false) }
    val compactHeader = androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp / androidx.compose.ui.platform.LocalDensity.current.fontScale < 540f
    val largeText = androidx.compose.ui.platform.LocalDensity.current.fontScale >= 1.3f
    Column(Modifier.fillMaxSize().background(CompanionColor.Void).statusBarsPadding().displayCutoutPadding()
        .navigationBarsPadding().imePadding().testTag("backend.setup")) {
        Column(Modifier.fillMaxWidth().background(CompanionColor.Void)
            .padding(horizontal = CompanionSpace.Page).padding(top = if (largeText) 12.dp else 24.dp, bottom = if (largeText) 8.dp else 12.dp)
            .testTag("backend.setup.header")) {
            Row(Modifier.heightIn(min = 48.dp).clickable(role = Role.Button, onClick = onExit)
                .semantics { contentDescription = "Back to connections" },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Sm)) {
                DeckMark(size = 28.dp, awake = true)
                Text("Hermes Deck", style = CompanionType.TitleSmall)
            }
            if (!compactHeader) {
                Spacer(Modifier.height(if (largeText) 12.dp else 20.dp))
                Text(setupHeadline(state.runtime), style = CompanionType.Display, modifier = Modifier.semantics { heading() })
                Spacer(Modifier.height(8.dp))
                Text("Chat, talk, and control agents from one deck.", style = CompanionType.Body, color = CompanionColor.TextDim)
                Spacer(Modifier.height(if (largeText) 12.dp else 16.dp))
                RuntimePicker(state.runtime, !state.connecting, coordinator::select)
                Spacer(Modifier.height(8.dp))
                RuntimeCapabilityStrip(state.runtime)
            }
        }
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(horizontal = CompanionSpace.Page).padding(top = 8.dp, bottom = if (largeText) 12.dp else 24.dp)
            .testTag("backend.setup.form"), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            // Compact screens scroll the title with the form; the picker follows it in the same order as the full header.
            if (compactHeader) {
                Text(setupHeadline(state.runtime), style = CompanionType.Display, modifier = Modifier.semantics { heading() })
                Text("Chat, talk, and control agents from one deck.", style = CompanionType.Body, color = CompanionColor.TextDim)
                RuntimePicker(state.runtime, !state.connecting, coordinator::select)
                RuntimeCapabilityStrip(state.runtime)
            }
            if (state.runtime != AgentRuntime.CODYNC) SetupField("Name (optional)", state.name,
                coordinator::name, "backend.name")
            SetupField(when (state.runtime) {
                AgentRuntime.HERMES -> "Hermes address"
                AgentRuntime.OPENCLAW -> "OpenClaw address"
                AgentRuntime.CODYNC -> "Codync pairing link"
            }, state.endpoint, coordinator::endpoint, "backend.endpoint", placeholder = when (state.runtime) {
                AgentRuntime.HERMES -> "https://hermes.local:9119"
                AgentRuntime.OPENCLAW -> "https://openclaw.local"
                AgentRuntime.CODYNC -> "Paste the link here"
            })
            when (state.runtime) {
                AgentRuntime.HERMES -> {
                    Text(app.hermes.companion.connect.ConnectHelperText, style = CompanionType.Meta,
                        modifier = Modifier.testTag("backend.setup.helper"))
                    ActionButton(if (signIn) "Hide password sign-in" else "Sign in with a password", { signIn = !signIn },
                        kind = ActionKind.TERTIARY, modifier = Modifier.testTag("backend.sign_in"))
                    if (signIn) {
                        SetupField("Username", state.username, coordinator::username, "backend.username")
                        SetupField("Password", state.password, coordinator::password, "backend.password", password = true)
                    }
                }
                AgentRuntime.OPENCLAW -> {
                    if (signIn) SetupField("Gateway password", state.password, coordinator::password, "backend.password", password = true)
                    else SetupField("Gateway token", state.token, coordinator::token, "backend.token", password = true)
                    ActionButton(if (signIn) "Use a gateway token" else "Use a gateway password", { signIn = !signIn }, kind = ActionKind.TERTIARY)
                    Text("If OpenClaw asks, approve Hermes Deck there. This phone is remembered securely for next time.", style = CompanionType.Meta,
                        modifier = Modifier.testTag("backend.setup.helper"))
                }
                AgentRuntime.CODYNC -> Text("Show a new pairing link on your computer and paste it here. Hermes Deck checks it's your computer and connects securely.", style = CompanionType.Meta,
                    modifier = Modifier.testTag("backend.setup.helper"))
            }
            state.error?.let { StatusStrip(it, modifier = Modifier.testTag("backend.error")) }
            if (state.connections.isNotEmpty()) {
                Text("Saved connections", style = CompanionType.Label, modifier = Modifier.semantics { heading() })
                SavedConnectionRows(state, coordinator)
            }
        }
        Column(Modifier.fillMaxWidth().background(CompanionColor.VoidElevated).testTag("backend.setup.actions")) {
            Hairline()
            Column(Modifier.padding(horizontal = CompanionSpace.Page, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                // Stays filled while connecting: a busy spinner, never a hollow box.
                ActionButton("Connect", coordinator::connect, kind = ActionKind.PRIMARY, busy = state.connecting,
                    busyLabel = "Connecting…", modifier = Modifier.fillMaxWidth().testTag("backend.connect"))
                ActionButton("Explore sample deck", coordinator::sample, kind = ActionKind.SECONDARY, enabled = !state.connecting,
                    modifier = Modifier.fillMaxWidth().testTag("backend.sample"))
            }
        }
    }
}

@Composable
private fun RuntimeCapabilityStrip(runtime: AgentRuntime) {
    val summary = when (runtime) {
        AgentRuntime.HERMES -> "Chat · Voice · Rooms · Device control"
        AgentRuntime.OPENCLAW -> "Chat · Approvals · Multi-agent"
        AgentRuntime.CODYNC -> "Chat · Paired computer link"
    }
    GroupSurface(padded = false) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = CompanionSpace.Lg, vertical = CompanionSpace.Sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Sm),
        ) {
            RuntimeMark(runtime, Modifier.size(18.dp))
            Text(summary, style = CompanionType.Caption, color = CompanionColor.TextDim, maxLines = 1, softWrap = false,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        }
    }
}

/** The label lives inside the field, so the form never repeats it above an identical placeholder. */
@Composable
private fun SetupField(label: String, value: String, onChange: (String) -> Unit, tag: String,
    placeholder: String? = null, password: Boolean = false) {
    Box(Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag(tag).semantics { contentDescription = label }) {
        HairlineField(value, onChange, label = label, placeholder = placeholder,
            visualTransformation = if (password) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None)
    }
}

@Composable
private fun RuntimePicker(selected: AgentRuntime, enabled: Boolean, onSelect: (AgentRuntime) -> Unit) {
    val runtimes = AgentRuntime.entries
    SegmentedControl(runtimes.map { it.label }, runtimes.indexOf(selected), { onSelect(runtimes[it]) },
        enabled = enabled, optionTags = runtimes.map { "backend.kind.${it.name}" })
}

@Composable
fun SavedConnectionRows(state: BackendWorkspaceState,coordinator: BackendCoordinator,
    onChangeConnection: (() -> Unit) -> Unit = { it() }) {
    var forget by remember { mutableStateOf<AgentConnection?>(null) }
    state.connections.forEach { connection ->
        GroupSurface(padded=false) {
            Row(Modifier.fillMaxWidth().heightIn(min=64.dp).clickable { onChangeConnection { coordinator.openConnection(connection) } }
                .padding(start=CompanionSpace.Lg,end=CompanionSpace.Xs,top=CompanionSpace.Sm,bottom=CompanionSpace.Sm),
                verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(CompanionSpace.Md)) {
                RuntimeMark(connection.runtime,Modifier.size(24.dp))
                Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(2.dp)) {
                    Text(connection.name,style=CompanionType.RowTitle,maxLines=1,softWrap=false,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    Text("${connection.runtime.label} · ${connection.endpoint.substringAfter("://")}",style=CompanionType.Caption,maxLines=1,softWrap=false,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                }
                IconButton(onClick={forget=connection},modifier=Modifier.size(48.dp).semantics { contentDescription="Forget ${connection.name}" }) { ControlIcon(ControlGlyph.CLOSE) }
            }
        }
    }
    forget?.let { connection -> AlertDialog(onDismissRequest={forget=null},containerColor=CompanionColor.VoidElevated,
        title={Text("Forget ${connection.name}?")},text={Text("Remove this connection’s saved credentials, cached messages and drafts from Hermes Deck.")},
        confirmButton={TextButton(onClick={onChangeConnection { coordinator.forget(connection) };forget=null}) {Text("Forget",color=CompanionColor.Danger)}},
        dismissButton={TextButton(onClick={forget=null}) {Text("Cancel")}}) }
}

private fun setupHeadline(runtime: AgentRuntime): String = when (runtime) {
    AgentRuntime.HERMES -> "Connect to Hermes"
    AgentRuntime.OPENCLAW -> "Connect to OpenClaw"
    AgentRuntime.CODYNC -> "Connect to Codync"
}
