package app.hermes.companion

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import app.companion.backend.*
import app.hermes.companion.backend.*
import app.hermes.companion.design.CompanionTheme
import app.hermes.companion.model.ChatMessage
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.annotation.*
import java.io.File

@RunWith(org.robolectric.RobolectricTestRunner::class)
@Config(sdk=[31],application=android.app.Application::class,qualifiers="w360dp-h720dp-night-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CompanionPrototypeRenderTest {
    @get:Rule val compose=createAndroidComposeRule<ComponentActivity>()
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private val c=BackendCoordinator(scope,PrototypeTestStore(),BackendFactory {_,_,_->error("Render test must not dial a host")})
    @After fun close() {c.close();scope.cancel()}
    /** performScrollTo fails when the node is already fully visible (no Scroll action on the parent). */
    private fun SemanticsNodeInteraction.scrollToIfPossible(): SemanticsNodeInteraction {
        return try {
            performScrollTo()
        } catch (error: AssertionError) {
            if (error.message?.contains("no parent layout with a Scroll") == true) this else throw error
        }
    }
    private fun mount() {
        c.show()
        compose.setContent { val state by c.state.collectAsState();CompanionTheme {BackendWorkspaceScreen(state,c,{}, {})} }
    }
    private fun capture(name:String) {
        compose.waitForIdle();compose.runOnIdle {
            val global=Class.forName("android.view.WindowManagerGlobal").getDeclaredMethod("getInstance").invoke(null)
            val field=global.javaClass.getDeclaredField("mViews").apply {isAccessible=true}
            @Suppress("UNCHECKED_CAST") val roots=field.get(global) as List<android.view.View>
            val view=compose.activity.window.decorView;val bitmap=Bitmap.createBitmap(view.width,view.height,Bitmap.Config.ARGB_8888);val canvas=Canvas(bitmap)
            roots.forEach {root->val pos=IntArray(2);root.getLocationOnScreen(pos);canvas.save();canvas.translate(pos[0].toFloat(),pos[1].toFloat());root.draw(canvas);canvas.restore()}
            File("/tmp/companion-prototype-$name.png").outputStream().use {bitmap.compress(Bitmap.CompressFormat.PNG,100,it)}
        }
    }
    private fun exercise(name:String,large:Boolean=false) {
        if(large) org.robolectric.RuntimeEnvironment.setFontScale(2f)
        mount();capture("$name-setup-hermes")
        compose.onNodeWithText("Sign in with a password").scrollToIfPossible().performClick()
        compose.onNodeWithTag("backend.username").scrollToIfPossible().assertHeightIsAtLeast(48.dp);capture("$name-hermes-sign-in")
        compose.onNodeWithText("Hide password sign-in").scrollToIfPossible().performClick()
        compose.onNodeWithTag("backend.kind.OPENCLAW").scrollToIfPossible().performClick();capture("$name-setup-openclaw")
        compose.onNodeWithTag("backend.token").scrollToIfPossible().assertHeightIsAtLeast(48.dp)
        compose.onNodeWithText("Use a gateway password").scrollToIfPossible().performClick()
        compose.onNodeWithTag("backend.password").scrollToIfPossible().assertHeightIsAtLeast(48.dp);capture("$name-openclaw-password")
        compose.onNodeWithText("Use a gateway token").scrollToIfPossible().performClick()
        compose.onNodeWithTag("backend.kind.CODYNC").scrollToIfPossible().performClick();capture("$name-setup-codync")
        compose.onNodeWithTag("backend.sample").scrollToIfPossible().performClick()
        compose.waitUntil(5000) {c.state.value.bots.size==6}
        compose.onNodeWithTag("navigation.bar").assertIsDisplayed();capture("$name-bots")
        compose.onNodeWithTag("backend.new").performClick();compose.onNodeWithTag("backend.new.group").performClick()
        compose.onNodeWithTag("backend.editor.create").assertIsNotEnabled()
        compose.onNodeWithTag("backend.pick.hermes:coder").scrollToIfPossible().performClick()
        compose.onNodeWithTag("backend.pick.openclaw:research").scrollToIfPossible().performClick()
        compose.onNodeWithTag("backend.editor.create").assertIsEnabled();capture("$name-group-form")
        compose.onNodeWithTag("backend.editor.create").performClick()
        compose.waitUntil(5000) {c.state.value.thread!=null}
        compose.onNodeWithTag("navigation.bar").assertDoesNotExist()
        assertEquals("Coder, Research",c.state.value.thread!!.title)
        compose.onNodeWithTag("chat.draft").assertHeightIsAtLeast(48.dp);capture("$name-group-chat")
        compose.onNodeWithTag("backend.chat.back").performClick()
        compose.onNodeWithTag("backend.bot.hermes:coder").scrollToIfPossible().performClick()
        compose.waitUntil(5000) {c.state.value.thread?.botId=="hermes:coder"}
        compose.onNodeWithTag("navigation.bar").assertDoesNotExist()
        compose.onNodeWithTag("chat.draft").performClick().performTextInput("A complete\nmultiline draft")
        listOf("chat.attach", "chat.model.chip", "chat.reasoning.chip").forEach { compose.onNodeWithTag(it).assertIsDisplayed().assertHeightIsAtLeast(48.dp) }
        compose.onNodeWithTag("chat.voice").assertDoesNotExist()
        compose.onNodeWithTag("chat.slash").assertDoesNotExist()
        capture("$name-chat-editing")
        compose.onNodeWithTag("chat.draft").performTextReplacement("/arm")
        compose.onNodeWithTag("chat.slash.bar").assertDoesNotExist()
        compose.onNodeWithTag("chat.draft").performTextReplacement("A complete\nmultiline draft")
        compose.onNodeWithTag("backend.chat.back").performClick()
        compose.onNodeWithTag("backend.bot.hermes:coder").scrollToIfPossible().performClick()
        compose.waitUntil(5000) {c.state.value.thread?.botId=="hermes:coder"}
        assertEquals("A complete\nmultiline draft",c.state.value.draft)
    }
    private fun botForm(name:String) {
        mount();compose.onNodeWithTag("backend.sample").scrollToIfPossible().performClick()
        compose.waitUntil(5000) {c.state.value.bots.size==6}
        compose.onNodeWithTag("backend.new").performClick();compose.onNodeWithTag("backend.new.bot").performClick()
        compose.onNodeWithTag("backend.editor.create").assertIsNotEnabled()
        compose.onNodeWithTag("backend.editor.name").scrollToIfPossible().performTextInput("Helper")
        compose.onNodeWithTag("backend.editor.create").assertIsEnabled();capture("$name-bot-form")
        compose.onNodeWithTag("backend.editor.create").performClick()
        compose.waitUntil(5000) {c.state.value.thread?.title=="Helper"}
        compose.onNodeWithTag("backend.chat.more").performClick()
        compose.onNodeWithTag("backend.connections").performClick()
        compose.onNodeWithText("Connected to Sample workspace").assertIsDisplayed();capture("$name-connections")
    }
    @Test fun visibleProfilesSwitchWithinConnectionAndRestoreOnlyTheirOwnDrafts() {
        mount(); compose.onNodeWithTag("backend.sample").scrollToIfPossible().performClick()
        compose.waitUntil(5000) { c.state.value.bots.size == 6 }
        compose.onNodeWithTag("context.agent").assertIsDisplayed().performClick()
        compose.onNodeWithTag("nav.profile.sheet.hermes:coder").scrollToIfPossible().performClick()
        compose.waitUntil(5000) { c.state.value.thread?.botId == "hermes:coder" && !c.state.value.loadingHistory }
        c.draft("Private coder draft")
        compose.onNodeWithTag("context.agent").performClick()
        compose.onNodeWithTag("nav.profile.sheet.hermes:coder").assertIsSelected()
        compose.onNodeWithTag("nav.profile.sheet.openclaw:research").scrollToIfPossible().performClick()
        compose.waitUntil(5000) { c.state.value.thread?.botId == "openclaw:research" && !c.state.value.loadingHistory }
        assertEquals("", c.state.value.draft)
        compose.onNodeWithTag("context.agent").performClick()
        compose.onNodeWithTag("nav.profile.sheet.hermes:coder").scrollToIfPossible().performClick()
        compose.waitUntil(5000) { c.state.value.thread?.botId == "hermes:coder" && !c.state.value.loadingHistory }
        assertEquals("Private coder draft", c.state.value.draft)
        capture("profiles-dark")
        c.draft("approval"); c.send()
        compose.waitUntil(5000) { c.state.value.busy }
        compose.onNodeWithTag("context.agent").performClick()
        compose.onNodeWithTag("nav.profile.sheet.openclaw:research").scrollToIfPossible().assertIsNotEnabled()
        compose.onNodeWithTag("nav.profile.sheet.sample-team").assertDoesNotExist()
        compose.onNodeWithText("Finish or stop the current turn before switching.").assertIsDisplayed()
    }
    @Test fun existingHermesBotsMenuOpensTheSharedConnections() {
        var opened=false
        compose.setContent { CompanionTheme {
            CompanionShell(CompanionState(origin="https://fixture.invalid",hostName="Lab",tab=MainTab.BOTS),
                onOriginChange={},onConnect={},onSelectProfile={},onTab={},onOpenSession={},onNewThread={},onCloseChat={},
                onDraftChange={},onSend={},onInterrupt={},onApproval={},onBackendConnections={opened=true},imeVisible=false)
        } }
        // Bots has no page menu any more; Connections lives in More ("Other agent apps").
        compose.onNodeWithTag("bots.options").assertDoesNotExist()
        compose.onNodeWithTag("nav.more").performClick();compose.onNodeWithTag("nav.connections").performClick();assertTrue(opened)
    }
    @Test fun darkBotFormAndConnections()=botForm("dark")
    @Test @Config(qualifiers="w360dp-h720dp-notnight-xhdpi") fun lightBotFormAndConnections()=botForm("light")
    @Test fun largeBotFormAndConnections() {org.robolectric.RuntimeEnvironment.setFontScale(2f);botForm("large")}
    @Test fun darkScreensAndOpenForms()=exercise("dark")
    @Test @Config(qualifiers="w360dp-h720dp-notnight-xhdpi") fun lightScreensAndOpenForms()=exercise("light")
    @Test fun largeTextReflowsThroughSetupRosterAndForms()=exercise("large",true)
}

class PrototypeTestStore:BackendStore {
    private val text=mutableMapOf<String,String>();private val chats=mutableMapOf<String,List<ChatMessage>>()
    override fun connections()=emptyList<AgentConnection>()
    override fun save(connection:AgentConnection) {}
    override fun forget(connection:AgentConnection) {}
    override fun credentials(connection:AgentConnection)=AgentCredentials(ByteArray(32))
    override fun credentials(connection:AgentConnection,credentials:AgentCredentials) {}
    override fun draft(owner:String,thread:String)=text["$owner/$thread/draft"].orEmpty()
    override fun draft(owner:String,thread:String,value:String) {text["$owner/$thread/draft"]=value}
    override fun pending(owner:String,thread:String)=text["$owner/$thread/pending"]
    override fun pending(owner:String,thread:String,operation:String?) {if(operation==null) text.remove("$owner/$thread/pending") else text["$owner/$thread/pending"]=operation}
    override fun history(owner:String,thread:String)=chats["$owner/$thread"].orEmpty()
    override fun history(owner:String,thread:String,messages:List<ChatMessage>) {chats["$owner/$thread"]=messages}
}
