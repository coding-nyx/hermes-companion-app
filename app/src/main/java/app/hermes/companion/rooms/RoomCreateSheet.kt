package app.hermes.companion.rooms

import app.hermes.companion.design.*

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.companion.RoomCreateSpec
import app.hermes.companion.design.ActionButton
import app.hermes.companion.design.ActionKind
import app.hermes.companion.design.CompanionColor
import app.hermes.companion.design.CompanionSpace
import app.hermes.companion.design.CompanionType
import app.hermes.companion.design.FetchRow
import app.hermes.companion.design.HairlineField
import app.hermes.companion.model.PeerLink
import app.hermes.companion.model.ProfileRef
import app.hermes.companion.model.RoomPolicySpec

/** Client-side presets: title, mode, turns and an opening line. Zero host work (A22.7). */
internal data class RoomTemplate(
    val id: String,
    val label: String,
    val title: String,
    val mode: String,
    val turns: Int,
    val opening: String,
)

internal val RoomTemplates = listOf(
    RoomTemplate("blank", "Blank", "", "converse", 12, ""),
    RoomTemplate("triage", "Triage", "Triage", "converse", 12, "Something broke. Each of you: what do you see from your side, and who should own the fix?"),
    RoomTemplate("review", "Review", "Review", "converse", 16, "Review the latest change together. Point at concrete risks, disagree where you must, converge on a verdict."),
    RoomTemplate("plan", "Plan", "Plan", "moderated", 16, "We need a plan. Moderator: collect options from everyone, then pick one and say why."),
    RoomTemplate("standup", "Stand-up", "Stand-up", "moderated", 8, "Standup. One line each: what you did, what is next, what blocks you."),
)

