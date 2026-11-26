package app.hermes.companion

import android.app.Application
import app.hermes.companion.data.local.QueuedTranscript
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class HandsTranscriptRelayTest {
    private class MemoryOutbox : HandsTranscriptRelay.Outbox {
        val items = mutableListOf<QueuedTranscript>()
        override fun pending(): List<QueuedTranscript> = items.toList()
        override fun enqueue(item: QueuedTranscript): Boolean {
            if (items.any { it.deliveryId == item.deliveryId }) return false
            items += item
            return true
        }
        override fun remove(deliveryIds: Collection<String>): Int {
            val drop = deliveryIds.toSet()
            val before = items.size
            items.removeAll { it.deliveryId in drop }
            return before - items.size
        }
        override fun clear() {
            items.clear()
        }
    }

    @Test fun buffersPersistsForwardsAndAcksOnlyAfterGatewayAck() = runBlocking {
        val deliveryId = "22222222-2222-4222-8222-222222222222"
        val ackedAtHands = mutableListOf<List<String>>()
        val sentPayloads = mutableListOf<String>()
        var gatewayAckReady = false
        val outbox = MemoryOutbox()
        var currentConsent = 1L

        val relay = HandsTranscriptRelay(
            status = {
                JSONObject()
                    .put("enabled", true)
                    .put("detail", "full_transcript")
                    .put("include_call_transcripts", true)
                    .put("retention_hours", 24)
                    .put("paused", false)
            },
            pull = { _, _, _ ->
                JSONObject()
                    .put(
                        "events",
                        JSONArray().put(
                            JSONObject()
                                .put("delivery_id", deliveryId)
                                .put("cursor", 5L)
                                .put("captured_at_ms", 1_700_000_000_000L)
                                .put("transcript", JSONObject().put("recording_id", "rec-5").put("text", "test line")),
                        ),
                    )
                    .put("next_cursor", 5L)
            },
            ack = { ids, _ -> ackedAtHands += ids; true },
            handsConnected = { true },
            handsPrivacyActive = { false },
            route = { HandsTranscriptRelay.Route("https://lab.example", "default", "dev1", "hash", currentConsent) },
            outbox = outbox,
            scope = this,
        )
        relay.lane = object : HandsTranscriptRelay.LaneSender {
            override fun supported(origin: String) = true
            override fun send(origin: String, deviceId: String, profile: String, tsMs: Long, transcriptJson: String): Boolean {
                sentPayloads += transcriptJson
                return true
            }
            override fun consumeAck(origin: String, deliveryId: String) = gatewayAckReady
            override fun consumeRejection(origin: String, deliveryId: String): String? = null
        }

        // 1. Gateway has not ACKed yet -> stays in outbox, NOT ACKed at Hands.
        relay.step()
        assertEquals(1, outbox.pending().size)
        assertEquals(1, sentPayloads.size)
        assertTrue(JSONObject(sentPayloads.single()).getBoolean("passive"))
        assertTrue(ackedAtHands.isEmpty())

        // 2. Gateway ACKs -> removed from outbox and ACKed back to Hands.
        gatewayAckReady = true
        relay.step()
        assertTrue(outbox.pending().isEmpty())
        assertEquals(listOf(listOf(deliveryId)), ackedAtHands)

        // 3. Consent change wipes any buffered items.
        outbox.enqueue(QueuedTranscript(deliveryId, "https://lab.example", "default", 1L, 1L, "{}"))
        currentConsent = 2L
        relay.step()
        assertTrue(outbox.pending().isEmpty())
    }
}
