package app.hermes.companion.threads

import app.hermes.companion.design.*
import app.hermes.companion.design.ActionText

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.HorizontalDivider
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.companion.design.ActionButton
import app.hermes.companion.design.ActionKind
import app.hermes.companion.design.ControlGlyph
import app.hermes.companion.design.ControlIcon
import app.hermes.companion.design.GroupSurface
import app.hermes.companion.design.StatusStrip
import app.hermes.companion.design.CompanionColor
import app.hermes.companion.design.CompanionSpace
import app.hermes.companion.design.CompanionType
import app.hermes.companion.design.FetchPane
import app.hermes.companion.design.FetchRow
import app.hermes.companion.design.FetchSkeleton
import app.hermes.companion.design.Hairline
import app.hermes.companion.design.HairlineField
import app.hermes.companion.design.LiveDot
import app.hermes.companion.domain.Rooms
import androidx.compose.foundation.layout.size
import app.hermes.companion.domain.SessionLists
import app.hermes.companion.domain.ThreadSort
import app.hermes.companion.domain.ThreadTime
import app.hermes.companion.model.RoomRef
import app.hermes.companion.model.SessionRef

/**
 * Thread rail (A18.9). [sessions] arrive already scoped and ordered by the caller
 * (`CompanionState.visibleSessions`); this screen only groups, filters and paints them.
 * Sort is host state (sticky), the filter is screen-local: it never survives a tab switch.
 */
