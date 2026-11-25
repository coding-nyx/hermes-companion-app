package app.hermes.companion.connect

import app.hermes.companion.design.*

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.companion.design.RobotMark
import app.hermes.companion.design.ActionButton
import app.hermes.companion.design.ActionKind
import app.hermes.companion.design.CompanionColor
import app.hermes.companion.design.CompanionSpace
import app.hermes.companion.design.CompanionType
import app.hermes.companion.design.FetchPane
import app.hermes.companion.design.Hairline
import app.hermes.companion.design.HairlineField
import androidx.compose.ui.platform.LocalClipboardManager
import app.hermes.companion.domain.ConnectErrors
import app.hermes.companion.domain.GatewayBook
import app.hermes.companion.domain.OriginPolicy
import app.hermes.companion.domain.WakePolicy
import app.hermes.companion.model.GatewayChoice

/** One sentence that says what the address is and where to find it. */
const val ConnectHelperText = "The address of your Hermes dashboard, like https://hermes.local:9119. You can find it on the computer that runs Hermes."

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun ConnectScreen(
    origin: String,
    loading: Boolean,
    error: String?,
    onOriginChange: (String) -> Unit,
    onConnect: () -> Unit,
    onPairLink: ((String, String, String) -> Unit)? = null,
    authRequired: Boolean = false,
    username: String = "",
    password: String = "",
    onUsernameChange: (String) -> Unit = {},
    onPasswordChange: (String) -> Unit = {},
    gateways: List<GatewayChoice> = emptyList(),
    onSelectGateway: (GatewayChoice) -> Unit = {},
    onForgetGateway: (GatewayChoice) -> Unit = {},
    onBackendConnections: () -> Unit = {},
    modifier: Modifier = Modifier,
    onExploreSample: () -> Unit = onBackendConnections,
) {
    val clipboard = LocalClipboardManager.current
    var showSignIn by remember(authRequired) { mutableStateOf(authRequired) }
    val compactHeader = androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp / androidx.compose.ui.platform.LocalDensity.current.fontScale < 540f
    val largeText = androidx.compose.ui.platform.LocalDensity.current.fontScale >= 1.3f
    val handleOriginInput: (String) -> Unit = { input ->
        val pairLink = WakePolicy.parsePairDeepLink(input)
        if (pairLink != null) {
            onOriginChange(pairLink.origin)
            onPairLink?.invoke(pairLink.origin, pairLink.code, pairLink.profile)
        } else {
            onOriginChange(input)
        }
    }

    Column(
        modifier = modifier.fillMaxSize().background(CompanionColor.Void)
            .statusBarsPadding().displayCutoutPadding().navigationBarsPadding().imePadding(),
    ) {
        if (loading) {
            Column(Modifier.fillMaxSize().testTag("connect.loading"),
                verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                RobotMark(size = 48.dp, awake = true)
                Spacer(Modifier.height(CompanionSpace.Lg))
                Text("Companion", style = CompanionType.Title)
                FetchPane(label = "Connecting to your Hermes…", hint = origin.substringAfter("://").ifBlank { origin }, scanning = true)
            }
        } else {
            Column(Modifier.fillMaxWidth().background(CompanionColor.Void)
                .padding(horizontal = CompanionSpace.Page).padding(top = if (largeText) 12.dp else 24.dp, bottom = if (largeText) 8.dp else 12.dp)
                .testTag("connect.header")) {
                Row(Modifier.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    RobotMark(size = 26.dp, awake = false)
                    Text("Companion", style = CompanionType.TitleSmall)
                }
                if (!compactHeader) {
                    Spacer(Modifier.height(if (largeText) 12.dp else 24.dp))
                    Text("Connect to your Hermes", style = CompanionType.Display, modifier = Modifier.semantics { heading() })
                    Spacer(Modifier.height(8.dp))
                    Text("Chat with your agents from this phone.", style = CompanionType.Body, color = CompanionColor.TextDim)
                    Spacer(Modifier.height(if (largeText) 12.dp else 20.dp))
                } else Spacer(Modifier.height(12.dp))
                HostRuntimePicker(onBackendConnections)
            }
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(horizontal = CompanionSpace.Page).padding(top = 8.dp, bottom = if (largeText) 12.dp else 24.dp)
                .testTag("connect.form"), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                if (compactHeader) {
                    Text("Connect to your Hermes", style = CompanionType.Display, modifier = Modifier.semantics { heading() })
                    Text("Chat with your agents from this phone.", style = CompanionType.Body, color = CompanionColor.TextDim)
                }
                if (gateways.isNotEmpty()) GatewayRail(origin, gateways, onSelectGateway, onForgetGateway)
                ConnectField(label = "Hermes address", value = origin, onValueChange = handleOriginInput,
                    placeholder = "https://hermes.local:9119", onDone = onConnect, modifier = Modifier.testTag("connect.origin"))
                Text(ConnectHelperText, style = CompanionType.Meta, modifier = Modifier.testTag("connect.helper"))
                if (origin.isNotBlank()) OriginPolicy.hint(origin)?.let { raw ->
                    val hint = if (raw == OriginPolicy.CLEARTEXT_DENIED) ConnectErrors.describe(raw).summary else raw
                    Text(hint, style = CompanionType.Caption, color = CompanionColor.Warn,
                        modifier = Modifier.testTag("connect.loopback"))
                }
                TextButton(onClick = { showSignIn = !showSignIn }, contentPadding = PaddingValues(0.dp),
                    modifier = Modifier.heightIn(min = 48.dp).testTag("connect.sign_in")) {
                    Text(if (showSignIn) "Hide password sign-in" else "Sign in with a password",
                        style = CompanionType.Body.copy(textDecoration = androidx.compose.ui.text.style.TextDecoration.Underline))
                }
                if (showSignIn) {
                    ConnectField(value = username, onValueChange = onUsernameChange, label = "Username",
                        keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Next,
                        modifier = Modifier.testTag("connect.username"))
                    ConnectField(value = password, onValueChange = onPasswordChange, label = "Password",
                        keyboardType = KeyboardType.Password, visualTransformation = PasswordVisualTransformation(),
                        onDone = onConnect, modifier = Modifier.testTag("connect.password"))
                }
                ActionText("Paste a pairing link instead", style = CompanionType.Meta,
                    modifier = Modifier.testTag("connect.paste_link").heightIn(min = 48.dp).clickable {
                        val clip = clipboard.getText()?.text?.trim().orEmpty()
                        val pairLink = WakePolicy.parsePairDeepLink(clip)
                        if (pairLink != null) {
                            onOriginChange(pairLink.origin)
                            onPairLink?.invoke(pairLink.origin, pairLink.code, pairLink.profile)
                        } else if (clip.startsWith("http://") || clip.startsWith("https://")) onOriginChange(clip)
                    })
                if (!error.isNullOrBlank()) {
                    val friendly = ConnectErrors.describe(error)
                    Column(Modifier.fillMaxWidth().testTag("connect.error"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(friendly.summary, style = CompanionType.Body, color = CompanionColor.Danger)
                        friendly.detail?.let { Text("Details: $it", style = CompanionType.Meta) }
                    }
                }
            }
            Column(Modifier.fillMaxWidth().background(CompanionColor.Void).testTag("connect.actions")) {
                Hairline()
                Column(Modifier.padding(horizontal = CompanionSpace.Page, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    // Always tappable: an empty address explains itself instead of a silently disabled button.
                    ActionButton("Connect", onConnect,
                        kind = ActionKind.PRIMARY,
                        modifier = Modifier.fillMaxWidth().testTag("connect.go"))
                    OutlinedButton(onClick = onExploreSample,
                        shape = LocalCompanionTokens.current.shapes.shape(LocalCompanionTokens.current.shapes.small),
                        colors = ButtonDefaults.outlinedButtonColors(containerColor = CompanionColor.VoidElevated, contentColor = CompanionColor.Text),
                        border = androidx.compose.foundation.BorderStroke(1.dp, CompanionColor.Line),
                        contentPadding = PaddingValues(12.dp), modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("connect.sample")) {
                        Text("Try the sample workspace", style = CompanionType.Button)
                    }
                }
            }
        }
    }
}

@Composable
private fun ConnectField(
    label: String, value: String, onValueChange: (String) -> Unit, modifier: Modifier = Modifier,
    placeholder: String? = null, keyboardType: KeyboardType = KeyboardType.Uri,
    imeAction: ImeAction = ImeAction.Done,
    visualTransformation: androidx.compose.ui.text.input.VisualTransformation = androidx.compose.ui.text.input.VisualTransformation.None,
    onDone: () -> Unit = {},
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, style = CompanionType.Meta, color = CompanionColor.Text)
        Box(modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            HairlineField(value = value, onValueChange = onValueChange, placeholder = placeholder,
                placeholderTextStyle = null,
                keyboardType = keyboardType, imeAction = imeAction, visualTransformation = visualTransformation,
                onDone = onDone, modifier = Modifier.fillMaxWidth().semantics { contentDescription = label })
        }
    }
}

