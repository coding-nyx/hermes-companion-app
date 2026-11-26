package app.companion.backend

import app.hermes.companion.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class BackendCoordinatorTest {
    @Test fun forgetRetiresAnInFlightConnectionBeforeCleaningUpItsSession() = runTest {
        val ready=CompletableDeferred<Unit>();val store=MemoryStore();var closed=false;var cleaned=false
        val fake=object:FakeBackend() {
            override suspend fun connect():AgentHandshake = withContext(NonCancellable) { ready.await();super.connect() }
            override fun close() {closed=true}
        }
        store.save(fake.connection)
        val c=BackendCoordinator(backgroundScope,store,BackendFactory {_,_,_->fake},onForget={
            assertTrue(closed);cleaned=true
        })
        c.openConnection(fake.connection);runCurrent();assertTrue(c.state.value.connecting)
        c.forget(fake.connection)
        assertTrue(cleaned);assertFalse(c.state.value.connecting)
        ready.complete(Unit);runCurrent()
        assertNull(c.state.value.connection);assertTrue(store.connections().isEmpty())
        c.close()
    }
    @Test fun forgetRunsCleanupForActiveAndSavedConnectionsBeforeRemovingTheVaultEntry() = runTest {
        for(active in listOf(false,true)) {
            val store=MemoryStore();var closed=false;val forgotten=mutableListOf<AgentConnection>()
            val fake=object:FakeBackend() { override fun close() {closed=true} }
            store.save(fake.connection)
            val c=BackendCoordinator(backgroundScope,store,BackendFactory {_,_,_->fake},onForget={ connection ->
                assertTrue(store.connections().contains(connection))
                if(active) assertTrue(closed)
                forgotten+=connection
            })
            if(active) { c.openConnection(fake.connection);runCurrent() }
            c.forget(fake.connection)
            assertEquals(listOf(fake.connection),forgotten)
            assertTrue(store.connections().isEmpty());assertTrue(c.state.value.connections.isEmpty())
            assertNull(c.state.value.connection)
            c.close()
        }
    }
    @Test fun individualBotRemainsSelectedAcrossWorkspaceSections() = runTest {
        val fake=FakeBackend()
        val c=BackendCoordinator(backgroundScope,MemoryStore(),BackendFactory {_,_,_->fake})
        c.openConnection(fake.connection);runCurrent()
        assertNull(c.state.value.selectedBotId)
        val bot=fake.bots().single()
        c.open(bot);runCurrent();c.back();runCurrent()
        assertNull(c.state.value.thread);assertEquals(bot.id,c.state.value.selectedBotId)
        for(section in listOf("Bots","Chats","Voice")) {
            c.open(bot);runCurrent();c.section(section);runCurrent()
            assertEquals(section,c.state.value.section)
            assertNull(c.state.value.thread);assertEquals(bot.id,c.state.value.selectedBotId)
        }
        c.close()
    }
    @Test fun openingIndividualThreadSelectsItsExactBot() = runTest {
        val fake=FakeBackend()
        val c=BackendCoordinator(backgroundScope,MemoryStore(),BackendFactory {_,_,_->fake})
        c.openConnection(fake.connection);runCurrent();c.open(fake.bots().single());runCurrent()
        val thread=AgentThread("another-session","another-profile","Another conversation")
        c.openThread(thread);runCurrent()
        assertEquals(thread,c.state.value.thread);assertEquals(thread.botId,c.state.value.selectedBotId)
        c.back();runCurrent()
        assertNull(c.state.value.thread);assertEquals(thread.botId,c.state.value.selectedBotId)
        c.close()
    }
    @Test fun selectingGroupClearsThePreviouslySelectedIndividualBot() = runTest {
        for(openThread in listOf(false,true)) {
            val c=BackendCoordinator(backgroundScope,MemoryStore(),BackendFactory {_,_,_->error("Sample never connects to a live host")})
            c.sample();runCurrent()
            val bot=c.state.value.bots.first { !it.group }
            c.open(bot);runCurrent();assertEquals(bot.id,c.state.value.selectedBotId)
            val group=c.state.value.bots.first { it.group }
            if(openThread) c.openThread(AgentThread(group.id,group.id,group.name,group=true)) else c.open(group)
            assertNull(c.state.value.selectedBotId)
            runCurrent();assertTrue(requireNotNull(c.state.value.thread).group)
            c.back();runCurrent();assertNull(c.state.value.selectedBotId)
            c.close()
        }
    }
    @Test fun changingConnectionClearsSelectedBotBeforeHandshakeCompletes() = runTest {
        val ready=CompletableDeferred<Unit>()
        val a=FakeBackend("a")
        val b=object:FakeBackend("b") {
            override suspend fun connect():AgentHandshake { ready.await();return super.connect() }
        }
        val c=BackendCoordinator(backgroundScope,MemoryStore(),BackendFactory {connection,_,_->if(connection.id=="a") a else b})
        c.openConnection(a.connection);runCurrent();c.open(a.bots().single());runCurrent()
        assertEquals("a",c.state.value.selectedBotId)
        c.openConnection(b.connection)
        assertNull(c.state.value.selectedBotId);assertNull(c.state.value.connection)
        runCurrent();assertTrue(c.state.value.connecting);assertNull(c.state.value.selectedBotId)
        ready.complete(Unit);runCurrent()
        assertEquals("b",c.state.value.connection?.id);assertNull(c.state.value.selectedBotId)
        c.close()
    }
    @Test fun unknownDeliveryIsDurableAndNeverReplayedOnReconnect() = runTest {
        val store=MemoryStore();var sends=0
        val fake=object: FakeBackend() { override fun send(thread:AgentThread,text:String,operation:String)=flow<AgentEvent> { sends++;throw IOException("Connection lost") } }
        val c=BackendCoordinator(backgroundScope,store,BackendFactory {_,_,_->fake})
        c.openConnection(fake.connection);runCurrent();c.open(fake.bots().single());runCurrent()
        c.draft("preserve this outgoing message");c.send();runCurrent()
        assertTrue(c.state.value.uncertain);assertEquals(1,sends)
        assertEquals(MessageDelivery.UNCERTAIN,store.history(fake.connection.owner,"native-session").single().delivery)
        c.send();runCurrent();assertEquals(1,sends)
        c.disconnect();c.openConnection(fake.connection);runCurrent();c.open(fake.bots().single());runCurrent()
        assertTrue(c.state.value.uncertain);assertEquals(1,sends)
    }
    @Test fun retiredConnectionCannotPublishLateRosterAndDraftsAreHostScoped() = runTest {
        val store=MemoryStore();val late=CompletableDeferred<List<AgentBot>>()
        val a=object:FakeBackend("a") { override suspend fun bots()=withContext(NonCancellable) {late.await()} }
        val b=FakeBackend("b")
        val c=BackendCoordinator(backgroundScope,store,BackendFactory {conn,_,_->if(conn.id=="a") a else b})
        c.openConnection(a.connection);runCurrent();c.openConnection(b.connection);runCurrent();late.complete(listOf(AgentBot("wrong","Wrong host")));runCurrent()
        assertEquals("b",c.state.value.connection?.id);assertEquals("Bot b",c.state.value.bots.single().name)
        c.open(b.bots().single());runCurrent();c.draft("only B")
        assertEquals("only B",store.draft(b.connection.owner,"native-session"));assertEquals("",store.draft(a.connection.owner,"native-session"))
    }
    @Test fun explicitRejectionAllowsReviewWithoutDeclaringAnUncertainSend() = runTest {
        val store=MemoryStore()
        val fake=object:FakeBackend() { override fun send(thread:AgentThread,text:String,operation:String)=flow<AgentEvent> {throw BackendRejected("denied","Not allowed")} }
        val c=BackendCoordinator(backgroundScope,store,BackendFactory {_,_,_->fake})
        c.openConnection(fake.connection);runCurrent();c.open(fake.bots().single());runCurrent();c.draft("hello");c.send();runCurrent()
        assertFalse(c.state.value.uncertain);assertNull(store.pending(fake.connection.owner,"native-session"))
        assertEquals(MessageDelivery.FAILED,c.state.value.messages.single().delivery)
    }
    @Test fun historyLoadingCannotRaceAndOverwriteAnOutgoingTurn() = runTest {
        val history=CompletableDeferred<List<ChatMessage>>();var sends=0
        val fake=object:FakeBackend() {
            override suspend fun history(thread:AgentThread)=history.await()
            override fun send(thread:AgentThread,text:String,operation:String)=flow<AgentEvent> {sends++}
        }
        val c=BackendCoordinator(backgroundScope,MemoryStore(),BackendFactory {_,_,_->fake})
        c.openConnection(fake.connection);runCurrent();c.open(fake.bots().single());runCurrent()
        assertTrue(c.state.value.loadingHistory);c.draft("keep this draft");c.send();runCurrent();assertEquals(0,sends)
        history.complete(emptyList());runCurrent();assertFalse(c.state.value.loadingHistory);assertEquals("keep this draft",c.state.value.draft)
    }
    @Test fun sampleApprovalUsesTheSameExplicitDecisionFlowWithoutARealCommand() = runTest {
        val sample=SampleBackend();val thread=sample.open(sample.bots().first());var requested=false
        sample.send(thread,"Review an approval","sample-operation").collect { event ->
            if(event is AgentEvent.Approval) {requested=true;sample.approve(thread,event.prompt.requestId,"deny")}
        }
        assertTrue(requested);sample.close()
    }
    @Test fun launchApprovalLoadsThroughBothOpenPathsAndStaysResolvedAfterReopening() = runTest {
        for(openThread in listOf(false,true)) {
            val c=BackendCoordinator(backgroundScope,MemoryStore(),BackendFactory {_,_,_->error("Sample never connects to a live host")})
            c.sample();runCurrent()
            val launch=c.state.value.bots.single { it.id=="sample-team" }
            if(openThread) c.openThread(AgentThread(launch.id,launch.id,launch.name,group=true)) else c.open(launch)
            runCurrent()
            val thread=requireNotNull(c.state.value.thread)
            val prompt=requireNotNull(c.state.value.approval)
            assertEquals("sample-launch-approval",prompt.requestId)
            assertEquals("Sample review · no command will run",prompt.command)
            val message=c.state.value.messages.single { it.id=="sample-approval-user" }
            assertEquals("Run the approval check.",message.text)
            assertEquals(MessageRole.USER,message.role)
            assertEquals(MessageDelivery.SENT,message.delivery)
            c.approve(if(openThread) "once" else "deny");runCurrent()
            assertNull(c.state.value.approval)
            assertFalse(c.state.value.approvalBusy)
            c.back();runCurrent();c.openThread(thread);runCurrent()
            assertNull(c.state.value.approval)
            assertEquals(1,c.state.value.messages.count { it.id=="sample-approval-user" })
            c.open(c.state.value.bots.first { !it.group });runCurrent()
            assertNull(c.state.value.approval)
            assertFalse(c.state.value.messages.any { it.id=="sample-approval-user" })
            c.close()
        }
    }
    @Test fun blankGroupNameIsDerivedAndMixedRuntimeSampleStaysLocal() = runTest {
        val sample=SampleBackend();val selected=sample.bots().filterNot {it.group}.take(3)
        val group=sample.createGroup("",selected)
        assertEquals("Coder, Research, Reviewer",group.name);assertEquals(3,group.members.size)
        assertTrue(sample.connection.endpoint.endsWith("sample.invalid"))
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class BackendReachabilityTest {
    @Test fun refreshFailureMarksTheHostUnreachableEvenWithCachedBotsAndRecoveryClearsIt() = runTest {
        var down=false
        val fake=object:FakeBackend() { override suspend fun bots()=if(down) throw IOException("Host unreachable") else super.bots() }
        val c=BackendCoordinator(backgroundScope,MemoryStore(),BackendFactory {_,_,_->fake})
        c.openConnection(fake.connection);runCurrent()
        assertFalse(c.state.value.unreachable)
        down=true;c.refresh();runCurrent()
        assertTrue(c.state.value.unreachable);assertEquals(1,c.state.value.bots.size)
        down=false;c.refresh();runCurrent()
        assertFalse(c.state.value.unreachable)
        c.close()
    }
    @Test fun actionErrorsLeaveReachabilityAlone() = runTest {
        val fake=object:FakeBackend() {
            override suspend fun connect()=AgentHandshake(connection.name,AgentCapabilities(threadActions=true))
            override suspend fun rename(thread:AgentThread,title:String):AgentThread=throw BackendRejected("forbidden","Rename not allowed")
        }
        val c=BackendCoordinator(backgroundScope,MemoryStore(),BackendFactory {_,_,_->fake})
        c.openConnection(fake.connection);runCurrent()
        c.renameThread(AgentThread("t",fake.connection.id,"Chat"),"New");runCurrent()
        assertNotNull(c.state.value.error);assertFalse(c.state.value.unreachable)
        c.close()
    }
    @Test fun failedConnectIsUnreachable() = runTest {
        val fake=object:FakeBackend() { override suspend fun connect():AgentHandshake=throw IOException("timeout") }
        val c=BackendCoordinator(backgroundScope,MemoryStore(),BackendFactory {_,_,_->fake})
        c.openConnection(fake.connection);runCurrent()
        assertTrue(c.state.value.unreachable)
        c.close()
    }
}

open class FakeBackend(id:String="test"):AgentBackend {
    override val connection=AgentConnection(id,AgentRuntime.OPENCLAW,id,"http://127.0.0.1")
    override suspend fun connect()=AgentHandshake(connection.name,AgentCapabilities())
    override suspend fun bots()=listOf(AgentBot(connection.id,"Bot ${connection.id}"))
    override suspend fun threads(bot:AgentBot)=listOf(AgentThread("native-session",bot.id,bot.name))
    override suspend fun open(bot:AgentBot)=threads(bot).single()
    override suspend fun history(thread:AgentThread)=emptyList<ChatMessage>()
    override fun send(thread:AgentThread,text:String,operation:String)=flow<AgentEvent> {emit(AgentEvent.Complete)}
    override suspend fun interrupt(thread:AgentThread) {}
    override suspend fun approve(thread:AgentThread,request:String,decision:String) {}
    override fun close() {}
}

class MemoryStore:BackendStore {
    private val hosts=linkedMapOf<String,AgentConnection>();private val values=mutableMapOf<String,String>();private val cache=mutableMapOf<String,List<ChatMessage>>()
    private var selected:String?=null
    override fun active()=selected
    override fun active(owner:String?) {selected=owner}
    override fun connections()=hosts.values.toList()
    override fun save(connection:AgentConnection) {hosts[connection.owner]=connection}
    override fun forget(connection:AgentConnection) {hosts.remove(connection.owner)}
    override fun credentials(connection:AgentConnection)=AgentCredentials(ByteArray(32) {1})
    override fun credentials(connection:AgentConnection,credentials:AgentCredentials) {}
    override fun draft(owner:String,thread:String)=values["$owner|$thread|draft"].orEmpty()
    override fun draft(owner:String,thread:String,text:String) {values["$owner|$thread|draft"]=text}
    override fun history(owner:String,thread:String)=cache["$owner|$thread"].orEmpty()
    override fun history(owner:String,thread:String,messages:List<ChatMessage>) {cache["$owner|$thread"]=messages}
    override fun pending(owner:String,thread:String)=values["$owner|$thread|pending"]
    override fun pending(owner:String,thread:String,operation:String?) {if(operation==null) values.remove("$owner|$thread|pending") else values["$owner|$thread|pending"]=operation}
}