@Composable
fun ThreadsScreen(
    sessions: List<SessionRef>,
    modifier: Modifier = Modifier,
    loading: Boolean = false,
    error: String? = null,
    activeProfileId: String? = null,
    /** Human name of the active profile; falls back to the id. */
    activeProfileName: String? = null,
    sort: ThreadSort = ThreadSort.DEFAULT,
    onSort: (ThreadSort) -> Unit = {},
    /** ARCHIVED toggle (A18.12): host state, the caller refetches with archived rows included. */
    showArchived: Boolean = false,
    onToggleArchived: (Boolean) -> Unit = {},
    onRefresh: (() -> Unit)? = null,
    pendingDelete: SessionRef? = null,
    /** Agent rooms (P21) listed above the threads. */
    rooms: List<RoomRef> = emptyList(),
    roomsLoading: Boolean = false,
    roomsError: String? = null,
    unreadRooms: Set<String> = emptySet(),
    onOpenRoom: (RoomRef) -> Unit = {},
    onNewRoom: () -> Unit = {},
    roomsAvailable: Boolean = true,
    onDeleteRoom: (RoomRef) -> Unit = {},
    onOpen: (SessionRef) -> Unit = {},
    onNew: () -> Unit = {},
    hasLocalDraft: Boolean = false,
    onResumeLocalDraft: () -> Unit = {},
    onRetry: (() -> Unit)? = null,
    onDeleteRequest: (SessionRef) -> Unit = {},
    onConfirmDelete: () -> Unit = {},
    onCancelDelete: () -> Unit = {},
    /** Injected clock so renders (and tests) are deterministic. */
    nowMs: Long = System.currentTimeMillis(),
    showToolbar: Boolean = true,
    /** The search field is revealed from the header's search icon (the shell owns that icon). */
    searchVisible: Boolean = false,
    displayTitle: (SessionRef) -> String = { it.title.ifBlank { it.id } },
) {
    var query by rememberSaveable { mutableStateOf("") }
    var localSearch by rememberSaveable { mutableStateOf(false) }
    // A room is only deleted after this strip is confirmed, exactly like a chat.
    var roomToDelete by remember { mutableStateOf<RoomRef?>(null) }
    LaunchedEffect(rooms) { if (roomToDelete != null && rooms.none { it.id == roomToDelete?.id }) roomToDelete = null }
    val searchOpen = searchVisible || localSearch
    // Closing search clears it, so a hidden query never narrows the list.
    LaunchedEffect(searchOpen) { if (!searchOpen) query = "" }
    val agentName = activeProfileName?.takeIf { it.isNotBlank() } ?: activeProfileId?.takeIf { it.isNotBlank() }
    // TELEGRAM is a pure view filter (screen-local, like the text filter); ARCHIVED changes the host query.
    var telegramOnly by rememberSaveable { mutableStateOf(false) }
    var showScheduled by rememberSaveable { mutableStateOf(false) }
    var unreadOnly by rememberSaveable { mutableStateOf(false) }
    val unreadTotal = sessions.count { it.unread || it.unreadCount > 0 }
    LaunchedEffect(unreadTotal) { if (unreadTotal == 0) unreadOnly = false }
    val hiddenScheduled = if (showScheduled) 0 else sessions.count(SessionLists::isScheduled)
    val scoped = SessionLists.scheduledVisible(
        if (telegramOnly) SessionLists.bySource(sessions, SessionLists.SOURCE_TELEGRAM) else sessions, showScheduled)
    val q = query.trim()
    val filtered = scoped.filter { !unreadOnly || it.unread || it.unreadCount > 0 }.filter { q.isBlank() || displayTitle(it).contains(q, ignoreCase = true) || it.title.contains(q, ignoreCase = true)
        || it.id.contains(q, ignoreCase = true) || it.source.contains(q, ignoreCase = true) || it.preview.contains(q, ignoreCase = true)
    }
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(CompanionColor.Void)
            .testTag("threads.list"),
    ) {
        Column(Modifier.fillMaxSize()) {
            if (showToolbar) Toolbar(
                agentName = agentName,
                onNewRoom = onNewRoom,
                onNew = onNew,
                roomsAvailable = roomsAvailable,
                searchOpen = searchOpen,
                onSearch = { localSearch = !localSearch },
            )
            if (hasLocalDraft) {
                GroupSurface(Modifier.padding(horizontal = CompanionSpace.Page, vertical = CompanionSpace.Sm)) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).testTag("threads.resumeDraft")
                        .clickable(role = Role.Button, onClick = onResumeLocalDraft)
                        .padding(horizontal = CompanionSpace.Lg, vertical = CompanionSpace.Md),
                        verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Continue unsent draft", style = CompanionType.RowTitle, color = CompanionColor.Text)
                            Text("Saved for this host and profile", style = CompanionType.Caption, color = CompanionColor.TextDim)
                        }
                        ControlIcon(ControlGlyph.CHEVRON, color = CompanionColor.TextDim)
                    }
                }
            }
            if (searchOpen) Row(Modifier.padding(horizontal = CompanionSpace.Page, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                app.hermes.companion.design.SearchField(query, { query = it }, placeholder = "Search conversations",
                    modifier = Modifier.fillMaxWidth().testTag("threads.filter"))
            }
            // Always shown, even on an empty list: the Show menu is how archived chats come back.
            SortRow(
                unreadOnly = unreadOnly,
                unreadCount = unreadTotal,
                onUnreadOnly = { unreadOnly = it },
                sort = sort,
                onSort = onSort,
                showArchived = showArchived,
                onToggleArchived = onToggleArchived,
                telegramOnly = telegramOnly,
                onToggleTelegram = { telegramOnly = it },
                showScheduled = showScheduled,
                onToggleScheduled = { showScheduled = it },
            )
            val showRooms = rooms.isNotEmpty() || !roomsError.isNullOrBlank() || (roomsLoading && sessions.isNotEmpty())
            pendingDelete?.let { target ->
                DeleteStrip(target.title.ifBlank { target.id }, "Delete this conversation?", "Delete conversation", onConfirmDelete, onCancelDelete)
                Hairline()
            }
            roomToDelete?.let { target ->
                DeleteStrip(target.title, "Delete this room?", "Delete room",
                    { onDeleteRoom(target); roomToDelete = null }, { roomToDelete = null }, tagSuffix = ".room")
                Hairline()
            }
            if (sessions.isNotEmpty() && !error.isNullOrBlank()) {
                StatusStrip("Couldn’t refresh: $error", modifier = Modifier.testTag("threads.refresh.error"),
                    actionLabel = if (onRetry != null) "Retry" else null, onAction = onRetry)
            }
            if (loading) {
                FetchRow(label = "Loading conversations…", modifier = Modifier.testTag("threads.loading"))
            }
            if (sessions.isEmpty() && !loading && !showRooms) {
                // An empty list can still be pulled to refresh.
                RefreshableRail(loading, onRefresh, Modifier.weight(1f)) {
                    if (!error.isNullOrBlank()) FetchPane(
                        label = "Couldn’t load your chats", hint = error, retryLabel = "Retry", onRetry = onRetry,
                        modifier = Modifier.fillMaxSize().testTag("threads.failed"))
                    else EmptyState("chat_bubble", "No chats yet",
                        agentName?.let { "Start a conversation with $it." } ?: "Start a conversation with one of your bots.",
                        "New chat", onNew, Modifier.fillMaxSize().verticalScroll(rememberScrollState()).testTag("threads.empty"))
                }
                return@Column
            }
            if (sessions.isEmpty() && loading && !showRooms) {
                FetchSkeleton()
                return@Column
            }
            if (filtered.isEmpty() && !showRooms && hiddenScheduled > 0 && q.isBlank() && !telegramOnly) {
                RefreshableRail(loading, onRefresh, Modifier.weight(1f)) { FetchPane(
                    label = "No conversations yet",
                    hint = "${scheduledRunsLabel(hiddenScheduled)} hidden. Start a chat, or show them.",
                    scanning = false,
                    retryLabel = "Show scheduled runs",
                    onRetry = { showScheduled = true },
                    actionLabel = "New chat",
                    onAction = onNew,
                    modifier = Modifier.fillMaxSize().testTag("threads.onlyScheduled"),
                ) }
                return@Column
            }
            if (filtered.isEmpty() && !showRooms) {
                FetchPane(
                    label = "No matching conversations",
                    hint = listOfNotNull(
                        if (telegramOnly) "telegram" else null,
                        if (unreadOnly) "unread" else null,
                        query.trim().ifBlank { null },
                    ).joinToString(" · "),
                    scanning = false,
                    retryLabel = "Clear filters",
                    onRetry = { query = ""; telegramOnly = false; unreadOnly = false; showScheduled = true },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("threads.nomatch"),
                )
                return@Column
            }
            val is24Hour = app.hermes.companion.design.rememberIs24Hour()
            val rail = railItems(filtered, sort, nowMs, is24Hour)
            // Creation lives in the toolbar, leaving the complete list viewport unobstructed; refresh is a pull.
            RefreshableRail(loading, onRefresh, Modifier.weight(1f)) {
            LazyColumn(modifier = Modifier.fillMaxSize().testTag("threads.rail"),
                contentPadding = PaddingValues(bottom = CompanionSpace.Page)) {
                if (showRooms) item(key = "room-list") {
                    RoomsSection(rooms, roomsLoading, roomsError, unreadRooms, nowMs, onOpenRoom) { roomToDelete = it }
                }
                if (filtered.isEmpty() && !loading) item(key = "empty-chats") {
                    if (sessions.isEmpty() && !error.isNullOrBlank()) {
                        Column(Modifier.fillMaxWidth().padding(24.dp).testTag("threads.failed"),
                            verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Couldn’t load your chats", style = CompanionType.Body)
                            Text(error, style = CompanionType.Caption)
                            onRetry?.let { retry -> app.hermes.companion.design.ActionButton("Retry", retry, modifier = Modifier.testTag("fetch.retry")) }
                        }
                    } else if (sessions.isEmpty()) {
                        Column(Modifier.fillMaxWidth().padding(24.dp).testTag("threads.emptyChats"),
                            verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text(agentName?.let { "No chats with $it yet." } ?: "No chats yet.", style = CompanionType.Caption)
                            app.hermes.companion.design.ActionButton("New chat", onNew, kind = app.hermes.companion.design.ActionKind.PRIMARY,
                                modifier = Modifier.testTag("threads.empty.new"))
                        }
                    } else Text("No matching conversations",
                        style = CompanionType.Caption, modifier = Modifier.padding(24.dp).testTag("threads.nomatch"))
                }
                rail.forEachIndexed { index, item ->
                    when (item) {
                        is RailItem.Group -> item(key = "group:${item.label}") {
                            GroupHeader(item.label)
                        }
                        is RailItem.Thread -> item(key = item.session.id) {
                            ThreadRow(
                                session = item.session,
                                title = displayTitle(item.session),
                                stamp = item.stamp,
                                onOpen = onOpen,
                                onDeleteRequest = onDeleteRequest,
                                // A hairline only between rows: never above the first row or right under a group label.
                                divider = rail.getOrNull(index - 1) is RailItem.Thread,
                                botName = if (item.session.profileId == activeProfileId) agentName.orEmpty() else item.session.profileId,
                            )
                        }
                    }
                }
                if (hiddenScheduled > 0 && filtered.isNotEmpty()) item(key = "scheduled-hidden") {
                    Row(Modifier.fillMaxWidth().padding(horizontal = CompanionSpace.Page, vertical = 8.dp).testTag("threads.scheduled.hidden"),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text("${scheduledRunsLabel(hiddenScheduled)} hidden", style = CompanionType.Caption, modifier = Modifier.weight(1f))
                        androidx.compose.material3.TextButton({ showScheduled = true }, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text("Show", style = CompanionType.Label, color = CompanionColor.Text)
                        }
                    }
                }
            }
            }
        }

    }
}