@Composable
private fun HostRuntimePicker(onOtherRuntime: () -> Unit) {
    val stacked = LocalDensity.current.fontScale >= 1.3f
    val shape = LocalCompanionTokens.current.shapes.shape(10.dp)
    val group = Modifier.fillMaxWidth().clip(shape).border(1.dp, CompanionColor.Line, shape)
    if (stacked) Column(group) {
        listOf("Hermes", "OpenClaw", "Codync").forEachIndexed { index, name ->
            if (index > 0) Hairline()
            HostRuntimeSegment(name, index == 0, if (index == 0) ({}) else onOtherRuntime, Modifier.fillMaxWidth())
        }
    } else Row(group) {
        listOf("Hermes", "OpenClaw", "Codync").forEachIndexed { index, name ->
            if (index > 0) Box(Modifier.width(1.dp).height(48.dp).background(CompanionColor.Line))
            HostRuntimeSegment(name, index == 0, if (index == 0) ({}) else onOtherRuntime, Modifier.weight(1f))
        }
    }
}

@Composable
private fun HostRuntimeSegment(name: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier) {
    Row(modifier.heightIn(min = 48.dp).background(if (selected) CompanionColor.VoidSurface else CompanionColor.VoidElevated)
        .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
        .then(if (name == "OpenClaw") Modifier.testTag("connect.backends") else Modifier.testTag("connect.runtime.$name"))
        .padding(horizontal = 8.dp, vertical = if (LocalDensity.current.fontScale >= 1.3f) 8.dp else 10.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        RadioButton(selected = selected, onClick = null, modifier = Modifier.size(16.dp),
            colors = RadioButtonDefaults.colors(selectedColor = CompanionColor.Accent, unselectedColor = CompanionColor.TextMute))
        Text(name, style = CompanionType.Label, color = if (selected) CompanionColor.Text else CompanionColor.TextDim, maxLines = 1, softWrap = false)
    }
}

@Composable
private fun GatewayRail(
    origin: String,
    gateways: List<GatewayChoice>,
    onSelect: (GatewayChoice) -> Unit,
    onForget: (GatewayChoice) -> Unit,
) {
    var pending by remember { mutableStateOf<GatewayChoice?>(null) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("connect.gateways"),
    ) {
        Text(
            text = "Saved connections",
            style = CompanionType.Title,
            modifier = Modifier.padding(bottom = 12.dp),
        )
        pending?.let { target ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = CompanionSpace.Sm)
                    .testTag("connect.forget"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Md),
            ) {
                Text(
                    text = "Forget ${target.name}?",
                    style = CompanionType.Caption.copy(color = CompanionColor.Warn),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                ActionText(
                    text = "Forget",
                    style = CompanionType.Caption.copy(color = CompanionColor.Danger),
                    modifier = Modifier
                        .testTag("connect.forget.confirm")
                        .heightIn(min = 48.dp).clickable {
                            onForget(target)
                            pending = null
                        },
                )
                ActionText(
                    text = "Cancel",
                    style = CompanionType.Caption.copy(color = CompanionColor.TextMute),
                    modifier = Modifier
                        .testTag("connect.forget.cancel")
                        .heightIn(min = 48.dp).clickable { pending = null },
                )
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Sm),
        ) {
            gateways.forEach { gw ->
                GatewayChip(
                    choice = gw,
                    selected = origin.isNotBlank() && GatewayBook.key(origin) == GatewayBook.key(gw.origin),
                    onSelect = { onSelect(gw) },
                    onForget = { if (gw.forgettable) pending = gw },
                )
            }
        }
    }
}

