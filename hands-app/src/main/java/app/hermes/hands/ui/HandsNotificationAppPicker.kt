package app.hermes.hands.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.companion.design.ActionButton
import app.hermes.companion.design.ActionKind
import app.hermes.companion.design.CompanionColor
import app.hermes.companion.design.CompanionType
import app.hermes.companion.design.LocalCompanionTokens
import app.hermes.companion.design.SearchField
import app.hermes.companion.device.NotificationApp
import app.hermes.companion.device.filterNotificationApps
import app.hermes.companion.device.notificationApps
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Application picker for Hands notification sharing. */
@Composable
fun HandsNotificationAppPicker(
    selected: Set<String>,
    onSelect: (String, Boolean) -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var apps by remember { mutableStateOf<List<NotificationApp>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }

    LaunchedEffect(context, selected) {
        apps = withContext(Dispatchers.IO) { notificationApps(context, selected) }
        loaded = true
    }

    HandsNotificationAppGrid(
        apps = apps,
        selected = selected,
        onSelect = onSelect,
        onDone = onDone,
        loaded = loaded,
        modifier = modifier,
    )
}

@Composable
internal fun HandsNotificationAppGrid(
    apps: List<NotificationApp>,
    selected: Set<String>,
    onSelect: (String, Boolean) -> Unit,
    onDone: () -> Unit,
    loaded: Boolean = true,
    modifier: Modifier = Modifier,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val filtered = remember(apps, query) { filterNotificationApps(apps, query) }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = "${selected.size} ${if (selected.size == 1) "app" else "apps"} selected",
                style = CompanionType.TitleSmall,
                modifier = Modifier.testTag("device.stream.apps.count"),
            )
            Text(
                text = "Only selected apps are observed. Protected apps and built-in echo exclusions still take priority. Removing an app discards its pending notifications.",
                style = CompanionType.Caption,
            )
        }

        SearchField(
            value = query,
            onValueChange = { query = it },
            placeholder = "Search apps",
            modifier = Modifier.testTag("device.stream.apps.search"),
        )

        if (!loaded) {
            Text("Loading apps…", style = CompanionType.Secondary)
        } else if (filtered.isEmpty()) {
            Text("No matching apps", style = CompanionType.Secondary)
        }

        val fontScale = LocalDensity.current.fontScale
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val columns = if (maxWidth >= 340.dp && fontScale < 1.4f) 2 else 1
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                filtered.chunked(columns).forEach { row ->
                    Row(
                        modifier = Modifier.height(IntrinsicSize.Min),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        row.forEach { app ->
                            val chosen = app.packageName in selected
                            HandsAppCard(
                                app = app,
                                chosen = chosen,
                                onToggle = { onSelect(app.packageName, it) },
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                                    .testTag("device.stream.app.${app.packageName}"),
                            )
                        }
                        if (row.size < columns) {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }

        ActionButton(
            label = "Done · ${selected.size} selected",
            onClick = onDone,
            kind = ActionKind.PRIMARY,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp)
                .testTag("hands.notifications.apps.done"),
        )
    }
}

@Composable
private fun HandsAppCard(
    app: NotificationApp,
    chosen: Boolean,
    onToggle: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalCompanionTokens.current
    val cardShape = tokens.shapes.shape(tokens.shapes.medium)
    val iconShape = tokens.shapes.shape(tokens.shapes.small)

    Column(
        modifier = modifier
            .clip(cardShape)
            .background(if (chosen) CompanionColor.AccentDim else CompanionColor.VoidElevated)
            .border(if (chosen) 1.5.dp else 1.dp, if (chosen) CompanionColor.Accent else CompanionColor.Line, cardShape)
            .toggleable(
                value = chosen,
                role = Role.Checkbox,
                onValueChange = onToggle,
            )
            .padding(14.dp)
            .defaultMinSize(minHeight = 90.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val icon = app.icon
            if (icon != null) {
                Image(
                    bitmap = icon.asImageBitmap(),
                    contentDescription = null,
                    modifier = Modifier
                        .size(36.dp)
                        .clip(iconShape),
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(iconShape)
                        .background(CompanionColor.VoidSurface),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = app.label.take(1).uppercase(),
                        style = CompanionType.BodyEmphasis,
                    )
                }
            }

            StatusChip(
                text = if (chosen) "Selected" else "Not selected",
                tone = if (chosen) StatusTone.ACTIVE else StatusTone.NEUTRAL,
            )
        }

        Spacer(Modifier.height(8.dp))

        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = app.label,
                style = CompanionType.BodyEmphasis,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = app.packageName,
                style = CompanionType.Caption,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { contentDescription = app.packageName },
            )
        }
    }
}
