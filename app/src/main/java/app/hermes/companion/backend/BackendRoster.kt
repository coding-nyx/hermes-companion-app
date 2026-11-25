package app.hermes.companion.backend

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.companion.backend.*
import app.hermes.companion.design.*

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BackendRoster(state: BackendWorkspaceState,onOpen:(AgentBot)->Unit,onRefresh:()->Unit,searchVisible:Boolean=false) {
    var search by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf("All") }
    var reverse by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        if(searchVisible) SearchField(search,{search=it},"Search bots and group chats",Modifier.padding(horizontal=CompanionSpace.Page,vertical=4.dp).testTag("backend.search"))
        FlowRow(Modifier.fillMaxWidth().padding(horizontal=CompanionSpace.Page),horizontalArrangement=Arrangement.spacedBy(20.dp),verticalArrangement=Arrangement.spacedBy(0.dp)) {
            listOf("All","Bots","Groups").forEach { value ->
                val count=when(value) { "Bots" -> state.bots.count { !it.group }; "Groups" -> state.bots.count { it.group }; else -> state.bots.size }
                RosterTab("$value $count",filter==value,{filter=value},Modifier.testTag("backend.filter.${value.lowercase()}"))
            }
            Spacer(Modifier.weight(1f))
            IconButton(onClick={reverse=!reverse},modifier=Modifier.size(48.dp).testTag("backend.sort").semantics { contentDescription="Reverse conversation order" }) { StudioSymbol("tune",color=CompanionColor.TextDim) }
        }
        Hairline()
        val visible=state.bots.filter { (filter!="Bots" || !it.group) && (filter!="Groups" || it.group) && "${it.name} ${it.description} ${it.preview}".contains(search.trim(),true) }.let { if(reverse) it.reversed() else it }
        LazyColumn(Modifier.weight(1f).testTag("backend.roster"),contentPadding=PaddingValues(bottom=12.dp)) {
            items(visible,key={it.id}) { bot ->
                // The connection already heads the roster; repeating it on every row is noise.
                BackendRosterRow(bot.name,MessagePreview.plain(bot.preview.ifBlank { bot.description }),bot.group,
                    if(bot.group) "Group · ${bot.members.size}" else if(state.sample) bot.description else "",bot.timestamp,
                    Modifier.testTag("backend.bot.${bot.id}"),onClick={onOpen(bot)})
            }
            if(visible.isEmpty()) item { Text(if(search.isNotBlank()) "No matching conversations" else "No bots returned by this host. Refresh or create one where supported.",style=CompanionType.Caption,modifier=Modifier.padding(CompanionSpace.Page)) }
        }
    }
}

/** Host-backed chat management. Null on runtimes that cannot rename, pin or delete chats. */
class ThreadRosterActions(val rename:(AgentThread,String)->Unit,val pin:(AgentThread,Boolean)->Unit,val delete:(AgentThread)->Unit)

