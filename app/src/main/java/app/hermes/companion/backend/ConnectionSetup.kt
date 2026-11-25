package app.hermes.companion.backend

import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
    Column(Modifier.fillMaxSize().background(CompanionColor.Void).statusBarsPadding()
        .navigationBarsPadding().imePadding().testTag("backend.setup")) {
        Column(Modifier.fillMaxWidth().background(CompanionColor.Void)
            .padding(horizontal = CompanionSpace.Page).padding(top = if (largeText) 12.dp else 24.dp, bottom = if (largeText) 8.dp else 12.dp)
            .testTag("backend.setup.header")) {
            Row(Modifier.heightIn(min = 48.dp).clickable(role = Role.Button, onClick = onExit)
                .semantics { contentDescription = "Back to connections" },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                RobotMark(size = 26.dp, awake = false)
                Text("Companion", style = CompanionType.TitleSmall)
            }
            if (!compactHeader) {
                Spacer(Modifier.height(if (largeText) 12.dp else 24.dp))
                Text(setupHeadline(state.runtime), style = CompanionType.Display, modifier = Modifier.semantics { heading() })
                Spacer(Modifier.height(8.dp))
                Text("Chat with your agents from this phone.", style = CompanionType.Body, color = CompanionColor.TextDim)
                Spacer(Modifier.height(if (largeText) 12.dp else 20.dp))
            } else Spacer(Modifier.height(12.dp))
            RuntimePicker(state.runtime, !state.connecting, coordinator::select)
        }
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(horizontal = CompanionSpace.Page).padding(top = 8.dp, bottom = if (largeText) 12.dp else 24.dp)
            .testTag("backend.setup.form"), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (compactHeader) {
                Text(setupHeadline(state.runtime), style = CompanionType.Display, modifier = Modifier.semantics { heading() })
                Text("Chat with your agents from this phone.", style = CompanionType.Body, color = CompanionColor.TextDim)
            }
            if (state.runtime != AgentRuntime.CODYNC) SetupField("Connection name (optional)", state.name,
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
                    TextButton(onClick = { signIn = !signIn }, contentPadding = PaddingValues(0.dp),
                        modifier = Modifier.heightIn(min = 48.dp).testTag("backend.sign_in")) {
                        Text(if (signIn) "Hide password sign-in" else "Sign in with a password",
                            style = CompanionType.Body.copy(textDecoration = androidx.compose.ui.text.style.TextDecoration.Underline))
                    }
                    if (signIn) {
                        SetupField("Username", state.username, coordinator::username, "backend.username")
                        SetupField("Password", state.password, coordinator::password, "backend.password", password = true)
                    }
                }
                AgentRuntime.OPENCLAW -> {
                    if (signIn) SetupField("Gateway password", state.password, coordinator::password, "backend.password", password = true)
                    else SetupField("Gateway token", state.token, coordinator::token, "backend.token", password = true)
                    TextButton(onClick = { signIn = !signIn }, contentPadding = PaddingValues(0.dp), modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(if (signIn) "Use a gateway token" else "Use a gateway password", style = CompanionType.Body)
                    }
                    Text("If OpenClaw asks, approve Companion there. This phone is remembered securely for next time.", style = CompanionType.Meta,
                        modifier = Modifier.testTag("backend.setup.helper"))
                }
                AgentRuntime.CODYNC -> Text("Show a new pairing link on your computer and paste it here. Companion checks it's your computer and connects securely.", style = CompanionType.Meta,
                    modifier = Modifier.testTag("backend.setup.helper"))
            }
            state.error?.let { StatusStrip(it, modifier = Modifier.testTag("backend.error")) }
            if (state.connections.isNotEmpty()) {
                Text("Saved connections", style = CompanionType.Label)
                SavedConnectionRows(state, coordinator)
            }
        }
        Column(Modifier.fillMaxWidth().background(CompanionColor.Void).testTag("backend.setup.actions")) {
            Hairline()
            Column(Modifier.padding(horizontal = CompanionSpace.Page, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ActionButton(if (state.connecting) "Connecting…" else "Connect", coordinator::connect,
                    kind = ActionKind.PRIMARY, enabled = !state.connecting, modifier = Modifier.fillMaxWidth().testTag("backend.connect"))
                OutlinedButton(onClick = coordinator::sample, enabled = !state.connecting,
                    shape = LocalCompanionTokens.current.shapes.shape(LocalCompanionTokens.current.shapes.small),
                    colors = ButtonDefaults.outlinedButtonColors(containerColor = CompanionColor.VoidElevated, contentColor = CompanionColor.Text),
                    border = androidx.compose.foundation.BorderStroke(1.dp, CompanionColor.Line),
                    contentPadding = PaddingValues(12.dp), modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("backend.sample")) {
                    Text("Try the sample workspace", style = CompanionType.Button)
                }
            }
        }
    }
}

