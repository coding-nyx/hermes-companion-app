package app.hermes.companion.backend

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import app.hermes.companion.domain.MessagePreview
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import app.companion.backend.*
import app.hermes.companion.design.*

@Composable
fun BackendRoster(state: BackendWorkspaceState,onOpen:(AgentBot)->Unit,onRefresh:()->Unit,searchVisible:Boolean=false) {
    var search by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf("All") }
    val hasGroups=state.bots.any { it.group }
    LaunchedEffect(hasGroups) { if(!hasGroups) filter="All" }
    val listState=rememberLazyListState()
    Column(Modifier.fillMaxSize().background(CompanionColor.Void)) {
        if(searchVisible) SearchField(search,{search=it},"Search bots and group chats",Modifier.padding(horizontal=CompanionSpace.Page,vertical=4.dp).testTag("backend.search"))
        // Filters only earn a row when there is something to tell apart.
        if(hasGroups) RosterFilters(listOf("All" to null,"Bots" to null,"Groups" to null),filter,{filter=it},"backend.filter")
        TopScrollEdge(listState.canScrollBackward)
        val visible=state.bots.filter { (filter!="Bots" || !it.group) && (filter!="Groups" || it.group) && "${it.name} ${it.description} ${it.preview}".contains(search.trim(),true) }
        LazyColumn(Modifier.weight(1f).testTag("backend.roster"),state=listState,contentPadding=PaddingValues(top=4.dp,bottom=12.dp)) {
            itemsIndexed(visible,key={ _,bot -> bot.id }) { index,bot ->
                val preview=MessagePreview.rosterLine(bot.preview.ifBlank { bot.description })
                RosterRow(bot.id,bot.name,preview.ifBlank { if(bot.group) "${bot.members.size} bots" else "" },bot.group,bot.timestamp,
                    divider=index>0,modifier=Modifier.testTag("backend.bot.${bot.id}"),onClick={onOpen(bot)})
            }
            if(visible.isEmpty()) item {
                if(search.isNotBlank()) EmptyState("search","No matches","Try another name or word.",null,null)
                else EmptyState("smart_toy","No bots on this host","Create a bot in Hermes, then refresh.","Refresh",onRefresh)
            }
        }
    }
}

