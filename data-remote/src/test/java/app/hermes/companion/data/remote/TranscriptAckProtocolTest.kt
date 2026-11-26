package app.hermes.companion.data.remote

import okhttp3.OkHttpClient
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TranscriptAckProtocolTest {
    private fun DeviceSocket.frame(json: String) {
        javaClass.getDeclaredMethod("handle", String::class.java).apply { isAccessible = true }.invoke(this, json)
    }

    @Test fun bothTranscriptCapabilitiesRequiredInHello() {
        val socket = DeviceSocket(OkHttpClient())
        socket.frame("""{"type":"mobile.controller.hello","device_id":"d","server_features":["passive_transcript_stream_v1"]}""")
        assertFalse(socket.passiveTranscriptStream)

        socket.frame("""{"type":"mobile.controller.hello","device_id":"d","server_features":["passive_transcript_stream_v1","transcript_delivery_ack_v1"]}""")
        assertTrue(socket.passiveTranscriptStream)

        socket.close()
        assertFalse(socket.passiveTranscriptStream)
    }
}