@Composable
private fun SetupField(label: String, value: String, onChange: (String) -> Unit, tag: String,
    placeholder: String? = null, password: Boolean = false) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, style = CompanionType.Meta, color = CompanionColor.Text)
        Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(tag).semantics { contentDescription = label }) {
            HairlineField(value, onChange, placeholder = placeholder, placeholderTextStyle = if (placeholder == "https://") CompanionType.Mono else null,
                visualTransformation = if (password) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None)
        }
    }
}

@Composable
private fun RuntimePicker(selected: AgentRuntime, enabled: Boolean, onSelect: (AgentRuntime) -> Unit) {
    val stacked = androidx.compose.ui.platform.LocalDensity.current.fontScale >= 1.3f
    val shape = LocalCompanionTokens.current.shapes.shape(10.dp)
    val group = Modifier.fillMaxWidth().clip(shape).border(1.dp, CompanionColor.Line, shape)
    if (stacked) Column(group) {
        AgentRuntime.entries.forEachIndexed { index, runtime ->
            if (index > 0) Hairline()
            RuntimeSegment(runtime, runtime == selected, enabled, { onSelect(runtime) }, Modifier.fillMaxWidth())
        }
    } else Row(group) {
        AgentRuntime.entries.forEachIndexed { index, runtime ->
            if (index > 0) Box(Modifier.width(1.dp).height(48.dp).background(CompanionColor.Line))
            RuntimeSegment(runtime, runtime == selected, enabled, { onSelect(runtime) }, Modifier.weight(1f))
        }
    }
}

@Composable
private fun RuntimeSegment(runtime: AgentRuntime, selected: Boolean, enabled: Boolean, onClick: () -> Unit, modifier: Modifier) {
    Row(modifier.heightIn(min = 48.dp).background(if (selected) CompanionColor.VoidSurface else CompanionColor.VoidElevated)
        .clickable(enabled = enabled, role = Role.RadioButton, onClick = onClick)
        .semantics { this.selected = selected }.testTag("backend.kind.${runtime.name}")
        .padding(horizontal = 12.dp, vertical = if (androidx.compose.ui.platform.LocalDensity.current.fontScale >= 1.3f) 8.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        RadioButton(selected = selected, onClick = null, modifier = Modifier.size(16.dp),
            colors = RadioButtonDefaults.colors(selectedColor = CompanionColor.Accent, unselectedColor = CompanionColor.TextMute))
        Text(runtime.label, style = CompanionType.Label, color = if (selected) CompanionColor.Text else CompanionColor.TextDim)
    }
}

@Composable
fun SavedConnectionRows(state: BackendWorkspaceState,coordinator: BackendCoordinator,
    onChangeConnection: (() -> Unit) -> Unit = { it() }) {
    var forget by remember { mutableStateOf<AgentConnection?>(null) }
    state.connections.forEach { connection ->
        GroupSurface(padded=false) {
            Row(Modifier.fillMaxWidth().heightIn(min=64.dp).clickable { onChangeConnection { coordinator.openConnection(connection) } }.padding(start=12.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                RuntimeMark(connection.runtime,Modifier.size(24.dp))
                Column(Modifier.weight(1f)) {
                    Text(connection.name,style=CompanionType.RowTitle)
                    Text("${connection.runtime.label} · ${connection.endpoint.substringAfter("://")}",style=CompanionType.Caption,maxLines=2,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                }
                IconButton(onClick={forget=connection},modifier=Modifier.size(48.dp).semantics { contentDescription="Forget ${connection.name}" }) { ControlIcon(ControlGlyph.CLOSE) }
            }
        }
    }
    forget?.let { connection -> AlertDialog(onDismissRequest={forget=null},containerColor=CompanionColor.VoidElevated,
        title={Text("Forget ${connection.name}?")},text={Text("Remove this connection’s saved credentials, cached messages and drafts from this app.")},
        confirmButton={TextButton(onClick={onChangeConnection { coordinator.forget(connection) };forget=null}) {Text("Forget",color=CompanionColor.Danger)}},
        dismissButton={TextButton(onClick={forget=null}) {Text("Cancel")}}) }
}

private fun setupHeadline(runtime: AgentRuntime): String = when (runtime) {
    AgentRuntime.HERMES -> "Connect to your Hermes"
    AgentRuntime.OPENCLAW -> "Connect to OpenClaw"
    AgentRuntime.CODYNC -> "Connect to Codync"
}
