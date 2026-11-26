package app.hermes.companion

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import app.hermes.companion.console.AgentConsoleScreen
import app.hermes.companion.design.CompanionTheme
import app.hermes.companion.model.*
import app.hermes.companion.reminders.RemindersScreen
import app.hermes.companion.review.CodeReviewScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The classic shell has no page menus and no Refresh buttons, so every former action must stay
 * reachable: pull-to-refresh (and TalkBack's "Refresh" action), labelled long-press menus, the header "+".
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = android.app.Application::class, qualifiers = "w360dp-h780dp-notnight-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ClassicShellActionsTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val origin = "https://fixture.invalid"
    private fun bot(profile: String, hidden: Boolean = false) = NativeBot(BotOwner(origin, profile), profile, preview = "hello", hidden = hidden, updatedAt = 1_788_868_800_000)
    private val kept = "Couldn’t refresh. Showing the last saved list."

    private fun refreshAction(tag: String) =
        rule.onNodeWithTag(tag).fetchSemanticsNode().config[SemanticsActions.CustomActions].firstOrNull { it.label == "Refresh" }

    // ---- Bots ----

    private var refreshed = 0
    private var opened: NativeBot? = null
    private var editRequestHandled = 0

    private fun mountBots(bots: List<NativeBot>, groups: List<NativeGroup> = emptyList(), editRequest: String? = null) {
        rule.setContent { CompanionTheme {
            BotsScreen(BotModeState(owner = BotOwner(origin, "ash"), bots = bots, groups = groups), "Lab", onRefresh = { refreshed++ },
                onOpenBot = { opened = it }, onSaveBot = { _, _ -> }, onCreateGroup = { _, _ -> }, onOpenGroup = {}, onCloseGroup = {},
                onDraft = {}, onSend = {}, onReply = {}, onMention = {}, onRename = {}, onStop = {}, onDisband = {}, onApprove = { _, _ -> },
                onRetry = {}, onRecover = {}, onSchedules = {}, onGateways = {},
                editRequest = editRequest, onEditRequestHandled = { editRequestHandled++ })
        } }
    }

    @Test fun botsRefreshesBySwipingDownAndByTheAccessibilityAction() {
        mountBots(listOf(bot("coder"), bot("ash")))
        rule.onNodeWithTag("bots.refresh").performTouchInput { swipeDown() }
        rule.waitForIdle()
        assertEquals(1, refreshed)
        val action = refreshAction("bots.refresh")
        assertTrue("TalkBack needs a Refresh action on the roster", action != null)
        rule.runOnIdle { action!!.action() }
        assertEquals(2, refreshed)
    }

    @Test fun botLongPressShowsEditBotWithoutOpeningTheBotAndEditOpensTheEditor() {
        mountBots(listOf(bot("coder")))
        rule.onNodeWithTag("bots.open.coder")
            .assert(SemanticsMatcher("long-press labelled Bot actions") { it.config.getOrNull(SemanticsActions.OnLongClick)?.label == "Bot actions" })
        rule.onNodeWithTag("bots.edit.coder").assertDoesNotExist()
        rule.onNodeWithTag("bots.open.coder").performTouchInput { longClick() }
        rule.onNodeWithTag("bots.edit.coder").assertIsDisplayed()
        assertEquals("Long-press must not open the bot", null, opened)
        rule.onNodeWithTag("bots.edit.coder").performClick()
        rule.onNodeWithTag("bots.editor.sheet").assertIsDisplayed()
        assertEquals(null, opened)
    }

    @Test fun tappingABotStillOpensIt() {
        val coder = bot("coder")
        mountBots(listOf(coder))
        rule.onNodeWithTag("bots.open.coder").performClick()
        assertEquals(coder, opened)
        rule.onNodeWithTag("bots.edit.coder").assertDoesNotExist()
    }

    @Test fun noFilterChipsAppearWhenThereIsNothingToFilter() {
        mountBots(listOf(bot("coder"), bot("ash")))
        rule.onNodeWithTag("bots.filter.hidden").assertDoesNotExist()
        rule.onNodeWithTag("bots.filter.all").assertDoesNotExist()
    }

    @Test fun hiddenChipListsHiddenBotsSeparately() {
        mountBots(listOf(bot("coder"), bot("secret", hidden = true)))
        rule.onNodeWithTag("bots.filter.hidden").assertIsDisplayed()
        rule.onNodeWithTag("bots.open.secret").assertDoesNotExist()
        rule.onNodeWithTag("bots.filter.hidden").performClick()
        rule.onNodeWithTag("bots.open.secret").assertIsDisplayed()
        rule.onNodeWithTag("bots.open.coder").assertDoesNotExist()
    }

    @Test fun whenEveryBotIsHiddenAllSaysSoInsteadOfOfferingTheFirstBot() {
        mountBots(listOf(bot("secret", hidden = true)))
        rule.onNodeWithText("All bots are hidden").assertIsDisplayed()
        rule.onNodeWithText("No bots yet").assertDoesNotExist()
        rule.onNodeWithText("New bot").assertDoesNotExist()
        rule.onNodeWithText("Show hidden bots").performClick()
        rule.onNodeWithTag("bots.open.secret").assertIsDisplayed()
    }

    @Test fun hiddenFilterKeepsItsEmptyStateEvenWhenGroupsExist() {
        val group = NativeGroup("g1", "Launch team", listOf(NativeGroupMember("m1", "coder", "@coder", "coder")), "host", 1)
        mountBots(listOf(bot("coder"), bot("secret", hidden = true)), groups = listOf(group))
        rule.onNodeWithTag("bots.filter.hidden").performClick()
        rule.onNodeWithTag("bots.open.secret").assertIsDisplayed()
        // A search that matches nothing under Hidden still explains itself, though a group exists.
        rule.onNodeWithTag("bots.search.toggle").performClick()
        rule.onNodeWithTag("bots.search").performTextInput("zzzz")
        rule.onNodeWithText("No matches").assertIsDisplayed()
    }

    @Test fun anEditRequestOpensThatBotsEditorOnce() {
        mountBots(listOf(bot("coder"), bot("ash")), editRequest = "ash")
        rule.waitForIdle()
        rule.onNodeWithTag("bots.editor.sheet").assertIsDisplayed()
        assertEquals(1, editRequestHandled)
    }

    // ---- Schedules ----

    private var cronRefreshed = 0
    private fun mountSchedules(jobs: List<CronJob>, loading: Boolean = false, error: String? = null) {
        rule.setContent { CompanionTheme {
            RemindersScreen(jobs, loading, { cronRefreshed++ }, {}, { _, _ -> }, error = error)
        } }
    }
    private val job = CronJob("daily", "Daily summary", scheduleDisplay = "Every weekday at 09:00")

    @Test fun schedulesPullToRefreshWorksWhenPopulatedAndWhenEmpty() {
        mountSchedules(listOf(job))
        rule.onNodeWithTag("reminders.refresh").performTouchInput { swipeDown() }
        rule.waitForIdle()
        assertEquals(1, cronRefreshed)
        rule.runOnIdle { refreshAction("reminders.refresh")!!.action() }
        assertEquals(2, cronRefreshed)
    }

    @Test fun anEmptyScheduleListCanStillBeRefreshed() {
        mountSchedules(emptyList())
        rule.onNodeWithTag("reminders.empty").assertIsDisplayed()
        rule.runOnIdle { refreshAction("reminders.refresh")!!.action() }
        assertEquals(1, cronRefreshed)
    }

    @Test fun aFailedScheduleRefreshKeepsTheListAndShowsAnErrorLine() {
        mountSchedules(listOf(job), error = kept)
        rule.onNodeWithTag("reminders.job.daily").assertIsDisplayed()
        rule.onNodeWithTag("reminders.error").assertIsDisplayed()
        rule.onNodeWithText(kept).assertIsDisplayed()
        rule.onNodeWithTag("reminders.empty").assertDoesNotExist()
    }

    @Test fun aFailedFirstLoadIsNotPresentedAsNoSchedules() {
        mountSchedules(emptyList(), error = "Couldn’t load schedules.")
        rule.onNodeWithTag("reminders.failed").assertIsDisplayed()
        rule.onNodeWithText("No schedules yet").assertDoesNotExist()
    }

    // ---- Code review ----

    private var gitRefreshed = 0
    private fun mountReview(status: GitStatus?, loading: Boolean = false, error: String? = null) {
        rule.setContent { CompanionTheme {
            CodeReviewScreen(status, null, null, loading, { gitRefreshed++ }, {}, {}, { _, _ -> }, {}, error = error)
        } }
    }
    private val dirty = GitStatus(branch = "main", modifiedFiles = listOf("A.kt"))

    @Test fun reviewPullToRefreshWorksWhenPopulatedAndWhenClean() {
        mountReview(dirty)
        rule.onNodeWithTag("review.refresh").performTouchInput { swipeDown() }
        rule.waitForIdle()
        assertEquals(1, gitRefreshed)
        rule.runOnIdle { refreshAction("review.refresh")!!.action() }
        assertEquals(2, gitRefreshed)
    }

    @Test fun aCleanTreeCanStillBeRefreshed() {
        mountReview(GitStatus(branch = "main"))
        rule.onNodeWithTag("review.empty").assertIsDisplayed()
        rule.runOnIdle { refreshAction("review.refresh")!!.action() }
        assertEquals(1, gitRefreshed)
    }

    @Test fun aFailedReviewRefreshKeepsTheFilesAndShowsAnErrorLine() {
        mountReview(dirty, error = kept)
        rule.onNodeWithText("A.kt").assertIsDisplayed()
        rule.onNodeWithTag("review.error").assertIsDisplayed()
        rule.onNodeWithText(kept).assertIsDisplayed()
        rule.onNodeWithTag("review.empty").assertDoesNotExist()
    }

    @Test fun aFailedFirstReadIsNotPresentedAsNoChanges() {
        mountReview(null, error = "Couldn’t read changes from the host.")
        rule.onNodeWithTag("review.failed").assertIsDisplayed()
        rule.onNodeWithText("No changes to review").assertDoesNotExist()
    }

    // ---- Coding sessions ----

    private var agentRefreshed = 0
    private var newRequested = mutableListOf<Boolean>()
    private fun mountConsole(sessions: List<AgentSession>, newOpen: Boolean = false, error: String? = null, sessionsLoading: Boolean = false) {
        rule.setContent { CompanionTheme {
            AgentConsoleScreen(sessions, listOf(AgentTool("codex", "Codex", "CO", true)), tmux = true, defaultCwd = "/work",
                sessionsLoading = sessionsLoading, toolsLoading = false, starting = false, newOpen = newOpen, openSession = null,
                pane = AgentPane(), paneLoading = false, cols = 100, input = "", error = error,
                onRefresh = { agentRefreshed++ }, onToggleNew = { newRequested += it }, onStart = { _, _, _, _ -> },
                onOpen = {}, onClose = {}, onInput = {}, onSendText = { _, _ -> }, onKey = {}, onKill = {}, onForget = {}, onCols = {},
                quickShell = { androidx.compose.material3.Text("quick shell", modifier = androidx.compose.ui.Modifier.testTag("fixture.shell")) })
        } }
    }
    private val session = AgentSession("s1", "codex", cwd = "/work/app", title = "Review layouts", status = "running", updatedAtEpochMs = 1_788_868_800_000)

    @Test fun consolePullToRefreshWorksWhenPopulatedAndWhenEmpty() {
        mountConsole(listOf(session))
        rule.onNodeWithTag("agents.refresh").performTouchInput { swipeDown() }
        rule.waitForIdle()
        assertEquals(1, agentRefreshed)
        rule.runOnIdle { refreshAction("agents.refresh")!!.action() }
        assertEquals(2, agentRefreshed)
    }

    @Test fun anEmptyConsoleOffersNewSessionAndCanStillBeRefreshed() {
        mountConsole(emptyList())
        rule.onNodeWithTag("agents.empty").assertIsDisplayed()
        rule.runOnIdle { refreshAction("agents.refresh")!!.action() }
        assertEquals(1, agentRefreshed)
        rule.onNodeWithTag("empty.action").performClick()
        assertEquals(listOf(true), newRequested)
    }

    @Test fun aFailedConsoleRefreshKeepsTheSessionsAndShowsTheErrorLine() {
        mountConsole(listOf(session), error = kept)
        rule.onNodeWithTag("agents.row.s1").assertIsDisplayed()
        rule.onNodeWithTag("agents.error").assertIsDisplayed()
        rule.onNodeWithText(kept).assertIsDisplayed()
    }

    @Test fun requestingANewSessionFromTheShellSegmentSwitchesToSessions() {
        var newOpen by mutableStateOf(false)
        rule.setContent { CompanionTheme {
            AgentConsoleScreen(listOf(session), emptyList(), tmux = true, defaultCwd = "/work", sessionsLoading = false, toolsLoading = false,
                starting = false, newOpen = newOpen, openSession = null, pane = AgentPane(), paneLoading = false, cols = 100, input = "",
                error = null, onRefresh = {}, onToggleNew = { newOpen = it }, onStart = { _, _, _, _ -> }, onOpen = {}, onClose = {},
                onInput = {}, onSendText = { _, _ -> }, onKey = {}, onKill = {}, onForget = {}, onCols = {},
                quickShell = { androidx.compose.material3.Text("quick shell", modifier = androidx.compose.ui.Modifier.testTag("fixture.shell")) })
        } }
        rule.onNodeWithTag("agents.segment.shell").performClick()
        rule.onNodeWithTag("fixture.shell").assertIsDisplayed()
        rule.onNodeWithTag("agents.row.s1").assertDoesNotExist()
        // The header "+" (new session) lands here as newOpen = true: the screen leaves Shell for Sessions.
        newOpen = true
        rule.waitForIdle()
        rule.onNodeWithTag("fixture.shell").assertDoesNotExist()
        rule.onNodeWithTag("agents.row.s1").assertIsDisplayed()
        assertTrue(newOpen)
    }

    // ---- Chat options: Edit bot ----

    private val profiles = listOf(ProfileRef("coder", "Coder", "C"))
    private fun chatState(profile: String = "coder") = CompanionState(origin = origin, hostName = "Lab", activeProfileId = "coder", profiles = profiles,
        tab = MainTab.THREADS, openSessionId = "one", openSessionRef = SessionRef("one", profile, "Ship it", 0),
        sessions = listOf(SessionRef("one", profile, "Ship it", 0)),
        botMode = BotModeState(owner = BotOwner(origin, "coder"), bots = listOf(bot("coder"))))

    @Test fun aBotsChatMenuOffersEditBotAndOpensTheEditor() {
        var screen by mutableStateOf(chatState())
        rule.setContent { CompanionTheme {
            CompanionShell(screen, onOriginChange = {}, onConnect = {}, onSelectProfile = {}, onTab = { screen = screen.copy(tab = it) },
                onOpenSession = {}, onNewThread = {}, onCloseChat = { screen = screen.copy(openSessionId = null, openSessionRef = null) },
                onDraftChange = {}, onSend = {}, onInterrupt = {}, onApproval = {}, imeVisible = false)
        } }
        rule.onNodeWithTag("header.options").performClick()
        rule.onNodeWithTag("header.editbot").assertIsDisplayed().performClick()
        rule.waitForIdle()
        // The chat closes, the Bots tab opens and that bot's editor appears.
        assertEquals(MainTab.BOTS, screen.tab)
        rule.onNodeWithTag("bots.editor.sheet").assertIsDisplayed()
    }

    @Test fun aChatWithNoMatchingBotHasNoEditBotItem() {
        var screen by mutableStateOf(chatState(profile = "someone-else"))
        rule.setContent { CompanionTheme {
            CompanionShell(screen, onOriginChange = {}, onConnect = {}, onSelectProfile = {}, onTab = {}, onOpenSession = {}, onNewThread = {},
                onCloseChat = {}, onDraftChange = {}, onSend = {}, onInterrupt = {}, onApproval = {}, imeVisible = false)
        } }
        rule.onNodeWithTag("header.options").performClick()
        rule.onNodeWithTag("header.editbot").assertDoesNotExist()
        assertFalse(screen.openSessionId == null)
    }
}