/** Pull-to-refresh around the rail when the caller can refresh; otherwise the plain list. */
@Composable
private fun RefreshableRail(loading: Boolean, onRefresh: (() -> Unit)?, modifier: Modifier, content: @Composable () -> Unit) {
    if (onRefresh == null) Box(modifier) { content() }
    else app.hermes.companion.design.PullRefresh(loading, onRefresh, modifier.testTag("threads.refresh")) { content() }
}

/** What the LazyColumn paints, in order. Group headers only exist for time sorts. */
internal sealed class RailItem {
    data class Group(val label: String) : RailItem()
    data class Thread(val session: SessionRef, val stamp: String) : RailItem()
}

/**
 * Time shown per row follows the sort: creation for CREATED / A–Z, last activity for ACTIVE.
 * Group headers (Today / Yesterday / This week / month / year) are emitted when the bucket changes,
 * so they are only ever contiguous because the input is already sorted on that same key.
 */
internal fun railItems(sessions: List<SessionRef>, sort: ThreadSort, nowMs: Long, is24Hour: Boolean? = null): List<RailItem> {
    val out = ArrayList<RailItem>(sessions.size + 8)
    var lastGroup: String? = null
    for (session in sessions) {
        val key = if (sort == ThreadSort.ACTIVE) SessionLists.activeKey(session) else SessionLists.createdKey(session)
        if (sort != ThreadSort.TITLE || session.pinned) {
            val group = if (session.pinned) "Pinned" else ThreadTime.dayGroup(key, nowMs)
            if (group != lastGroup) {
                out += RailItem.Group(group)
                lastGroup = group
            }
        }
        out += RailItem.Thread(session, ThreadTime.relative(key, nowMs, is24Hour = is24Hour))
    }
    return out
}

