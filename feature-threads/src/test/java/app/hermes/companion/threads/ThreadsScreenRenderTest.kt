package app.hermes.companion.threads

import androidx.compose.ui.test.onNodeWithContentDescription

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertTextContains
import app.hermes.companion.design.CompanionTheme
import app.hermes.companion.domain.SessionLists
import app.hermes.companion.domain.ThreadSort
import app.hermes.companion.model.SessionRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], qualifiers = "w360dp-h720dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ThreadsScreenRenderTest {
    @Test fun canonicalBotNamesAreSearchableAndOpeningKeepsTheOriginalSessionIdentity() {
        val canonical = SessionRef("canonical", "research", "Bot Chat", now)
        var opened: SessionRef? = null
        rule.setContent { CompanionTheme { ThreadsScreen(sessions = listOf(canonical),
            displayTitle = { "Research bot" }, onOpen = { opened = it }, nowMs = now) } }
        rule.onNodeWithText("Research bot").assertIsDisplayed()
        rule.onNodeWithTag("threads.row.canonical").performClick()
        assertEquals(canonical, opened)
        openSearch()
        rule.onNodeWithTag("threads.filter").performTextInput("Research bot")
        rule.onNodeWithTag("threads.row.canonical").assertIsDisplayed()
    }
    @Test fun conversationFailureRemainsRecoverableBelowTheRoomList() {
        var retries = 0
        val rooms = (1..8).map { app.hermes.companion.model.RoomRef("room-$it", "Planning room $it") }
        rule.setContent { CompanionTheme { ThreadsScreen(sessions = emptyList(), rooms = rooms,
            error = "Connection interrupted", onRetry = { retries++ }, nowMs = now) } }
        rule.onNodeWithTag("threads.rail").performScrollToNode(hasTestTag("threads.failed"))
        rule.onNodeWithTag("fetch.retry").assertIsDisplayed().performClick()
        assertEquals(1, retries)
    }

    @Test fun roomLongPressAsksBeforeDeletingAndCancelKeepsTheRoom() {
        val room = app.hermes.companion.model.RoomRef("room-1", "Launch team")
        var deleted: app.hermes.companion.model.RoomRef? = null
        var opened = 0
        rule.setContent { CompanionTheme { ThreadsScreen(sessions = rows, rooms = listOf(room), nowMs = now,
            onOpenRoom = { opened++ }, onDeleteRoom = { deleted = it }) } }
        // Long-press shows the actions menu only; nothing is deleted and the room is not opened.
        longPress("threads.room.${room.id}")
        assertEquals(null, deleted); assertEquals(0, opened)
        rule.onNodeWithTag("threads.room.delete.request.${room.id}").assertIsDisplayed().performClick()
        // Choosing Delete room asks first.
        assertEquals(null, deleted)
        rule.onNodeWithTag("threads.delete.room").assertIsDisplayed()
        rule.onNodeWithText("Delete this room?").assertIsDisplayed()
        // Cancel keeps the room and clears the question.
        rule.onNodeWithTag("threads.delete.cancel.room").performClick()
        assertEquals(null, deleted)
        rule.onNodeWithTag("threads.delete.room").assertDoesNotExist()
        rule.onNodeWithTag("threads.room.${room.id}").assertIsDisplayed()
        // Asking again and confirming deletes exactly that room.
        longPress("threads.room.${room.id}")
        rule.onNodeWithTag("threads.room.delete.request.${room.id}").performClick()
        rule.onNodeWithTag("threads.delete.confirm.room").performClick()
        assertEquals(room, deleted)
        rule.onNodeWithTag("threads.delete.room").assertDoesNotExist()
    }

    @Test fun roomActionsAreLabelledForTalkBack() {
        val room = app.hermes.companion.model.RoomRef("room-1", "Launch team")
        rule.setContent { CompanionTheme { ThreadsScreen(sessions = rows, rooms = listOf(room), nowMs = now) } }
        rule.onNodeWithTag("threads.room.${room.id}")
            .assert(SemanticsMatcher("long-press labelled Room actions") { it.config.getOrNull(SemanticsActions.OnLongClick)?.label == "Room actions" })
    }

    @Test fun manyRoomsDoNotPushTheConversationListOutsideItsViewport() {
        val rooms = (1..8).map { app.hermes.companion.model.RoomRef("room-$it", "Planning room $it") }
        rule.setContent { CompanionTheme { ThreadsScreen(sessions = rows, rooms = rooms, nowMs = now) } }
        rule.onNodeWithTag("threads.rail").performScrollToNode(hasTestTag("threads.row.fresh"))
        rule.onNodeWithTag("threads.row.fresh").assertIsDisplayed()
        rule.onNodeWithTag("threads.new").assertIsDisplayed()
    }

    @Test
    fun nativeHostKeepsNewThreadWithoutOfferingUnsupportedRoomCreation() {
        rule.setContent {
            CompanionTheme { ThreadsScreen(sessions = emptyList(), roomsAvailable = false) }
        }
        rule.mainClock.advanceTimeBy(500)
        capture("chat-list-empty-primary-action")
        rule.onNodeWithTag("threads.new").assertIsDisplayed()
        rule.onNodeWithContentDescription("New chat").assertIsDisplayed()
        rule.onNodeWithTag("threads.newroom").assertDoesNotExist()
        rule.onNodeWithTag("threads.options").assertDoesNotExist()
    }
    @Test fun newChatIsPrimaryAndRoomsAreAnExplicitSecondaryAction() {
        var chats = 0
        var rooms = 0
        rule.setContent { CompanionTheme { ThreadsScreen(sessions = rows,
            onNew = { chats++ }, onNewRoom = { rooms++ }) } }
        rule.onNodeWithTag("threads.newroom").assertDoesNotExist()
        val action = rule.onNodeWithTag("threads.new").fetchSemanticsNode().boundsInRoot
        val chips = rule.onNodeWithTag("threads.sort").fetchSemanticsNode().boundsInRoot
        assertTrue("New chat belongs in the top toolbar", action.bottom <= chips.top)
        // With rooms available, "+" offers both; nothing is created until one is chosen.
        rule.onNodeWithTag("threads.new").performClick()
        assertEquals(0, rooms); assertEquals(0, chats)
        rule.onNodeWithText("New agent room").assertIsDisplayed().performClick()
        assertEquals(1, rooms); assertEquals(0, chats)
        rule.onNodeWithTag("threads.newroom").assertDoesNotExist()
        rule.onNodeWithTag("threads.new").performClick()
        rule.onNodeWithTag("threads.new.chat").performClick()
        assertEquals(1, chats); assertEquals(1, rooms)
        capture("chat-list-primary-action")
    }

    @Test fun finalConversationScrollsClearOfTheNewChatButton() {
        val many = (1..20).map { row("chat-$it", "Conversation $it", now - it * hour) }
        rule.setContent { CompanionTheme { ThreadsScreen(sessions = many) } }
        val viewport = rule.onNodeWithTag("threads.list").fetchSemanticsNode().boundsInRoot
        val rail = rule.onNodeWithTag("threads.rail").fetchSemanticsNode().boundsInRoot
        assertEquals("The conversation list uses the remaining viewport without an action footer",
            viewport.bottom, rail.bottom, 1f)
        rule.onNodeWithTag("threads.rail").performScrollToNode(hasTestTag("threads.row.chat-20"))
        rule.onNodeWithTag("threads.row.chat-20").assertIsDisplayed()
        val last = rule.onNodeWithTag("threads.row.chat-20").fetchSemanticsNode().boundsInRoot
        val action = rule.onNodeWithTag("threads.new").fetchSemanticsNode().boundsInRoot
        assertTrue("The final conversation is fully visible", last.bottom <= rail.bottom)
        assertTrue("New chat must stay above the scroll viewport", action.bottom <= rail.top)
        capture("chat-list-toolbar-action-scroll-clearance")
    }

    private fun capture(name: String) {
        rule.waitForIdle()
        val view = rule.activity.window.decorView
        val bitmap = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
        rule.runOnIdle { view.draw(android.graphics.Canvas(bitmap)) }
        val file = java.io.File("build/reports/threads-render/$name.png")
        file.parentFile?.mkdirs()
        file.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        if (name in setOf("chat-list-light", "chat-list-dark")) assertPixelGolden(name, bitmap)
        bitmap.recycle()
    }
    @Test fun recoveringAnUnsentDraftIsSeparateFromCreatingAThread() {
        var resumed = 0
        var created = 0
        rule.setContent { CompanionTheme { ThreadsScreen(sessions = emptyList(), roomsAvailable = false,
            hasLocalDraft = true, onResumeLocalDraft = { resumed++ }, onNew = { created++ }) } }
        assertEquals(0, resumed); assertEquals(0, created)
        rule.onNodeWithTag("threads.resumeDraft").assertIsDisplayed().performClick()
        assertEquals(1, resumed); assertEquals(0, created)
        rule.onNodeWithTag("threads.new").performClick()
        assertEquals(1, created)
    }
    @Test fun emptySearchOffersOneTapRecoveryWithoutCreatingAChat() {
        var created = 0
        rule.setContent { CompanionTheme { ThreadsScreen(sessions = rows, onNew = { created++ }, nowMs = now) } }
        openSearch()
        rule.onNodeWithTag("threads.filter").performTextInput("no matching phrase")
        rule.onNodeWithTag("threads.nomatch").assertIsDisplayed()
        rule.onNodeWithContentDescription("Clear search").performClick()
        assertEquals(3, tagsWithPrefix("threads.row.").size)
        assertEquals(0, created)
    }

    @Test fun telegramFilterIsVisibleAndCanBeClearedFromEmptyResults() {
        rule.setContent { CompanionTheme { ThreadsScreen(sessions = rows.filter { it.source.isBlank() }, nowMs = now) } }
        rule.onNodeWithTag("threads.sort.menu").performClick()
        rule.onNodeWithTag("threads.filter.telegram").performClick()
        rule.onNodeWithTag("threads.sort.menu").assertTextContains("Telegram only", substring = true)
        rule.onNodeWithTag("threads.nomatch").assertIsDisplayed()
        rule.onNodeWithTag("fetch.retry").performClick()
        assertEquals(2, tagsWithPrefix("threads.row.").size)
    }

    @Test fun conversationActionsAreDiscoverableAndNeverDeleteOnOpen() {
        var opened = 0
        var requested: SessionRef? = null
        var confirmed = 0
        val session = rows.first()
        rule.setContent { CompanionTheme {
            ThreadsScreen(sessions = listOf(session), onOpen = { opened++ },
                onDeleteRequest = { requested = it }, onConfirmDelete = { confirmed++ }, nowMs = now)
        } }
        // Long-press opens the actions; it neither opens the chat nor deletes it.
        longPress("threads.row.${session.id}")
        assertEquals(0, opened)
        assertEquals(null, requested)
        rule.onNodeWithTag("threads.delete.request.${session.id}").performClick()
        assertEquals(session, requested)
        assertEquals(0, confirmed)
    }

    @Test fun scheduledRunsAreHiddenByDefaultAndOneTapAway() {
        val cron = (1..5).map { rows.first().copy(id = "cron-$it", title = "mogsme-checkin $it", source = "cron") }
        rule.setContent { CompanionTheme { ThreadsScreen(sessions = listOf(rows.first()) + cron, nowMs = now) } }
        rule.onNodeWithTag("threads.row.cron-1").assertDoesNotExist()
        rule.onNodeWithTag("threads.sort.menu").assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "All sources, Scheduled runs hidden"))
        rule.onNodeWithTag("threads.rail").performScrollToNode(hasTestTag("threads.scheduled.hidden"))
        rule.onNodeWithText("5 scheduled runs hidden").assertExists()
        rule.onNodeWithText("Show").performClick()
        rule.onNodeWithTag("threads.rail").performScrollToNode(hasTestTag("threads.row.cron-1"))
        rule.onNodeWithTag("threads.sort.menu").assertTextContains("scheduled", substring = true)
    }

    @Test fun onlyScheduledRunsStillOfferANewChat() {
        val cron = (1..3).map { rows.first().copy(id = "cron-$it", source = "cron") }
        rule.setContent { CompanionTheme { ThreadsScreen(sessions = cron, nowMs = now) } }
        rule.onNodeWithTag("threads.onlyScheduled").assertExists()
        rule.onNodeWithText("New chat").assertExists()
    }

    @Test fun unreadConversationHasTextStatusNotOnlyAColorStripe() {
        rule.setContent { CompanionTheme { ThreadsScreen(sessions = listOf(rows.first().copy(unread = true)), nowMs = now) } }
        rule.onNodeWithTag("threads.unread.old", useUnmergedTree = true).assertIsDisplayed().assertTextEquals("1")
        capture("chat-list-unread-state")
    }

    @Test fun suppliedPreviewAndUnreadCountReplaceTheMetadataOnlySummary() {
        val session = rows.first().copy(preview = "Ready to review the compact roster.", unread = true, unreadCount = 2)
        rule.setContent { CompanionTheme { ThreadsScreen(sessions = listOf(session), nowMs = now) } }
        rule.onNodeWithTag("threads.meta.old", useUnmergedTree = true).assertTextEquals(session.preview)
        rule.onNodeWithTag("threads.unread.old", useUnmergedTree = true).assertTextEquals("2")
    }

    @Test fun refreshFailureKeepsConversationsAndOffersRetry() {
        var retries = 0
        rule.setContent { CompanionTheme { ThreadsScreen(sessions = rows, error = "Gateway disconnected", onRetry = { retries++ }, nowMs = now) } }
        rule.onNodeWithTag("threads.refresh.error").assertIsDisplayed()
        rule.onNodeWithText("Retry").performClick()
        assertEquals(1, retries)
        rule.onNodeWithTag("threads.new").assertIsDisplayed()
    }

    @Test fun largeTextKeepsConversationActionsAndCreationReachable() {
        rule.setContent {
            val density = androidx.compose.ui.platform.LocalDensity.current
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(density.density, 2f)) {
                CompanionTheme { ThreadsScreen(sessions = listOf(rows.first().copy(title = "Review notification routing for the research assistant", unread = true)), nowMs = now) }
            }
        }
        rule.onNodeWithTag("threads.rail").performScrollToNode(hasTestTag("threads.row.old"))
        // Actions stay reachable at 2x: the row keeps its labelled long-press action.
        rule.onNodeWithTag("threads.row.old").assertIsDisplayed()
            .assert(SemanticsMatcher("long-press labelled Chat actions") { it.config.getOrNull(SemanticsActions.OnLongClick)?.label == "Chat actions" })
        rule.onNodeWithTag("threads.new").assertIsDisplayed()
        capture("chat-list-large-text")
    }

    @Test
    @Config(sdk = [31], qualifiers = "w360dp-h720dp-night-xhdpi")
    fun darkConversationListRendersPersistentCreationAndUnreadState() {
        rule.activity.actionBar?.hide()
        rule.setContent { CompanionTheme { ThreadsScreen(sessions = SessionLists.sort(rows.map { it.copy(unread = it.id == "fresh") }),
            activeProfileId = "research", onRefresh = {}, nowMs = now) } }
        rule.onNodeWithTag("threads.new").assertIsDisplayed()
        rule.onNodeWithTag("threads.unread.fresh", useUnmergedTree = true).assertIsDisplayed()
        capture("chat-list-dark")
    }

    @Test
    @Config(qualifiers = "w360dp-h720dp-notnight-xhdpi")
    fun lightConversationGolden() {
        rule.activity.actionBar?.hide()
        rule.setContent { CompanionTheme { ThreadsScreen(sessions = SessionLists.sort(rows.map { it.copy(unread = it.id == "fresh") }),
            activeProfileId = "research", onRefresh = {}, nowMs = now) } }
        rule.onNodeWithTag("threads.new").assertIsDisplayed()
        capture("chat-list-light")
    }

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    // Stamps depend on the zone and locale, so pin both (and restore them) for every test.
    private var savedZone: java.util.TimeZone? = null
    private var savedLocale: java.util.Locale? = null
    @org.junit.Before fun pinZoneAndLocale() {
        savedZone = java.util.TimeZone.getDefault(); savedLocale = java.util.Locale.getDefault()
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC")); java.util.Locale.setDefault(java.util.Locale.US)
    }
    @org.junit.After fun restoreZoneAndLocale() {
        savedZone?.let(java.util.TimeZone::setDefault); savedLocale?.let(java.util.Locale::setDefault)
    }

    private val minute = 60_000L
    private val hour = 3_600_000L
    private val day = 24 * hour
    private val now = 1_788_868_800_000L // 2026-09-08T12:00Z

    private fun row(id: String, title: String, created: Long, updated: Long = created, count: Int = 0, source: String = "") =
        SessionRef(
            id = id,
            profileId = "coder",
            title = title,
            updatedAtEpochMs = updated,
            createdAtEpochMs = created,
            messageCount = count,
            source = source,
        )

    // Deliberately out of order: the screen must not depend on host order.
    private val rows = listOf(
        row("old", "last week's archive", created = now - 6 * day, count = 3, source = "telegram"),
        row("fresh", "gateway 502 on lab", created = now - hour, updated = now - hour, count = 12),
        row("busy", "old thread, active now", created = now - day - hour, updated = now - 60_000L, count = 40),
    )

    /** Search is revealed from the toolbar's search icon, as on Bots. */
    private fun openSearch() = rule.onNodeWithTag("threads.search.toggle").performClick()

    /** Row actions are a long-press, announced as "Chat actions". */
    private fun longPress(tag: String) = rule.onNodeWithTag(tag).performTouchInput { longClick() }

    /** Pull-to-refresh offers the same action to TalkBack as a custom "Refresh" action. */
    private fun accessibilityRefresh(tag: String) {
        val action = rule.onNodeWithTag(tag).fetchSemanticsNode().config[SemanticsActions.CustomActions].first { it.label == "Refresh" }
        rule.runOnIdle { action.action() }
    }

    private fun tagsWithPrefix(prefix: String): List<String> =
        rule.onAllNodes(
            SemanticsMatcher("tag startsWith $prefix") { node ->
                node.config.getOrNull(SemanticsProperties.TestTag)?.startsWith(prefix) == true
            },
        ).fetchSemanticsNodes()
            .sortedBy { it.boundsInRoot.top }
            .map { it.config[SemanticsProperties.TestTag].removePrefix(prefix) }

    @Test
    fun createdSortGroupsByDayAndShowsCreationStamp() {
        val sorted = SessionLists.sort(rows, ThreadSort.CREATED)
        rule.setContent {
            CompanionTheme { ThreadsScreen(sessions = sorted, sort = ThreadSort.CREATED, nowMs = now) }
        }
        assertEquals(listOf("fresh", "busy", "old"), tagsWithPrefix("threads.row."))
        assertEquals(listOf("Today", "Yesterday", "This week"), tagsWithPrefix("threads.group."))
        // Today shows the clock time, earlier this week the weekday: never "1h" or an ISO date.
        // now is Tue 2026-09-08 12:00 UTC; fresh is 11:00 today, busy was created Mon 11:00.
        rule.onNodeWithTag("threads.time.fresh", useUnmergedTree = true).assertTextEquals("11:00 AM")
        rule.onNodeWithTag("threads.time.busy", useUnmergedTree = true).assertTextEquals("Mon")
        rule.onNodeWithTag("threads.meta.old", useUnmergedTree = true).assertTextEquals("3 msgs · telegram")
        assertEquals(3, tagsWithPrefix("threads.row.").size)
        rule.onNodeWithTag("threads.sort.menu").performClick()
        rule.onNodeWithTag("threads.sort.created").assertIsDisplayed()
    }

    @Test
    fun activeSortReordersAndShowsActivityStamp() {
        val sorted = SessionLists.sort(rows, ThreadSort.ACTIVE)
        rule.setContent {
            CompanionTheme { ThreadsScreen(sessions = sorted, sort = ThreadSort.ACTIVE, nowMs = now) }
        }
        assertEquals(listOf("busy", "fresh", "old"), tagsWithPrefix("threads.row."))
        rule.onNodeWithTag("threads.time.busy", useUnmergedTree = true).assertTextEquals("11:59 AM")
        assertEquals(listOf("Today", "This week"), tagsWithPrefix("threads.group."))
    }

    @Test
    fun titleSortHasNoGroupHeaders() {
        val sorted = SessionLists.sort(rows, ThreadSort.TITLE)
        rule.setContent {
            CompanionTheme { ThreadsScreen(sessions = sorted, sort = ThreadSort.TITLE, nowMs = now) }
        }
        assertEquals(listOf("fresh", "old", "busy"), tagsWithPrefix("threads.row."))
        assertTrue(tagsWithPrefix("threads.group.").isEmpty())
    }

    @Test
    fun sortChipsReportTheChoice() {
        var picked: ThreadSort? = null
        rule.setContent {
            CompanionTheme { ThreadsScreen(sessions = rows, onSort = { picked = it }, nowMs = now) }
        }
        rule.onNodeWithTag("threads.sort.menu").performClick()
        rule.onNodeWithTag("threads.sort.active").performClick()
        assertEquals(ThreadSort.ACTIVE, picked)
        rule.onNodeWithTag("threads.sort.menu").performClick()
        rule.onNodeWithTag("threads.sort.title").performClick()
        assertEquals(ThreadSort.TITLE, picked)
    }

    @Test
    fun filterNarrowsRowsAndCount() {
        rule.setContent {
            CompanionTheme { ThreadsScreen(sessions = SessionLists.sort(rows), nowMs = now) }
        }
        openSearch()
        rule.onNodeWithTag("threads.filter").performTextInput("gateway")
        assertEquals(listOf("fresh"), tagsWithPrefix("threads.row."))
        rule.onNodeWithTag("threads.filter").performTextInput(" zzz")
        rule.onNodeWithTag("threads.nomatch").assertIsDisplayed()
    }

    @Test
    fun telegramChipFiltersLocallyAndArchivedChipReportsToHost() {
        var archived: Boolean? = null
        val withArchived = rows + row("arch", "old archived chat", created = now - 20 * day, source = "telegram").copy(archived = true)
        rule.setContent {
            CompanionTheme {
                ThreadsScreen(
                    sessions = SessionLists.sort(withArchived),
                    showArchived = true,
                    onToggleArchived = { archived = it },
                    nowMs = now,
                )
            }
        }
        rule.onNodeWithTag("threads.rail").performScrollToNode(hasTestTag("threads.row.arch"))
        // With no preview, the archived state joins the meta line rather than adding a row.
        rule.onNodeWithTag("threads.meta.arch", useUnmergedTree = true).assertTextContains("Archived", substring = true)
        rule.onNodeWithTag("threads.sort.menu").performClick()
        rule.onNodeWithTag("threads.filter.telegram").performClick()
        assertEquals(listOf("old", "arch"), tagsWithPrefix("threads.row."))
        rule.onNodeWithTag("threads.sort.menu").performClick()
        rule.onNodeWithTag("threads.filter.telegram").performClick()
        listOf("fresh", "busy", "old", "arch").forEach { id ->
            rule.onNodeWithTag("threads.rail").performScrollToNode(hasTestTag("threads.row.$id"))
            rule.onNodeWithTag("threads.row.$id").assertIsDisplayed()
        }
        rule.onNodeWithTag("threads.sort.menu").performClick()
        rule.onNodeWithTag("threads.filter.archived").performClick()
        assertEquals(false, archived)
    }

    @Test
    fun refreshCallsBackAndEmptyStateStillRenders() {
        var refreshed = 0
        rule.setContent {
            CompanionTheme { ThreadsScreen(sessions = emptyList(), onRefresh = { refreshed++ }, activeProfileId = "coder", nowMs = now) }
        }
        rule.onNodeWithTag("threads.empty").assertIsDisplayed()
        // No Refresh button: the empty list is pulled (or TalkBack's "Refresh" action is used).
        rule.onNodeWithTag("threads.refresh").performTouchInput { swipeDown() }
        rule.waitForIdle()
        assertEquals(1, refreshed)
        accessibilityRefresh("threads.refresh")
        assertEquals(2, refreshed)
    }

    @Test fun emptyListStillOffersArchivedChats() {
        var archived: Boolean? = null
        rule.setContent { CompanionTheme { ThreadsScreen(sessions = emptyList(), showArchived = false, onToggleArchived = { archived = it }, nowMs = now) } }
        rule.onNodeWithTag("threads.empty").assertIsDisplayed()
        rule.onNodeWithTag("threads.sort.menu").assertIsDisplayed().performClick()
        rule.onNodeWithTag("threads.filter.archived").performClick()
        assertEquals(true, archived)
    }
}
