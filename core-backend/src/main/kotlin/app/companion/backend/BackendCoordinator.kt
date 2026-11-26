package app.companion.backend

import app.companion.backend.codync.CodyncPairing
import app.hermes.companion.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.util.UUID

fun interface BackendFactory { fun create(connection: AgentConnection, credentials: AgentCredentials, pairing: CodyncPairing?): AgentBackend }

data class BackendWorkspaceState(val visible: Boolean=false,val runtime: AgentRuntime=AgentRuntime.HERMES,
    val endpoint: String="",val name: String="",val token: String="",val password: String="",val username: String="",
    val connecting: Boolean=false,val connection: AgentConnection?=null,val connections: List<AgentConnection> = emptyList(),
    val capabilities: AgentCapabilities=AgentCapabilities(chat=false),val bots: List<AgentBot> = emptyList(),
    val thread: AgentThread?=null,val threads: List<AgentThread> = emptyList(),val messages: List<ChatMessage> = emptyList(),val draft: String="",val busy: Boolean=false,
    val approval: ApprovalPrompt?=null,val approvalBusy: Boolean=false,val error: String?=null,val sample: Boolean=false,
    val loadingHistory: Boolean=false,val uncertain: Boolean=false,val creationUncertain: Boolean=false,val section: String="Bots",
    val selectedBotId: String?=null,
    /** The host could not be reached on connect or refresh. Action errors (rename, create, …) never set it. */
    val unreachable: Boolean=false) {
    override fun toString() = "BackendWorkspaceState(runtime=$runtime, connecting=$connecting, visible=$visible)"
}

