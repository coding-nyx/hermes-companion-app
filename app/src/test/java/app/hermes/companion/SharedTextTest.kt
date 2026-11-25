package app.hermes.companion

import android.app.Application
import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
class SharedTextTest {
    private fun send(text: String?, type: String = "text/plain", subject: String? = null) = Intent(Intent.ACTION_SEND).apply {
        this.type = type
        text?.let { putExtra(Intent.EXTRA_TEXT, it) }
        subject?.let { putExtra(Intent.EXTRA_SUBJECT, it) }
    }

    @Test fun plainTextSharesAreAccepted() {
        assertEquals("Read this article", SharedText.from(send("  Read this article  ")))
        assertEquals("Weekly notes\nhttps://example.com/notes", SharedText.from(send("https://example.com/notes", subject = "Weekly notes")))
        assertEquals("https://example.com/a", SharedText.from(send("https://example.com/a", subject = "https://example.com/a")))
    }

    @Test fun otherIntentsAndEmptySharesAreIgnored() {
        assertNull(SharedText.from(null))
        assertNull(SharedText.from(Intent(Intent.ACTION_VIEW).putExtra(Intent.EXTRA_TEXT, "x")))
        assertNull(SharedText.from(send("an image", type = "image/png")))
        assertNull(SharedText.from(send("   ")))
        assertNull(SharedText.from(send(null)))
    }

    @Test fun largeSharesAreCappedAndDraftsAreKept() {
        assertEquals(SharedText.MAX_CHARS, SharedText.extract("a".repeat(SharedText.MAX_CHARS + 50))!!.length)
        assertEquals("shared", SharedText.append("", "shared"))
        assertEquals("my draft\n\nshared", SharedText.append("my draft  ", "shared"))
    }
}