/**
 * New room: template, title, who sits in it (this host first, then linked peers), how the floor
 * works (converse / moderated / bounded), who holds the phone, and an opening line.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun RoomCreateSheet(
    profiles: List<ProfileRef>,
    onCreate: (RoomCreateSpec) -> Unit,
    onDismiss: () -> Unit,
    /** Last failure from the host (e.g. plugin too old, unpaired); shown under the buttons. */
    error: String? = null,
    peers: List<PeerLink> = emptyList(),
    peerProfiles: Map<String, List<ProfileRef>> = emptyMap(),
    peersLoading: Boolean = false,
    hostName: String = "",
) {
    var template by rememberSaveable { mutableStateOf("blank") }
    var title by rememberSaveable { mutableStateOf("") }
    var picked by rememberSaveable { mutableStateOf(listOf<String>()) }
    var mode by rememberSaveable { mutableStateOf("converse") }
    var turns by rememberSaveable { mutableStateOf(12) }
    var rounds by rememberSaveable { mutableStateOf(2) }
    var moderator by rememberSaveable { mutableStateOf("") }
    var hands by rememberSaveable { mutableStateOf("") }
    var opening by rememberSaveable { mutableStateOf("") }
    val names = profiles.associate { it.id to it.displayName.ifBlank { it.id } } +
        peerProfiles.flatMap { (peer, list) -> list.map { "${it.id}@$peer" to "${it.displayName.ifBlank { it.id }} (${peer})" } }
    fun nameOf(id: String) = names[id] ?: id

    fun applyTemplate(t: RoomTemplate) {
        template = t.id
        title = t.title
        mode = t.mode
        turns = t.turns
        opening = t.opening
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = CompanionColor.VoidElevated,
        dragHandle = null,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = CompanionSpace.Page, vertical = CompanionSpace.Lg)
                .testTag("room.create"),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            SheetHeading("New agent room", onDismiss)
            Text(
                text = "Bring several agents into one conversation. Each keeps its own memory, tools and model, " +
                    "and you see every reply here as it happens.",
                style = CompanionType.Caption,
            )
            GroupedSection("Template", padded = true) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Sm), verticalArrangement = Arrangement.spacedBy(CompanionSpace.Sm)) {
                RoomTemplates.forEach { t ->
                    Chip(label = t.label, on = template == t.id, tag = "room.create.template.${t.id}") { applyTemplate(t) }
                }
            }
            }
            GroupedSection("Room name", padded = true) {
            HairlineField(
                value = title,
                onValueChange = { title = it },
                keyboardType = KeyboardType.Text,
                placeholder = "Room name, like Release check",
                modifier = Modifier.testTag("room.create.title"),
            )
            }
            GroupedSection(if (hostName.isBlank()) "Agents" else "Agents on $hostName") {
            if (profiles.isEmpty()) {
                Text(text = "No agents found on this host yet.", style = CompanionType.Caption.copy(color = CompanionColor.Warn))
            }
            ParticipantRow(
                ids = profiles.map { it.id to (it.displayName.ifBlank { it.id }) },
                picked = picked,
                onToggle = { id -> picked = if (id in picked) picked - id else picked + id },
                tagPrefix = "room.create.profile.",
            )
            if (peersLoading && peers.isEmpty()) {
                FetchRow(label = "Loading linked hosts…", padded = false, modifier = Modifier.testTag("room.create.peers.loading"))
            }
            peers.forEach { peer ->
                val remote = peerProfiles[peer.name].orEmpty()
                Text(text = "Agents on ${peer.name}", style = CompanionType.Caption)
                if (remote.isEmpty()) {
                    Text(
                        text = "Can’t see the agents on ${peer.name}. Connect to it once from this phone, then try again.",
                        style = CompanionType.Caption.copy(color = CompanionColor.TextMute),
                    )
                } else {
                    ParticipantRow(
                        ids = remote.map { "${it.id}@${peer.name}" to (it.displayName.ifBlank { it.id }) },
                        picked = picked,
                        onToggle = { id -> picked = if (id in picked) picked - id else picked + id },
                        tagPrefix = "room.create.peer.",
                    )
                }
            }
            if (peers.isEmpty() && !peersLoading) {
                Text(
                    text = "To invite agents from another host, link it in More > Hosts.",
                    style = CompanionType.Caption.copy(color = CompanionColor.TextMute),
                )
            }
            }
            GroupedSection("How agents take turns", padded = true) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Sm), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Chip("Open conversation", mode == "converse", "room.create.mode.converse") { mode = "converse" }
                Chip("With a moderator", mode == "moderated", "room.create.mode.moderated") { mode = "moderated" }
                Chip("Fixed rounds", mode == "bounded", "room.create.mode.bounded") { mode = "bounded" }
            }
            Text(
                text = when (mode) {
                    "moderated" -> "One agent leads. It decides who speaks next and when the topic is done."
                    "bounded" -> "Agents take turns; mention one with @ to go first. The room stops after the rounds you pick."
                    else -> "Agents keep talking until nobody has more to add. The turn limit only pauses the room."
                },
                style = CompanionType.Caption.copy(color = CompanionColor.TextMute),
            )
            if (mode == "bounded") {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Sm), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(text = "Rounds", style = CompanionType.Caption)
                    (1..4).forEach { n -> Chip("$n", n == rounds, "room.create.rounds.$n") { rounds = n } }
                }
            } else {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Sm), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(text = "Pause after", style = CompanionType.Caption)
                    listOf(6, 12, 24, 40).forEach { n -> Chip("$n", n == turns, "room.create.turns.$n") { turns = n } }
                    Text(text = "turns", style = CompanionType.Caption.copy(color = CompanionColor.TextMute))
                }
            }
            if (mode == "moderated") {
                Text(text = "Moderator", style = CompanionType.Caption)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Sm), verticalArrangement = Arrangement.spacedBy(CompanionSpace.Sm)) {
                    picked.forEach { id -> Chip(nameOf(id), moderator == id, "room.create.moderator.$id") { moderator = id } }
                    if (picked.isEmpty()) Text(text = "Choose agents above first.", style = CompanionType.Caption.copy(color = CompanionColor.TextMute))
                }
            }
            }
            GroupedSection("Phone control in this room", padded = true) {
            Text("Choose which agent may ask to use this phone through Hands. This never turns control on by itself, and your Hands protection rules still apply.", style = CompanionType.Caption)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Sm), verticalArrangement = Arrangement.spacedBy(CompanionSpace.Sm)) {
                Chip("No one", hands.isBlank(), "room.create.hands.none") { hands = "" }
                picked.forEach { id -> Chip(nameOf(id), hands == id, "room.create.hands.$id") { hands = id } }
            }
            }
            GroupedSection("Opening message", padded = true) {
            HairlineField(
                value = opening,
                onValueChange = { opening = it },
                keyboardType = KeyboardType.Text,
                placeholder = "First message, sent as you when the room opens",
                modifier = Modifier.testTag("room.create.opening"),
            )
            }
            if (!error.isNullOrBlank()) {
                Text(
                    text = error,
                    style = CompanionType.Caption.copy(color = CompanionColor.Warn),
                    modifier = Modifier.testTag("room.create.error"),
                )
            }
            Spacer(Modifier.height(CompanionSpace.Xs))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Sm), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val ready = picked.isNotEmpty() && (mode != "moderated" || moderator in picked || picked.size == 1)
                ActionButton(
                    label = "Create",
                    kind = ActionKind.PRIMARY,
                    enabled = ready,
                    onClick = {
                        onCreate(
                            RoomCreateSpec(
                                title = title.trim(),
                                participants = picked,
                                policy = RoomPolicySpec(
                                    mode = mode,
                                    maxTurns = turns,
                                    maxRounds = rounds,
                                    moderator = if (mode == "moderated") moderator.ifBlank { picked.first() } else "",
                                    hands = hands,
                                ),
                                openingPost = opening.trim(),
                            ),
                        )
                    },
                    modifier = Modifier.testTag("room.create.submit"),
                )
                ActionButton(label = "Cancel", onClick = onDismiss, modifier = Modifier.testTag("room.create.cancel"))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ParticipantRow(
    ids: List<Pair<String, String>>,
    picked: List<String>,
    onToggle: (String) -> Unit,
    tagPrefix: String,
) {
    Column(Modifier.fillMaxWidth()) {
        ids.forEach { (id, name) ->
            PreferenceToggle(name, id in picked, { onToggle(id) }, summary = id, modifier = Modifier.testTag(tagPrefix + id))
        }
    }
}

@Composable
private fun Chip(label: String, on: Boolean, tag: String, onClick: () -> Unit) {
    ActionText(
        text = label,
        style = CompanionType.Label.copy(color = if (on) CompanionColor.Text else CompanionColor.TextDim),
        modifier = Modifier
            .testTag(tag)
            .background(if (on) CompanionColor.VoidSurface else CompanionColor.VoidElevated, LocalCompanionTokens.current.shapes.shape(8.dp))
            .border(1.dp, if (on) CompanionColor.Text else CompanionColor.CardBorder, LocalCompanionTokens.current.shapes.shape(8.dp))
            .heightIn(min = 48.dp).clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 4.dp),
    )
}
