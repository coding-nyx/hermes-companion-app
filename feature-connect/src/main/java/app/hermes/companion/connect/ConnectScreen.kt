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
import app.hermes.companion.domain.GatewayBook
import app.hermes.companion.domain.OriginPolicy
import app.hermes.companion.domain.WakePolicy
import app.hermes.companion.model.GatewayChoice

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
) {
    val clipboard = LocalClipboardManager.current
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
                FetchPane(label = "Connecting…", hint = origin.substringAfter("://").ifBlank { origin }, scanning = true)
            }
        } else {
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(horizontal = CompanionSpace.Page, vertical = CompanionSpace.Xl),
                verticalArrangement = Arrangement.spacedBy(CompanionSpace.Lg)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    RobotMark(size = 28.dp, awake = false)
                    Text("Companion", style = CompanionType.TitleSmall)
                }
                Spacer(Modifier.height(CompanionSpace.Md))
                Text("Connect an agent host", style = CompanionType.Display)
                Text("Your agents. Your hosts.", style = CompanionType.Body, color = CompanionColor.TextDim)
                ActionButton("Choose another agent host", onBackendConnections,
                    modifier = Modifier.fillMaxWidth().testTag("connect.backends"))
                if (gateways.isNotEmpty()) GatewayRail(origin, gateways, onSelectGateway, onForgetGateway)
                HairlineField(value = origin, onValueChange = handleOriginInput,
                    label = "Dashboard or relay address", placeholder = "https://", onDone = onConnect,
                    modifier = Modifier.testTag("connect.origin"))
                Text("Use your native dashboard or Companion relay. Existing Hermes connections stay available.",
                    style = CompanionType.Meta)
                OriginPolicy.hint(origin)?.let { hint ->
                    Text(hint, style = CompanionType.Caption, color = CompanionColor.Warn,
                        modifier = Modifier.testTag("connect.loopback"))
                }
                ActionText("Paste pairing link", style = CompanionType.Label,
                    modifier = Modifier.testTag("connect.paste_link").heightIn(min = 48.dp).clickable {
                        val clip = clipboard.getText()?.text?.trim().orEmpty()
                        val pairLink = WakePolicy.parsePairDeepLink(clip)
                        if (pairLink != null) {
                            onOriginChange(pairLink.origin)
                            onPairLink?.invoke(pairLink.origin, pairLink.code, pairLink.profile)
                        } else if (clip.startsWith("http://") || clip.startsWith("https://")) onOriginChange(clip)
                    })
                if (authRequired) {
                    HairlineField(value = username, onValueChange = onUsernameChange, label = "Username",
                        keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Next,
                        modifier = Modifier.testTag("connect.username"))
                    HairlineField(value = password, onValueChange = onPasswordChange, label = "Password",
                        keyboardType = KeyboardType.Password, visualTransformation = PasswordVisualTransformation(),
                        onDone = onConnect, modifier = Modifier.testTag("connect.password"))
                }
                if (!error.isNullOrBlank()) Text(error, style = CompanionType.Caption,
                    color = CompanionColor.Danger, modifier = Modifier.testTag("connect.error"))
                Spacer(Modifier.height(CompanionSpace.Xl))
            }
            Hairline()
            Box(Modifier.fillMaxWidth().background(CompanionColor.Void).padding(CompanionSpace.Page)) {
                ActionButton(if (authRequired) "Sign in" else "Connect", onConnect,
                    kind = ActionKind.PRIMARY, enabled = origin.isNotBlank(),
                    modifier = Modifier.fillMaxWidth().testTag("connect.go"))
            }
        }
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
            if (choice.paired) add("Paired ✓")
            if (choice.lastOk) add("Last connected ✓")
            if (choice.health == "down") add("down")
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
