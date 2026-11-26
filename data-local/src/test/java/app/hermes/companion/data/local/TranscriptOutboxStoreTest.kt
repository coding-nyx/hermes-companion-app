package app.hermes.companion.data.local

import android.app.Application
import javax.crypto.KeyGenerator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TranscriptOutboxStoreTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test fun enqueueDedupeRemoveAndClear() {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val store = TranscriptOutboxStore(context, key)
        val item = QueuedTranscript(
            deliveryId = "11111111-1111-4111-8111-111111111111",
            origin = "https://lab.example",
            profile = "default",
            consentVersion = 3L,
            tsMs = 1_700_000_000_000L,
            transcriptJson = """{"recording_id":"rec-1","text":"hello"}""",
        )
        assertTrue(store.enqueue(item))
        assertFalse(store.enqueue(item))
        assertEquals(1, store.pending().size)
        assertEquals("rec-1", org.json.JSONObject(store.pending().single().transcriptJson).getString("recording_id"))
        assertEquals(1, store.remove(listOf(item.deliveryId)))
        assertEquals(0, store.pending().size)

        assertTrue(store.enqueue(item))
        store.clear()
        assertTrue(store.pending().isEmpty())
    }

    @Test fun transcriptStreamStickyPrefsPersistPerOrigin() {
        val sticky = StickyStore(context)
        sticky.transcriptStreamEnabled = true
        sticky.transcriptStreamConsentVersion = 9L
        sticky.transcriptStreamOrigin = "https://raj.example/"
        sticky.setTranscriptStreamProfile("https://raj.example", "work")

        val reloaded = StickyStore(context)
        assertTrue(reloaded.transcriptStreamEnabled)
        assertEquals(9L, reloaded.transcriptStreamConsentVersion)
        assertEquals("https://raj.example", reloaded.transcriptStreamTargetOrigin())
        assertEquals("work", reloaded.transcriptStreamProfileFor("https://raj.example/"))
    }
}
