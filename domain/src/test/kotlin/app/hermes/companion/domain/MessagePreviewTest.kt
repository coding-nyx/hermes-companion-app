package app.hermes.companion.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class MessagePreviewTest {
    @Test fun markdownMarkersBecomePlainText() {
        assertEquals("Personal · mail.me@example.com · 0 unread None. Side · work",
            MessagePreview.plain("## Personal · `mail.me@example.com` · **0 unread**\nNone. ## Side · work"))
        assertEquals("Issue #42 is fixed", MessagePreview.plain("Issue #42 is fixed"))
    }

    @Test fun linksListsQuotesAndCodeFencesAreFlattened() {
        assertEquals("See the docs first step quoted val x = 1",
            MessagePreview.plain("See [the docs](https://x.invalid)\n- first step\n> quoted\n```kotlin\nval x = 1\n```"))
    }

    @Test fun reasoningIsHiddenAndLongPreviewsAreTrimmed() {
        assertEquals("Answer", MessagePreview.plain("<think>secret</think>Answer"))
        val long = MessagePreview.plain("word ".repeat(100), limit = 20)
        assertEquals(20, long.length)
        assertEquals('…', long.last())
    }

    @Test fun snakeCaseAndArithmeticAreLeftAlone() {
        assertEquals("run mobile_status then 2 * 3", MessagePreview.plain("run mobile_status then 2 * 3"))
    }

    @Test fun rosterLineCollapsesStructuredStatusDumps() {
        assertEquals("Personal…", MessagePreview.rosterLine("Personal · mail.me.nyx@gmail.com · 0 unread None. Side · raju911200"))
        assertEquals("Personal…", MessagePreview.rosterLine("## Personal · `mail.me@example.com` · **0 unread**\nNone. ## Side · work"))
        assertEquals("Build…", MessagePreview.rosterLine("Build · test · deploy · done"))
    }

    @Test fun rosterLineKeepsOrdinaryMessagesOnOneLine() {
        assertEquals("Ticket is single-use.", MessagePreview.rosterLine("\n\nTicket is single-use.\nMint one per connect."))
        assertEquals("coder · ready", MessagePreview.rosterLine("coder · ready"))
        assertEquals("You: ship the fix", MessagePreview.rosterLine("ship the **fix**", fromUser = true))
        assertEquals("", MessagePreview.rosterLine("  \n "))
        assertEquals("Answer", MessagePreview.rosterLine("<think>a\nb</think>\nAnswer"))
    }

    @Test fun anAddressAloneIsOrdinaryProse() {
        assertEquals("Email me at priya@example.com when the build is green.", MessagePreview.rosterLine("Email me at priya@example.com when the build is green."))
        assertEquals("Sent the invite to ops@lab.example and Nyx.", MessagePreview.rosterLine("Sent the **invite** to ops@lab.example and Nyx."))
        assertEquals("Reply from bot@hermes.local: deploy finished", MessagePreview.rosterLine("Reply from `bot@hermes.local`: deploy finished\nDetails follow."))
        // With a separator, an address still marks a status dump.
        assertEquals("Personal…", MessagePreview.rosterLine("Personal · me@example.com"))
    }

    @Test fun truncationNeverSplitsAnEmoji() {
        val line = MessagePreview.rosterLine("a".repeat(8) + "😀" + "b".repeat(20), limit = 10)
        assertEquals("a".repeat(8) + "…", line)
        assertEquals(false, line.any(Character::isSurrogate))
    }
}