@Composable
private fun Toolbar(
    agentName: String?,
    onNewRoom: () -> Unit,
    onNew: () -> Unit,
    roomsAvailable: Boolean,
    searchOpen: Boolean,
    onSearch: () -> Unit,
) {
    // Same pattern as the app header: search icon, then "+" (a small menu when rooms exist). No page menu,
    // no count: refresh is a pull and an empty list says so itself.
    PageToolbar("Chats", agentName?.let { "With $it" }.orEmpty(),
        titleModifier = Modifier.testTag("threads.profile"), actions = {
        androidx.compose.material3.IconButton(onClick = onSearch, modifier = Modifier.size(48.dp).testTag("threads.search.toggle")
            .semantics { contentDescription = if (searchOpen) "Close search" else "Search conversations" }) {
            app.hermes.companion.design.StudioSymbol("search", color = CompanionColor.Text)
        }
        var menuOpen by remember { mutableStateOf(false) }
        Box {
            androidx.compose.material3.IconButton(onClick = { if (roomsAvailable) menuOpen = true else onNew() },
                modifier = Modifier.testTag("threads.new").semantics { contentDescription = if (roomsAvailable) "New chat or room" else "New chat" }) {
                ControlIcon(ControlGlyph.PLUS, color = CompanionColor.Text)
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }, containerColor = CompanionColor.VoidElevated) {
                DropdownMenuItem(text = { Text("New chat", color = CompanionColor.Text) },
                    modifier = Modifier.testTag("threads.new.chat"), onClick = { menuOpen = false; onNew() })
                DropdownMenuItem(text = { Text("New agent room", color = CompanionColor.Text) },
                    modifier = Modifier.testTag("threads.newroom"), onClick = { menuOpen = false; onNewRoom() })
            }
        }
    })
}