@Composable
private fun GatewayChip(
    choice: GatewayChoice,
    selected: Boolean,
    onSelect: () -> Unit,
    onForget: () -> Unit,
) {
    val border = if (selected) CompanionColor.Text else CompanionColor.LineStrong
    val healthColor = when (choice.health) {
        "up" -> CompanionColor.Success
        "down" -> CompanionColor.Warn
        else -> CompanionColor.TextMute
    }
    Column(
        modifier = Modifier

            .pointerInput(choice.id) {
                detectTapGestures(
                    onTap = { onSelect() },
                    onLongPress = { onForget() },
                )
            }
            .padding(horizontal = CompanionSpace.Md, vertical = CompanionSpace.Sm)
            .testTag("connect.gw.${choice.id}"),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .padding(end = CompanionSpace.Sm)
                    .size(6.dp)
                    .background(healthColor),
            )
            Text(
                text = choice.name,
                style = CompanionType.Caption.copy(color = CompanionColor.Text),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (choice.forgettable) {
                Spacer(Modifier.width(CompanionSpace.Sm))
                ActionText(
                    text = "Forget",
                    style = CompanionType.Caption.copy(color = CompanionColor.Danger),
                    modifier = Modifier
                        .testTag("connect.gw.${choice.id}.forget")
                        .heightIn(min = 48.dp).clickable(onClick = onForget),
                )
            }
        }
        Text(
            text = choice.host,
            style = CompanionType.Caption.copy(color = CompanionColor.TextMute),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        val badges = buildList {
            if (choice.paired) add("Paired")
            if (choice.lastOk) add("Last used")
            if (choice.health == "down") add("Offline")
        }
        if (badges.isNotEmpty()) {
            Text(
                text = badges.joinToString(" · "),
                style = CompanionType.Caption.copy(
                    color = if (choice.health == "down") CompanionColor.Warn else CompanionColor.Text,
                ),
                maxLines = 1,
            )
        }
    }
}
