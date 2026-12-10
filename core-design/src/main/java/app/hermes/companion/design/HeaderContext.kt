package app.hermes.companion.design

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** What the header says about the link to the host. Always spelled out; the dot only supplements it. */
enum class ConnectionStatus(val label: String) {
    CONNECTED("Connected"), CONNECTING("Connecting…"), OFFLINE("Offline"), SAMPLE("Sample"),
}

/**
 * The header context row shared by both shells: status word plus explicit host and agent
 * controls, each a full 48dp target with a spoken name. Pass a null [agent] to omit its chip.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HeaderContext(status: ConnectionStatus, host: String, agent: String?,
    onHost: () -> Unit, onAgent: () -> Unit, agentEnabled: Boolean = true, modifier: Modifier = Modifier) {
    FlowRow(modifier.fillMaxWidth().testTag("header.context"), horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.Center) {
        Row(Modifier.heightIn(min = 48.dp).padding(end = 4.dp).testTag("header.status")
            .semantics(mergeDescendants = true) { contentDescription = "Connection: ${status.label}" },
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Sm)) {
            val dot = when (status) {
                ConnectionStatus.CONNECTED -> CompanionColor.Success
                ConnectionStatus.CONNECTING -> CompanionColor.Warn
                ConnectionStatus.OFFLINE -> CompanionColor.TextMute
                // Sample data: a hollow dot, so it never reads as a live connection.
                ConnectionStatus.SAMPLE -> androidx.compose.ui.graphics.Color.Transparent
            }
            val ringed = status == ConnectionStatus.OFFLINE || status == ConnectionStatus.SAMPLE
            Box(Modifier.size(8.dp).background(dot, CircleShape)
                .then(if (ringed) Modifier.border(1.dp, CompanionColor.LineStrong, CircleShape) else Modifier))
            Text(status.label, style = CompanionType.Caption, color = CompanionColor.TextDim, maxLines = 1)
        }
        HeaderChip("computer", host.ifBlank { "Host" }, "Host: ${host.ifBlank { "none" }}. Switch host", "context.host", onHost)
        if (agent != null) HeaderChip("smart_toy", agent, "Agent: $agent. Switch agent", "context.agent", onAgent, agentEnabled)
    }
}

@Composable
private fun HeaderChip(icon: String, text: String, description: String, tag: String, onClick: () -> Unit, enabled: Boolean = true) {
    val tokens = LocalCompanionTokens.current
    val shape = tokens.shapes.shape(tokens.shapes.pill)
    Box(Modifier.heightIn(min = 48.dp).testTag(tag)
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
        .semantics(mergeDescendants = true) { contentDescription = description },
        contentAlignment = Alignment.Center) {
        Row(Modifier.widthIn(max = 168.dp).clip(shape).background(CompanionColor.VoidElevated)
            .border(CompanionSpace.Hairline, CompanionColor.CardBorder, shape)
            .padding(start = 8.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Sm)) {
            MaterialSymbol(icon, if (enabled) CompanionColor.Text else CompanionColor.TextMute, size = 18.dp)
            Text(text, style = CompanionType.Caption, color = if (enabled) CompanionColor.Text else CompanionColor.TextMute,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