/** Host-backed chat management. Null on runtimes that cannot rename, pin or delete chats. */
class ThreadRosterActions(val rename:(AgentThread,String)->Unit,val pin:(AgentThread,Boolean)->Unit,val delete:(AgentThread)->Unit)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BackendThreadRoster(state: BackendWorkspaceState,onOpen:(AgentThread)->Unit,searchVisible:Boolean=false,actions:ThreadRosterActions?=null,
    onNewChat:(()->Unit)?=null) {
    var search by remember { mutableStateOf("") }
    var menuFor by remember { mutableStateOf<String?>(null) }
    var renaming by remember { mutableStateOf<AgentThread?>(null) }
    var deleting by remember { mutableStateOf<AgentThread?>(null) }
    var filter by remember { mutableStateOf("All") }
    val rooms=state.threads.any { it.group }
    val archived=state.threads.any { it.archived }
    val filters=buildList {
        add("All" to null); add("Unread" to state.threads.count { it.unreadCount>0 })
        if(rooms) add("Rooms" to null)
        if(archived) add("Archived" to null)
    }
    val filterIds=filters.map { it.first }
    LaunchedEffect(filterIds) { if(filter !in filterIds) filter="All" }
    val visible=state.threads.filter { thread ->
        (when(filter) { "Unread" -> thread.unreadCount>0; "Rooms" -> thread.group; "Archived" -> thread.archived; else -> !thread.archived }) &&
            "${thread.title} ${thread.preview} ${state.bots.find { bot->bot.id==thread.botId }?.name}".contains(search,true)
    }.sortedByDescending { it.pinned }
    val listState=rememberLazyListState()
    val pinnedAny=visible.any { it.pinned }
    Column(Modifier.fillMaxSize().background(CompanionColor.Void)) {
        if(searchVisible) SearchField(search,{search=it},"Search chats",Modifier.padding(horizontal=CompanionSpace.Page,vertical=4.dp).testTag("backend.thread.search"))
        if(state.threads.isNotEmpty()) RosterFilters(filters,filter,{filter=it},"backend.thread.filter")
        TopScrollEdge(listState.canScrollBackward)
        LazyColumn(Modifier.weight(1f).testTag("backend.threads"),state=listState,contentPadding=PaddingValues(top=4.dp,bottom=12.dp)) {
            listOf(true,false).forEach { pinned ->
                val section=visible.filter { it.pinned==pinned }
                if(section.isNotEmpty()) {
                    // Section labels only when pinned chats split the list.
                    if(pinnedAny) item(key="section:$pinned") {
                        Text(if(pinned) "Pinned" else "Recent",style=CompanionType.Meta,
                            modifier=Modifier.fillMaxWidth().semantics { heading() }.padding(start=CompanionSpace.Page,end=CompanionSpace.Page,top=12.dp,bottom=4.dp))
                    }
                    itemsIndexed(section,key={ _,thread -> thread.id }) { index,thread ->
                        val bot=state.bots.find {it.id==thread.botId}
                        val manageable=actions!=null && !thread.group
                        val preview=MessagePreview.rosterLine(thread.preview.ifBlank {bot?.preview.orEmpty()})
                        Box {
                            RosterRow(thread.botId.ifBlank { thread.id },thread.title,preview,thread.group,thread.timestamp,avatarName=bot?.name ?: thread.title,
                                lead=bot?.name?.takeUnless { thread.group || it==thread.title },divider=index>0,
                                modifier=Modifier.testTag("backend.thread.${thread.id}"),unreadCount=thread.unreadCount,onClick={onOpen(thread)},
                                onLongClick=if(manageable) ({ menuFor=thread.id }) else null)
                            if(manageable) DropdownMenu(menuFor==thread.id,{ menuFor=null },containerColor=CompanionColor.VoidElevated,
                                modifier=Modifier.testTag("backend.thread.menu")) {
                                DropdownMenuItem(text={Text("Rename")},onClick={ menuFor=null; renaming=thread },modifier=Modifier.testTag("backend.thread.rename"))
                                DropdownMenuItem(text={Text(if(thread.pinned) "Unpin" else "Pin")},onClick={ menuFor=null; actions?.pin(thread,!thread.pinned) },modifier=Modifier.testTag("backend.thread.pin"))
                                DropdownMenuItem(text={Text("Delete",color=CompanionColor.Danger)},onClick={ menuFor=null; deleting=thread },modifier=Modifier.testTag("backend.thread.delete"))
                            }
                        }
                    }
                }
            }
            if(visible.isEmpty()) item {
                when {
                    search.isNotBlank() -> EmptyState("search","No matches","Try another title or word.",null,null)
                    state.threads.isEmpty() -> EmptyState("chat_bubble","No chats yet","Start a conversation with one of your bots.",
                        if(onNewChat!=null) "New chat" else null,onNewChat)
                    else -> EmptyState("chat_bubble","Nothing here","Chats that match this filter appear here.",null,null)
                }
            }
        }
    }
    renaming?.let { thread -> RenameThreadSheet(thread,{ title -> actions?.rename(thread,title); renaming=null },{ renaming=null }) }
    deleting?.let { thread ->
        AlertDialog(onDismissRequest={ deleting=null },containerColor=CompanionColor.VoidElevated,modifier=Modifier.testTag("backend.delete.dialog"),
            title={ Text("Delete this chat?") },
            text={ Text("\u201c${thread.title}\u201d and its messages will be deleted from ${state.connection?.name ?: "this host"}. This can\u2019t be undone.",style=CompanionType.Body) },
            confirmButton={ ActionButton("Delete",{ actions?.delete(thread); deleting=null },kind=ActionKind.DANGER_CONFIRM,modifier=Modifier.testTag("backend.delete.confirm")) },
            dismissButton={ ActionButton("Cancel",{ deleting=null },kind=ActionKind.TERTIARY,modifier=Modifier.testTag("backend.delete.cancel")) })
    }
}