/** Each operation captures the connection and selection epoch. A retired socket cannot repaint another host. */
class BackendCoordinator(private val scope: CoroutineScope,private val store: BackendStore,private val factory: BackendFactory,
    private val onForget: (AgentConnection) -> Unit = {}) {
    private val mutable=MutableStateFlow(BackendWorkspaceState(connections=store.connections()))
    val state=mutable.asStateFlow()
    private var backend: AgentBackend?=null
    private var connectionEpoch=0L
    private var selectionEpoch=0L
    private var work: Job?=null
    /**
     * Turns are keyed by thread and outlive navigation: leaving a chat keeps collecting into the
     * stored history, so returning shows the finished answer. Only Stop, delete or retiring the
     * connection cancels one. Every write stays fenced by [connectionEpoch].
     */
    private val turns=mutableMapOf<String,Job>()
    private val parkedApprovals=mutableMapOf<String,ApprovalPrompt>()
    private fun running(threadId: String)=synchronized(turns) { turns[threadId]?.isActive==true }
    private fun shows(epoch: Long,threadId: String)=epoch==connectionEpoch && state.value.thread?.id==threadId
    fun show() { mutable.update { it.copy(visible=true,connections=store.connections()) } }
    fun restore(): Boolean {
        val saved=store.connections().find { it.owner==store.active() } ?: return false
        openConnection(saved); return true
    }
    fun hide() { store.active(null); mutable.update { it.copy(visible=false) } }
    fun select(runtime: AgentRuntime) { retire(); mutable.value=BackendWorkspaceState(visible=true,runtime=runtime,connections=store.connections()) }
    fun endpoint(value: String) { mutable.update { it.copy(endpoint=value,error=null) } }
    fun name(value: String) { mutable.update { it.copy(name=value) } }
    fun token(value: String) { mutable.update { it.copy(token=value) } }
    fun password(value: String) { mutable.update { it.copy(password=value) } }
    fun username(value: String) { mutable.update { it.copy(username=value) } }
    fun section(value: String) {
        if(state.value.thread!=null) { selectionEpoch++;work?.cancel();mutable.update { it.copy(thread=null,busy=false,approval=null) } }
        mutable.update { it.copy(section=value) }
        if(value=="Chats") {
            val api=backend ?: return; val epoch=connectionEpoch; val bots=state.value.bots
            scope.launch { try {
                val threads=bots.flatMap { api.threads(it) }
                if(epoch==connectionEpoch) mutable.update { it.copy(threads=threads.distinctBy { t->t.id },unreachable=false) }
            } catch(e: CancellationException) { throw e } catch(e: Exception) { if(epoch==connectionEpoch) mutable.update { it.copy(error=e.message,unreachable=true) } } }
        }
    }
    fun draft(value: String) {
        val st=state.value
        st.connection?.let { connection -> st.thread?.let { store.draft(connection.owner,it.id,value) } }
        mutable.update { it.copy(draft=value) }
    }
    fun sample() { connectBackend(SampleBackend(),true) }
    fun connect() {
        val st=state.value
        try {
            val pair=if(st.runtime==AgentRuntime.CODYNC) CodyncPairing.parse(st.endpoint) else null
            val connection=pair?.connection ?: AgentConnection.create(st.runtime,st.endpoint,st.name.ifBlank { st.runtime.label })
            val saved=store.credentials(connection)
            val secret=AgentCredentials(saved.seed,st.token.ifBlank { saved.token },st.password.ifBlank { saved.password },if(st.token.isNotBlank() || st.password.isNotBlank()) "" else saved.deviceToken,st.username.ifBlank { saved.username })
            store.credentials(connection,secret)
            connectBackend(factory.create(connection,secret,pair),false)
        } catch(e: Exception) { mutable.update { it.copy(error=e.message ?: "Check this connection.",connecting=false) } }
    }
    fun openConnection(connection: AgentConnection) {
        retire()
        mutable.update { it.copy(visible=true,runtime=connection.runtime,endpoint=connection.endpoint,name=connection.name,token="",password="",error=null) }
        connectBackend(factory.create(connection,store.credentials(connection),null),false)
    }
    private fun connectBackend(next: AgentBackend,sample: Boolean) {
        retire(); backend=next; val epoch=connectionEpoch
        mutable.update { it.copy(visible=true,connecting=true,error=null,connection=null,bots=emptyList(),thread=null,selectedBotId=null,messages=emptyList(),draft="",sample=sample,busy=false,approval=null,unreachable=false) }
        work=scope.launch {
            try {
                val hello=next.connect(); val bots=next.bots()
                if(epoch!=connectionEpoch) return@launch
                val connection=next.connection.copy(name=hello.name)
                if(!sample) { store.save(connection); store.active(connection.owner) }
                mutable.update { it.copy(connecting=false,connection=connection,connections=store.connections(),capabilities=hello.capabilities,
                    bots=bots,token="",password="",endpoint=if(connection.runtime==AgentRuntime.CODYNC) "" else connection.endpoint,section="Bots") }
            } catch(e: CancellationException) { throw e }
            catch(e: Exception) { if(epoch==connectionEpoch) mutable.update { it.copy(connecting=false,error=e.message ?: "Could not connect.",unreachable=true) } }
        }
    }
    fun open(bot: AgentBot) {
        val api=backend ?: return; val connection=state.value.connection ?: return
        selectionEpoch++; val selection=selectionEpoch; val epoch=connectionEpoch
        work?.cancel()
        mutable.update { it.copy(selectedBotId=bot.id.takeUnless { bot.group },busy=false,approval=null,error=null,loadingHistory=true) }
        work=scope.launch {
            try {
                val thread=api.open(bot)
                if(epoch!=connectionEpoch || selection!=selectionEpoch) return@launch
                val live=running(thread.id)
                mutable.update { it.copy(thread=thread,selectedBotId=thread.botId.takeUnless { thread.group },messages=store.history(connection.owner,thread.id),draft=store.draft(connection.owner,thread.id),uncertain=store.pending(connection.owner,thread.id)!=null,
                    busy=live,approval=if(live) parkedApprovals[thread.id] else null) }
                // A turn still running in the background owns this thread's history until it ends.
                if(live) return@launch
                val fresh=api.history(thread)
                val pending=store.pending(connection.owner,thread.id)
                val history=fresh+store.history(connection.owner,thread.id).filter { it.id==pending && fresh.none { row->row.id==it.id } }
                if(epoch!=connectionEpoch || selection!=selectionEpoch) return@launch
                store.history(connection.owner,thread.id,history)
                mutable.update { it.copy(messages=history,approval=it.approval ?: api.pendingApproval(thread)) }
            } catch(e: CancellationException) { throw e }
            catch(e: Exception) { if(epoch==connectionEpoch && selection==selectionEpoch) mutable.update { it.copy(error=e.message) } }
            finally { if(epoch==connectionEpoch && selection==selectionEpoch) mutable.update { it.copy(loadingHistory=false) } }
        }
    }
    fun openThread(thread: AgentThread) {
        val api=backend ?: return; val connection=state.value.connection ?: return
        selectionEpoch++; val selection=selectionEpoch; val epoch=connectionEpoch
        work?.cancel()
        val live=running(thread.id)
        mutable.update { it.copy(thread=thread,selectedBotId=thread.botId.takeUnless { thread.group },messages=store.history(connection.owner,thread.id),draft=store.draft(connection.owner,thread.id),
            busy=live,approval=if(live) parkedApprovals[thread.id] else null,error=null,loadingHistory=!live,uncertain=store.pending(connection.owner,thread.id)!=null) }
        // A turn still running in the background owns this thread's history until it ends.
        if(live) return
        work=scope.launch { try {
            val fresh=api.history(thread)
                val pending=store.pending(connection.owner,thread.id)
                val history=fresh+store.history(connection.owner,thread.id).filter { it.id==pending && fresh.none { row->row.id==it.id } }
            if(epoch==connectionEpoch && selection==selectionEpoch) { store.history(connection.owner,thread.id,history); mutable.update { it.copy(messages=history,approval=it.approval ?: api.pendingApproval(thread)) } }
        } catch(e: CancellationException) { throw e } catch(e: Exception) { if(epoch==connectionEpoch && selection==selectionEpoch) mutable.update { it.copy(error=e.message) } }
            finally { if(epoch==connectionEpoch && selection==selectionEpoch) mutable.update { it.copy(loadingHistory=false) } } }
    }
    /** Leaving a chat never cancels its turn; the turn keeps writing to the stored history. */
    fun back() { selectionEpoch++; work?.cancel(); mutable.update { it.copy(thread=null,busy=false,approval=null,error=null,loadingHistory=false,section="Bots") }; refresh() }
    fun refresh() {
        val api=backend ?: return; val epoch=connectionEpoch
        scope.launch { try { val bots=api.bots(); if(epoch==connectionEpoch) mutable.update { it.copy(bots=bots,error=null,creationUncertain=false,unreachable=false) } }
            catch(e: CancellationException) { throw e } catch(e: Exception) { if(epoch==connectionEpoch) mutable.update { it.copy(error=e.message,unreachable=true) } } }
    }
    fun send() {
        val st=state.value; val thread=st.thread ?: return; val connection=st.connection ?: return; val api=backend ?: return
        val text=st.draft.trim(); if(st.busy || st.uncertain || st.loadingHistory || text.isEmpty() || running(thread.id)) return
        if(!st.capabilities.chat) { mutable.update { it.copy(error="This host did not grant chat access.") }; return }
        val operation=UUID.randomUUID().toString(); val epoch=connectionEpoch
        store.pending(connection.owner,thread.id,operation)
        val outgoing=ChatMessage(operation,MessageRole.USER,text,delivery=MessageDelivery.SENDING)
        var history=st.messages+outgoing
        store.history(connection.owner,thread.id,history)
        mutable.update { it.copy(busy=true,draft="",error=null,messages=it.messages+outgoing) }; store.draft(connection.owner,thread.id,"")
        // Writes the turn's history to the store and, only while this thread is on screen, to the UI.
        fun publish(update: (BackendWorkspaceState) -> BackendWorkspaceState = { it }) {
            if(epoch!=connectionEpoch) return
            store.history(connection.owner,thread.id,history)
            if(shows(epoch,thread.id)) mutable.update { update(it.copy(messages=history)) }
        }
        val job=scope.launch(start=CoroutineStart.LAZY) {
            var admitted=false
            try {
                api.send(thread,text,operation).collect { event ->
                    if(epoch!=connectionEpoch) return@collect
                    when(event) {
                        is AgentEvent.Message -> {
                            if(event.message.id==operation && event.message.delivery==MessageDelivery.SENT) { admitted=true; store.pending(connection.owner,thread.id,null) }
                            history=if(history.any { it.id==event.message.id }) history.map { if(it.id==event.message.id) event.message else it } else history+event.message
                            publish()
                        }
                        is AgentEvent.Approval -> {
                            parkedApprovals[thread.id]=event.prompt
                            if(shows(epoch,thread.id)) mutable.update { it.copy(approval=event.prompt) }
                        }
                        AgentEvent.Complete -> {
                            history=history.map { m -> m.copy(streaming=false,toolRunning=false) }
                            parkedApprovals.remove(thread.id)
                            publish { it.copy(busy=false) }
                        }
                    }
                }
            } catch(e: CancellationException) {
                // Stop (or delete) ends the turn; leave no row looking live in the saved history.
                history=history.map { m -> m.copy(streaming=false,toolRunning=false) }
                publish { it.copy(busy=false) }
                throw e
            } catch(e: Exception) {
                if(epoch==connectionEpoch) {
                    val rejected=e is BackendRejected && !admitted
                    if(rejected) store.pending(connection.owner,thread.id,null)
                    history=history.map { m -> if(m.id==operation && !admitted) m.copy(delivery=if(rejected) MessageDelivery.FAILED else MessageDelivery.UNCERTAIN) else m.copy(streaming=false,toolRunning=false) }
                    publish { it.copy(error=e.message,busy=false,uncertain=!admitted && !rejected) }
                }
            } finally {
                parkedApprovals.remove(thread.id)
                val self=coroutineContext[Job]
                synchronized(turns) { if(turns[thread.id]===self) turns.remove(thread.id) }
                if(shows(epoch,thread.id)) mutable.update { it.copy(busy=false) }
            }
        }
        synchronized(turns) { turns[thread.id]=job }
        job.start()
    }
    /** Explicit Stop: ask the host to interrupt, then cancel this thread's turn. */
    fun interrupt() {
        val st=state.value; val thread=st.thread ?: return; val api=backend ?: return; val epoch=connectionEpoch
        scope.launch { try {
                api.interrupt(thread)
                if(epoch==connectionEpoch) {
                    synchronized(turns) { turns[thread.id] }?.cancel()
                    parkedApprovals.remove(thread.id)
                    if(shows(epoch,thread.id)) mutable.update { it.copy(busy=false,approval=null) }
                }
            }
            catch(e: CancellationException) { throw e } catch(e: Exception) { if(shows(epoch,thread.id)) mutable.update { it.copy(error=e.message) } } }
    }
    fun approve(choice: String) {
        val st=state.value; val thread=st.thread ?: return; val prompt=st.approval ?: return; val api=backend ?: return; val epoch=connectionEpoch; val selection=selectionEpoch
        if(st.approvalBusy) return
        mutable.update { it.copy(approvalBusy=true) }
        scope.launch { try { api.approve(thread,prompt.requestId,choice); if(parkedApprovals[thread.id]?.requestId==prompt.requestId) parkedApprovals.remove(thread.id)
                if(epoch==connectionEpoch && selection==selectionEpoch) mutable.update { it.copy(approval=null) } }
            catch(e: CancellationException) { throw e } catch(e: Exception) { if(epoch==connectionEpoch && selection==selectionEpoch) mutable.update { it.copy(error=e.message) } }
            finally { if(epoch==connectionEpoch && selection==selectionEpoch) mutable.update { it.copy(approvalBusy=false) } } }
    }
    fun checkHistory() { state.value.thread?.let(::openThread) }
    fun retryMessage(id: String) {
        val row=state.value.messages.find { it.id==id } ?: return
        if(row.delivery==MessageDelivery.UNCERTAIN || state.value.uncertain) checkHistory() else draft(row.text)
    }
    fun acknowledgeUncertain() {
        val st=state.value; val connection=st.connection ?: return; val thread=st.thread ?: return
        store.pending(connection.owner,thread.id,null); mutable.update { it.copy(uncertain=false) }
    }
    fun create(name: String,description: String,agent: String,members: List<AgentBot>,done: () -> Unit) {
        val api=backend ?: return; val epoch=connectionEpoch
        if(state.value.busy || state.value.creationUncertain) return
        mutable.update { it.copy(busy=true,error=null) }
        scope.launch { try {
            val bot=if(members.isEmpty()) api.createBot(name,description,agent) else api.createGroup(name,members)
            if(epoch==connectionEpoch) { mutable.update { it.copy(bots=it.bots.filterNot { b -> b.id==bot.id }+bot,busy=false) }; done(); open(bot) }
        } catch(e: CancellationException) { throw e } catch(e: Exception) { if(epoch==connectionEpoch) mutable.update { it.copy(error=if(e is java.io.IOException && e !is BackendRejected) "Creation outcome is unconfirmed. Close this form and refresh the roster before trying again." else e.message,
                busy=false,creationUncertain=e is java.io.IOException && e !is BackendRejected) } } }
    }
    private fun threadActionsAllowed(): Boolean {
        if(state.value.capabilities.threadActions) return true
        mutable.update { it.copy(error="This host does not support managing chats here.") }
        return false
    }
    /** Starts a fresh conversation with [bot] where the host supports more than one chat per bot. */
    fun newThread(bot: AgentBot) {
        val api=backend ?: return; val connection=state.value.connection ?: return
        if(bot.group || !threadActionsAllowed()) return
        selectionEpoch++; val selection=selectionEpoch; val epoch=connectionEpoch
        work?.cancel()
        mutable.update { it.copy(selectedBotId=bot.id,busy=false,approval=null,error=null,loadingHistory=true) }
        work=scope.launch { try {
            val thread=api.newThread(bot)
            if(epoch!=connectionEpoch || selection!=selectionEpoch) return@launch
            mutable.update { it.copy(thread=thread,selectedBotId=thread.botId,messages=emptyList(),draft=store.draft(connection.owner,thread.id),uncertain=false,
                threads=listOf(thread)+it.threads.filterNot { t -> t.id==thread.id }) }
        } catch(e: CancellationException) { throw e } catch(e: Exception) { if(epoch==connectionEpoch && selection==selectionEpoch) mutable.update { it.copy(error=e.message ?: "Could not start a new chat.") } }
            finally { if(epoch==connectionEpoch && selection==selectionEpoch) mutable.update { it.copy(loadingHistory=false) } } }
    }
    private fun replaceThread(updated: AgentThread)=mutable.update { st -> st.copy(threads=st.threads.map { if(it.id==updated.id) updated else it },
        thread=st.thread?.let { if(it.id==updated.id) updated else it }) }
    fun renameThread(thread: AgentThread,title: String) {
        val api=backend ?: return; val name=title.trim()
        if(name.isEmpty() || thread.group || !threadActionsAllowed()) return
        val epoch=connectionEpoch
        scope.launch { try { val renamed=api.rename(thread,name); if(epoch==connectionEpoch) replaceThread(renamed.copy(title=renamed.title.ifBlank { name })) }
            catch(e: CancellationException) { throw e } catch(e: Exception) { if(epoch==connectionEpoch) mutable.update { it.copy(error=e.message ?: "Could not rename this chat.") } } }
    }
    fun pinThread(thread: AgentThread,pinned: Boolean) {
        val api=backend ?: return
        if(thread.group || !threadActionsAllowed()) return
        val epoch=connectionEpoch
        scope.launch { try { val updated=api.pin(thread,pinned); if(epoch==connectionEpoch) replaceThread(updated) }
            catch(e: CancellationException) { throw e } catch(e: Exception) { if(epoch==connectionEpoch) mutable.update { it.copy(error=e.message ?: "Could not update this chat.") } } }
    }
    /** Deletes on the host first; local history, draft and any running turn go only after it succeeds. */
    fun deleteThread(thread: AgentThread) {
        val api=backend ?: return; val connection=state.value.connection ?: return
        if(thread.group || !threadActionsAllowed()) return
        val epoch=connectionEpoch
        scope.launch { try {
            api.delete(thread)
            if(epoch!=connectionEpoch) return@launch
            synchronized(turns) { turns.remove(thread.id) }?.cancel()
            parkedApprovals.remove(thread.id)
            store.history(connection.owner,thread.id,emptyList()); store.draft(connection.owner,thread.id,""); store.pending(connection.owner,thread.id,null)
            val open=state.value.thread?.id==thread.id
            if(open) { selectionEpoch++; work?.cancel() }
            mutable.update { st -> st.copy(threads=st.threads.filterNot { it.id==thread.id },
                thread=if(open) null else st.thread, messages=if(open) emptyList() else st.messages,
                busy=if(open) false else st.busy, approval=if(open) null else st.approval) }
        } catch(e: CancellationException) { throw e } catch(e: Exception) { if(epoch==connectionEpoch) mutable.update { it.copy(error=e.message ?: "Could not delete this chat.") } } }
    }
    fun disconnect() { store.active(null); retire(); mutable.value=BackendWorkspaceState(visible=true,connections=store.connections(),runtime=state.value.runtime) }
    fun forget(connection: AgentConnection) {
        if(state.value.connection?.owner==connection.owner || backend?.connection?.owner==connection.owner) disconnect()
        onForget(connection)
        store.forget(connection)
        mutable.update { it.copy(connections=store.connections()) }
    }
    fun close() { retire() }
    private fun retire() {
        connectionEpoch++; selectionEpoch++; work?.cancel()
        synchronized(turns) { turns.values.toList().also { turns.clear() } }.forEach { it.cancel() }
        parkedApprovals.clear(); backend?.close(); backend=null
    }
}