/**
 * One chip row: All and Unread filter locally; the trailing chip holds sort order and which
 * conversations are listed (source, scheduled runs, archived) as two groups of one menu.
 */
@Composable
private fun SortRow(
    unreadOnly: Boolean, unreadCount: Int, onUnreadOnly: (Boolean) -> Unit,
    sort: ThreadSort, onSort: (ThreadSort) -> Unit,
    showArchived: Boolean, onToggleArchived: (Boolean) -> Unit,
    telegramOnly: Boolean, onToggleTelegram: (Boolean) -> Unit,
    showScheduled: Boolean = true, onToggleScheduled: (Boolean) -> Unit = {},
) {
    var menu by remember { mutableStateOf(false) }
    val sortName = when (sort) { ThreadSort.ACTIVE -> "Recent"; ThreadSort.TITLE -> "A–Z"; else -> "Newest" }
    // Any non-default scope is named on the chip, so a narrowed list never looks complete.
    val scope = listOfNotNull(if (telegramOnly) "Telegram only" else null, if (showArchived) "archived" else null,
        if (showScheduled) "scheduled" else null)
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = CompanionSpace.Page).testTag("threads.sort"),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        // The two filters are one choice group; the sort chip is a menu button outside it.
        Row(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            FilterChip("All", !unreadOnly, { onUnreadOnly(false) }, Modifier.testTag("threads.chip.all"), role = Role.Tab)
            FilterChip(filterChipLabel("Unread", unreadCount), unreadOnly, { onUnreadOnly(true) }, Modifier.testTag("threads.chip.unread"), role = Role.Tab)
        }
        Box {
            MenuChip((listOf("Sort: $sortName") + scope).joinToString(" · "), { menu = true },
                Modifier.testTag("threads.sort.menu").semantics {
                    stateDescription = listOfNotNull(if (telegramOnly) "Telegram only" else "All sources", if (showArchived) "Archived included" else null,
                        if (showScheduled) "Scheduled runs shown" else "Scheduled runs hidden").joinToString(", ")
                })
            DropdownMenu(menu, { menu = false }, containerColor = CompanionColor.VoidElevated) {
                MenuGroupLabel("Sort by")
                ThreadSort.entries.forEach { option ->
                    DropdownMenuItem(text = { Text(when (option) { ThreadSort.ACTIVE -> "Recent activity"; ThreadSort.TITLE -> "Alphabetical"; else -> "Recently created" }) },
                        leadingIcon = { Box(Modifier.size(24.dp)) { if (sort == option) app.hermes.companion.design.StudioSymbol("check", CompanionColor.Text) } },
                        onClick = { menu = false; onSort(option) }, modifier = Modifier.testTag("threads.sort.${option.name.lowercase()}"))
                }
                HorizontalDivider(color = CompanionColor.Line)
                MenuGroupLabel("Show")
                DropdownMenuItem(text = { Text("Telegram only") }, leadingIcon = { Box(Modifier.size(24.dp)) { if (telegramOnly) app.hermes.companion.design.StudioSymbol("check", CompanionColor.Text) } },
                    onClick = { menu = false; onToggleTelegram(!telegramOnly) }, modifier = Modifier.testTag("threads.filter.telegram"))
                DropdownMenuItem(text = { Text("Scheduled runs") }, leadingIcon = { Box(Modifier.size(24.dp)) { if (showScheduled) app.hermes.companion.design.StudioSymbol("check", CompanionColor.Text) } },
                    onClick = { menu = false; onToggleScheduled(!showScheduled) }, modifier = Modifier.testTag("threads.filter.scheduled"))
                DropdownMenuItem(text = { Text("Archived chats") }, leadingIcon = { Box(Modifier.size(24.dp)) { if (showArchived) app.hermes.companion.design.StudioSymbol("check", CompanionColor.Text) } },
                    onClick = { menu = false; onToggleArchived(!showArchived) }, modifier = Modifier.testTag("threads.filter.archived"))
            }
        }
    }
}