@OptIn(ExperimentalLayoutApi::class,ExperimentalMaterial3Api::class)
@Composable
fun BackendThreadRoster(state: BackendWorkspaceState,onOpen:(AgentThread)->Unit,searchVisible:Boolean=false,actions:ThreadRosterActions?=null) {
    var search by remember { mutableStateOf("") }
    var menuFor by remember { mutableStateOf<String?>(null) }
    var renaming by remember { mutableStateOf<AgentThread?>(null) }
    var deleting by remember { mutableStateOf<AgentThread?>(null) }
    var filter by remember { mutableStateOf("All") }
    val visible=state.threads.filter { thread ->
        (when(filter) { "Unread" -> thread.unreadCount>0; "Rooms" -> thread.group; "Archived" -> thread.archived; else -> !thread.archived }) &&
            "${thread.title} ${thread.preview} ${state.bots.find { bot->bot.id==thread.botId }?.name}".contains(search,true)
    }.sortedByDescending { it.pinned }
    Column(Modifier.fillMaxSize()) {
        if(searchVisible) SearchField(search,{search=it},"Search chats",Modifier.padding(horizontal=CompanionSpace.Page,vertical=4.dp).testTag("backend.thread.search"))
        FlowRow(Modifier.fillMaxWidth().padding(horizontal=CompanionSpace.Page),horizontalArrangement=Arrangement.spacedBy(20.dp)) {
            listOf("All","Unread","Rooms","Archived").forEach { value ->
                val count=when(value) { "All" -> state.threads.count { !it.archived }; "Unread" -> state.threads.count { it.unreadCount>0 }; "Rooms" -> state.threads.count { it.group }; else -> 0 }
                RosterTab(if(value=="Archived") value else "$value $count",filter==value,{filter=value},Modifier.testTag("backend.thread.filter.${value.lowercase()}"))
            }
        }
        Hairline()
        LazyColumn(Modifier.weight(1f).testTag("backend.threads"),contentPadding=PaddingValues(bottom=12.dp)) {
            listOf(true,false).forEach { pinned ->
                val section=visible.filter { it.pinned==pinned }
                if(section.isNotEmpty()) {
                    item(key="section:$pinned") {
                        Text(if(pinned) "Pinned" else "Recent",style=CompanionType.Caption.copy(fontWeight=FontWeight.SemiBold),modifier=Modifier.fillMaxWidth().padding(horizontal=CompanionSpace.Page,vertical=16.dp))
                        Hairline()
                    }
                    items(section,key={it.id}) { thread ->
                        val bot=state.bots.find {it.id==thread.botId}
                        val manageable=actions!=null && !thread.group
                        Box {
                            BackendRosterRow(thread.title,MessagePreview.plain(thread.preview.ifBlank {bot?.preview.orEmpty()}),thread.group,"",thread.timestamp,
                                Modifier.testTag("backend.thread.${thread.id}"),unreadCount=thread.unreadCount,messageCount=thread.messageCount,onClick={onOpen(thread)},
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
            if(visible.isEmpty()) item { Text(if(state.threads.isEmpty()) "Open a bot to start a conversation, then return here to browse its chats." else "No matching conversations",style=CompanionType.Caption,modifier=Modifier.padding(CompanionSpace.Page)) }
        }
    }
    renaming?.let { thread -> RenameThreadSheet(thread,{ title -> actions?.rename(thread,title); renaming=null },{ renaming=null }) }
    deleting?.let { thread ->
        AlertDialog(onDismissRequest={ deleting=null },containerColor=CompanionColor.VoidElevated,modifier=Modifier.testTag("backend.delete.dialog"),
            title={ Text("Delete this chat?") },
            text={ Text("\u201c${thread.title}\u201d and its messages will be deleted from ${state.connection?.name ?: "this host"}. This can\u2019t be undone.",style=CompanionType.Body) },
            confirmButton={ TextButton(onClick={ actions?.delete(thread); deleting=null },modifier=Modifier.heightIn(min=48.dp).testTag("backend.delete.confirm")) {
                Text("Delete",color=CompanionColor.Danger) } },
            dismissButton={ TextButton(onClick={ deleting=null },modifier=Modifier.heightIn(min=48.dp).testTag("backend.delete.cancel")) { Text("Cancel") } })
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

@Composable
private fun RosterTab(label:String,active:Boolean,onClick:()->Unit,modifier:Modifier=Modifier) {
    val ink=CompanionColor.Text
    Box(modifier.heightIn(min=48.dp).drawBehind { if(active) drawLine(ink,Offset(0f,size.height-1.dp.toPx()),Offset(size.width,size.height-1.dp.toPx()),2.dp.toPx()) }
        .clickable(role=Role.Tab,onClick=onClick).semantics { selected=active }.padding(vertical=14.dp),contentAlignment=Alignment.Center) {
        Text(label,style=CompanionType.Secondary.copy(fontWeight=FontWeight.Medium),color=if(active) CompanionColor.Text else CompanionColor.TextDim)
    }
}

/** Full-width editorial row. Meta moves below the title when text grows. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun BackendRosterRow(title:String,preview:String,group:Boolean,host:String,stamp:String,
    modifier:Modifier=Modifier,unreadCount:Int=0,messageCount:Int=0,onClick:()->Unit,onLongClick:(()->Unit)?=null) {
    val largeText=LocalDensity.current.fontScale>=1.3f
    Row(modifier.fillMaxWidth().heightIn(min=66.dp)
        .then(if(onLongClick==null) Modifier.clickable(role=Role.Button,onClick=onClick)
            else Modifier.combinedClickable(role=Role.Button,onClick=onClick,onLongClick=onLongClick,onLongClickLabel="Chat actions"))
        .semantics { stateDescription=if(unreadCount>0) "Unread, $unreadCount new" else "Read" }
        .padding(horizontal=CompanionSpace.Page,vertical=14.dp),verticalAlignment=Alignment.Top,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
        val shape=LocalCompanionTokens.current.shapes.shape(8.dp)
        Box(Modifier.size(32.dp).background(CompanionColor.VoidSurface,shape).border(1.dp,CompanionColor.Line,shape),contentAlignment=Alignment.Center) {
            if(group) StudioSymbol("groups",color=CompanionColor.Text) else Text(title.take(1).uppercase(),style=CompanionType.RowTitle)
        }
        Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(3.dp)) {
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                Text(title,style=CompanionType.RowTitle.copy(fontWeight=if(unreadCount>0) FontWeight.Bold else FontWeight.SemiBold),modifier=Modifier.weight(1f,fill=false))
                if(unreadCount>0) Box(Modifier.size(7.dp).background(CompanionColor.Signal,CircleShape))
                if(!largeText && host.isNotBlank()) { Spacer(Modifier.weight(1f));Text(host,style=CompanionType.Meta,color=CompanionColor.TextDim) }
            }
            if(largeText && host.isNotBlank()) Text(host,style=CompanionType.Meta,color=CompanionColor.TextDim)
            if(host.isNotBlank() && !largeText) Row(horizontalArrangement=Arrangement.spacedBy(8.dp),verticalAlignment=Alignment.Top) {
                Text(preview,style=CompanionType.Secondary,color=if(unreadCount>0) CompanionColor.Text else CompanionColor.TextDim,modifier=Modifier.weight(1f))
                if(stamp.isNotBlank()) Text(stamp,style=CompanionType.Meta,color=CompanionColor.TextDim)
            } else {
                if(preview.isNotBlank()) Text(preview,style=CompanionType.Secondary,color=if(unreadCount>0) CompanionColor.Text else CompanionColor.TextDim)
                if(largeText) Row(horizontalArrangement=Arrangement.spacedBy(8.dp),verticalAlignment=Alignment.CenterVertically) { RosterMeta(stamp,unreadCount,messageCount) }
            }
        }
        if(!largeText && host.isBlank()) Column(horizontalAlignment=Alignment.End,verticalArrangement=Arrangement.spacedBy(4.dp)) { RosterMeta(stamp,unreadCount,messageCount) }
    }
    Hairline()
}

@Composable
private fun RosterMeta(stamp:String,unreadCount:Int,messageCount:Int) {
    if(stamp.isNotBlank()) Text(stamp,style=CompanionType.Meta,color=CompanionColor.TextDim)
    if(unreadCount>0) Text("$unreadCount new",style=CompanionType.Caption.copy(fontWeight=FontWeight.SemiBold),color=CompanionColor.Signal,
        modifier=Modifier.background(CompanionColor.SignalDim,CircleShape).padding(horizontal=8.dp,vertical=2.dp))
    else if(messageCount>0) Text("$messageCount msgs",style=CompanionType.Meta,color=CompanionColor.TextDim)
}