/** Forms live in sheets in Studio, so the field rides above the keyboard with a full-width action. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RenameThreadSheet(thread:AgentThread,onRename:(String)->Unit,onDismiss:()->Unit) {
    var title by remember(thread.id) { mutableStateOf(thread.title) }
    val ready=title.isNotBlank() && title.trim()!=thread.title
    ModalBottomSheet(onDismissRequest=onDismiss,sheetState=rememberModalBottomSheetState(skipPartiallyExpanded=true),
        containerColor=CompanionColor.Void,contentColor=CompanionColor.Text) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().imePadding().padding(horizontal=CompanionSpace.Page).padding(bottom=16.dp)
            .testTag("backend.rename.dialog"),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            SheetHeading("Rename chat",onDismiss)
            HairlineField(title,{ title=it },label="Chat name",keyboardType=androidx.compose.ui.text.input.KeyboardType.Text,
                onDone={ if(ready) onRename(title) },modifier=Modifier.testTag("backend.rename.field"))
            ActionButton("Rename",{ onRename(title) },enabled=ready,kind=ActionKind.PRIMARY,modifier=Modifier.fillMaxWidth().testTag("backend.rename.confirm"))
        }
    }
}

/** One row of filter chips; each keeps a stable test tag such as `backend.filter.groups`. */
@Composable
private fun RosterFilters(options:List<Pair<String,Int?>>,selected:String,onSelect:(String)->Unit,tagPrefix:String) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal=CompanionSpace.Page).selectableGroup(),
        horizontalArrangement=Arrangement.spacedBy(8.dp),verticalAlignment=Alignment.CenterVertically) {
        options.forEach { (label,count) ->
            FilterChip(filterChipLabel(label,count),label==selected,{ onSelect(label) },
                Modifier.testTag("$tagPrefix.${label.lowercase()}"),role=Role.Tab)
        }
    }
}

/**
 * Compact roster row: tinted avatar, title with time, and one preview line. Hairlines are inset
 * to the text and never drawn above the first row. [lead] prefixes the preview (a chat's bot).
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun RosterRow(id:String,title:String,preview:String,group:Boolean,stamp:String,modifier:Modifier=Modifier,
    lead:String?=null,divider:Boolean=true,unreadCount:Int=0,enabled:Boolean=true,onClick:()->Unit,onLongClick:(()->Unit)?=null,
    trailing:(@Composable ()->Unit)?=null,
    /** What long-press offers, as TalkBack announces it. */
    longClickLabel:String="Chat actions",
    /** Whose avatar this is: a chat row shows its bot, matching the chat header. */
    avatarName:String=title) {
    val largeText=LocalDensity.current.fontScale>=1.3f
    val line=CompanionColor.Line
    val unread=unreadCount>0
    Row(modifier.fillMaxWidth().heightIn(min=72.dp)
        .drawBehind { if(divider) drawLine(line,Offset(72.dp.toPx(),0f),Offset(size.width,0f),1.dp.toPx()) }
        .then(if(onLongClick==null) Modifier.clickable(enabled=enabled,role=Role.Button,onClick=onClick)
            else Modifier.combinedClickable(enabled=enabled,role=Role.Button,onClick=onClick,onLongClick=onLongClick,onLongClickLabel=longClickLabel))
        // Only unread is announced; "Read" on every row is noise.
        .semantics { if(unread) stateDescription="Unread, $unreadCount new" }
        .padding(horizontal=CompanionSpace.Page,vertical=12.dp),verticalAlignment=Alignment.Top,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
        IdentityAvatar(id,avatarName,group=group)
        Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment=Alignment.Top,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                Text(title,style=CompanionType.RowTitle.copy(fontWeight=if(unread) FontWeight.Bold else FontWeight.SemiBold),
                    maxLines=if(largeText) 2 else 1,overflow=TextOverflow.Ellipsis,modifier=Modifier.weight(1f))
                if(!largeText && stamp.isNotBlank()) Text(stamp,style=CompanionType.Meta,color=CompanionColor.TextDim,maxLines=1)
            }
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                val text=buildAnnotatedString {
                    if(lead!=null) { withStyle(SpanStyle(fontWeight=FontWeight.Medium,color=CompanionColor.Text)) { append(lead) }; if(preview.isNotBlank()) append(" · ") }
                    append(preview.ifBlank { if(lead==null) "No messages yet" else "" })
                }
                Text(text,style=CompanionType.Secondary,
                    color=when { preview.isBlank() && lead==null -> CompanionColor.TextMute; unread -> CompanionColor.Text; else -> CompanionColor.TextDim },
                    maxLines=1,overflow=TextOverflow.Ellipsis,modifier=Modifier.weight(1f))
                if(unread) UnreadPill(unreadCount)
            }
            if(largeText && stamp.isNotBlank()) Text(stamp,style=CompanionType.Meta,color=CompanionColor.TextDim)
        }
        trailing?.invoke()
    }
}

@Composable
private fun UnreadPill(count:Int) {
    Box(Modifier.heightIn(min=20.dp).widthIn(min=20.dp).background(CompanionColor.Signal,CircleShape).padding(horizontal=6.dp),
        contentAlignment=Alignment.Center) {
        Text(if(count>99) "99+" else "$count",style=CompanionType.Caption.copy(fontWeight=FontWeight.SemiBold),color=CompanionColor.OnAccent)
    }
}