/** A chip-shaped menu button: same look as an unselected filter chip, but a plain button, never a choice. */
@Composable
private fun MenuChip(label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val tokens = LocalCompanionTokens.current
    Box(modifier.heightIn(min = 48.dp).clickable(role = Role.Button, onClick = onClick), contentAlignment = Alignment.Center) {
        Row(Modifier.widthIn(max = 220.dp).heightIn(min = 32.dp).clip(tokens.shapes.shape(tokens.shapes.pill)).background(tokens.colors.surfaceMuted)
            .padding(start = CompanionSpace.Md, end = CompanionSpace.Sm, top = CompanionSpace.Xs, bottom = CompanionSpace.Xs),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Xs)) {
            Text(label, style = CompanionType.Label.copy(color = tokens.colors.textPrimary), maxLines = 1, softWrap = false,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            MaterialSymbol("expand_more", tokens.colors.textPrimary, size = 18.dp)
        }
    }
}

@Composable
private fun MenuGroupLabel(text: String) {
    Text(text, style = CompanionType.Meta, color = CompanionColor.TextDim,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { heading() })
}

@Composable
private fun GroupHeader(label: String) = SectionLabel(label, Modifier.testTag("threads.group.$label"))

/** The one section label style on Chats (Rooms, Pinned, Today…), matching grouped-section labels elsewhere. */
@Composable
private fun SectionLabel(label: String, modifier: Modifier = Modifier) {
    Text(
        text = label,
        style = CompanionType.Meta,
        color = CompanionColor.TextDim,
        modifier = modifier
            .fillMaxWidth()
            .background(CompanionColor.Void)
            .padding(start = CompanionSpace.Page, end = CompanionSpace.Page, top = CompanionSpace.Lg, bottom = CompanionSpace.Xs)
            .semantics { heading() },
    )
}

/**
 * Title + one meta line (`12 msgs · telegram · ENDED`), timestamp on the right.
 * The profile id is gone: the rail is profile-scoped and the header glyph already says which.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun ThreadRow(
    session: SessionRef,
    title: String,
    stamp: String,
    onOpen: (SessionRef) -> Unit,
    onDeleteRequest: (SessionRef) -> Unit,
    divider: Boolean = true,
    botName: String = "",
) {
    val largeText = LocalDensity.current.fontScale >= 1.3f
    val line = CompanionColor.Line
    val unread = session.unread || session.unreadCount > 0
    val count = session.unreadCount.takeIf { it > 0 } ?: 1
    val meta = buildList {
        if (session.messageCount > 0) add("${session.messageCount} msgs")
        if (session.source.isNotBlank()) add(session.source.lowercase())
        // State joins the meta line instead of costing every row a third line.
        if (session.archived) add("Archived") else if (session.ended) add("Ended")
    }.joinToString(" · ")
    val preview = app.hermes.companion.domain.MessagePreview.rosterLine(session.preview)
    var optionsOpen by remember(session.id) { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().heightIn(min = 72.dp)
        .drawBehind { if (divider) drawLine(line, Offset(72.dp.toPx(), 0f), Offset(size.width, 0f), 1.dp.toPx()) }
        // Row actions are a long-press menu (TalkBack: "Chat actions"), so no ⋯ steals title width.
        .combinedClickable(role = Role.Button, onClick = { onOpen(session) },
            onLongClickLabel = "Chat actions", onLongClick = { optionsOpen = true })
        .padding(horizontal = CompanionSpace.Page, vertical = CompanionSpace.Md)
        .testTag("threads.row.${session.id}")
        .semantics {
            listOfNotNull(if (unread) "Unread, $count new" else null, if (session.archived) "Archived" else if (session.ended) "Ended" else null)
                .joinToString(", ").ifBlank { null }?.let { stateDescription = it }
        },
        verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        // The avatar is the chat's bot (tint and initial), matching the chat header.
        IdentityAvatar(session.profileId.ifBlank { session.id }, botName.ifBlank { session.profileId.ifBlank { title } })
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Sm)) {
                Text(title, style = CompanionType.RowTitle.copy(fontWeight = if (unread) FontWeight.Bold else FontWeight.SemiBold),
                    maxLines = if (largeText) 2 else 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false))
                // Bold title plus the "N new" count already say unread; a dot only costs title width.
            }
            if (preview.isNotBlank() || meta.isNotBlank()) Text(preview.ifBlank { meta }, style = CompanionType.Secondary,
                color = if (unread) CompanionColor.Text else CompanionColor.TextDim, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("threads.meta.${session.id}"))
            if (preview.isNotBlank() && (session.archived || session.ended)) Text(if (session.archived) "Archived" else "Ended",
                style = CompanionType.Caption, modifier = Modifier.testTag(if (session.archived) "threads.archived.${session.id}" else "threads.ended.${session.id}"))
            if (largeText) {
                if (stamp.isNotBlank()) Text(stamp, style = CompanionType.Meta, modifier = Modifier.testTag("threads.time.${session.id}"))
                if (unread) UnreadCount(Modifier.testTag("threads.unread.${session.id}"), count)
            }
        }
        if (!largeText) Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (stamp.isNotBlank()) Text(stamp, style = CompanionType.Meta, maxLines = 1, softWrap = false,
                modifier = Modifier.testTag("threads.time.${session.id}"))
            if (unread) UnreadCount(Modifier.testTag("threads.unread.${session.id}"), count)
        }
        DropdownMenu(optionsOpen, { optionsOpen = false }, containerColor = CompanionColor.VoidElevated) {
            DropdownMenuItem(text = { Text("Delete conversation", color = CompanionColor.Danger) },
                onClick = { optionsOpen = false; onDeleteRequest(session) }, modifier = Modifier.testTag("threads.delete.request.${session.id}"))
        }
    }
}

@Composable
private fun UnreadCount(modifier: Modifier = Modifier, count: Int = 1) {
    // The row's state description says "Unread, N new"; the pill only shows the number.
    Text(if (count > 99) "99+" else "$count", style = CompanionType.Caption.copy(fontWeight = FontWeight.SemiBold), color = CompanionColor.OnAccent,
        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        modifier = modifier.widthIn(min = 20.dp).background(CompanionColor.Signal, CircleShape).padding(horizontal = 6.dp, vertical = 1.dp))
}

/** ROOMS rail: title, participant glyphs, live dot while a turn runs. Long-press deletes. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun RoomsSection(
    rooms: List<RoomRef>,
    loading: Boolean,
    error: String?,
    unread: Set<String>,
    nowMs: Long,
    onOpen: (RoomRef) -> Unit,
    onDeleteRequest: (RoomRef) -> Unit,
) {
    Column(Modifier.testTag("threads.rooms")) {
        SectionLabel("Rooms")
        if (loading && rooms.isEmpty()) {
            FetchRow(label = "Loading rooms…", modifier = Modifier.testTag("threads.rooms.loading"))
        }
        if (!error.isNullOrBlank()) {
            Text(
                text = error,
                style = CompanionType.Caption.copy(color = CompanionColor.Warn),
                modifier = Modifier
                    .padding(horizontal = CompanionSpace.Page, vertical = CompanionSpace.Xs)
                    .testTag("threads.rooms.error"),
            )
        }
        val line = CompanionColor.Line
        val largeText = LocalDensity.current.fontScale >= 1.3f
        val is24Hour = app.hermes.companion.design.rememberIs24Hour()
        rooms.forEachIndexed { index, room ->
            val isUnread = room.id in unread
            var actionsOpen by remember(room.id) { mutableStateOf(false) }
            val state = when {
                room.busy -> "Live"
                room.state == "paused" -> "Paused"
                else -> ""
            }
            val stamp = listOf(state, ThreadTime.relative(room.updatedAtEpochMs, nowMs, is24Hour = is24Hour)).filter { it.isNotBlank() }.joinToString(" · ")
            // Same shape as a chat row: group avatar, title, one preview line, time and unread at the trailing edge.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 72.dp)
                    .drawBehind { if (index > 0) drawLine(line, Offset(72.dp.toPx(), 0f), Offset(size.width, 0f), 1.dp.toPx()) }
                    .semantics { stateDescription = listOfNotNull(if (isUnread) "Unread" else null, if (room.busy) "Agent speaking" else room.state).joinToString(", ") }
                    .combinedClickable(role = Role.Button, onClick = { onOpen(room) }, onLongClickLabel = "Room actions", onLongClick = { actionsOpen = true })
                    .padding(horizontal = CompanionSpace.Page, vertical = CompanionSpace.Md)
                    .testTag("threads.room.${room.id}"),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                IdentityAvatar(room.id, room.title, group = true)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = room.title,
                        style = CompanionType.RowTitle.copy(fontWeight = if (isUnread) FontWeight.Bold else FontWeight.SemiBold),
                        maxLines = if (largeText) 2 else 1, overflow = TextOverflow.Ellipsis,
                    )
                    val preview = when {
                        room.busy -> "${room.speaking?.let(::speakerName) ?: "A bot"} is replying…"
                        room.lastText.isNotBlank() -> "${speakerName(room.lastSpeaker.ifBlank { null })}: ${app.hermes.companion.domain.MessagePreview.rosterLine(room.lastText)}"
                        else -> room.participants.joinToString(", ") { it.profile }
                    }
                    Text(
                        text = preview,
                        style = CompanionType.Secondary.copy(color = if (isUnread) CompanionColor.Text else CompanionColor.TextDim),
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("threads.room.preview.${room.id}"),
                    )
                    if (largeText) {
                        if (stamp.isNotBlank()) Text(stamp, style = CompanionType.Meta,
                            color = if (room.state == "paused") CompanionColor.Warn else CompanionColor.TextDim)
                        if (isUnread) UnreadCount(Modifier.testTag("threads.room.unread.${room.id}"))
                    }
                }
                if (!largeText) Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (room.busy) LiveDot(size = 5.dp)
                        if (stamp.isNotBlank()) Text(stamp, style = CompanionType.Meta, maxLines = 1, softWrap = false,
                            color = if (room.state == "paused") CompanionColor.Warn else CompanionColor.TextDim)
                    }
                    if (isUnread) UnreadCount(Modifier.testTag("threads.room.unread.${room.id}"))
                }
                // The same actions menu as chat rows: long-press asks first, nothing is deleted here.
                DropdownMenu(actionsOpen, { actionsOpen = false }, containerColor = CompanionColor.VoidElevated) {
                    DropdownMenuItem(text = { Text("Delete room", color = CompanionColor.Danger) },
                        onClick = { actionsOpen = false; onDeleteRequest(room) }, modifier = Modifier.testTag("threads.room.delete.request.${room.id}"))
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DeleteStrip(
    title: String, question: String, confirmLabel: String,
    onConfirm: () -> Unit, onCancel: () -> Unit, tagSuffix: String = "",
) {
    GroupSurface(Modifier.padding(horizontal = CompanionSpace.Page, vertical = CompanionSpace.Sm).testTag("threads.delete$tagSuffix"), padded = true) {
        Text(question, style = CompanionType.RowTitle, color = CompanionColor.Warn)
        Text(title, style = CompanionType.Body, color = CompanionColor.Text)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Sm)) {
            ActionButton("Cancel", onCancel, modifier = Modifier.testTag("threads.delete.cancel$tagSuffix"))
            ActionButton(confirmLabel, onConfirm, kind = ActionKind.DANGER, modifier = Modifier.testTag("threads.delete.confirm$tagSuffix"))
        }
    }
}

private fun scheduledRunsLabel(count: Int) = if (count == 1) "1 scheduled run" else "$count scheduled runs"

/** Room speakers by name as stored ("coder"); the operator is "You". Never a clipped code. */
private fun speakerName(profile: String?): String =
    if (profile == null || profile == Rooms.OPERATOR) "You" else profile.trim().ifBlank { "A bot" }
