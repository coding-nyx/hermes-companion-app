package app.hermes.companion.voice

import app.hermes.companion.data.remote.DashboardException
import app.hermes.companion.data.remote.NativeSpeechStream
import app.hermes.companion.data.remote.SpeechPcmFormat
import app.hermes.companion.data.remote.SpeechStreamEvent
import app.hermes.companion.model.SynthesizedSpeech
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HostReplySpeechOutputTest {
    @Test fun host403UsesTheFinalReplyOnceAndTriesTheHostAgainOnTheNextTurn() = runTest {
        val f = Fixture(this)
        f.output.feedToken("Draft")
        f.output.reconcileFinal("Finished reply.")
        f.output.finishFeed()
        runCurrent()
        assertEquals(listOf("Finished reply."), f.hostTexts)
        assertEquals(listOf("Finished reply."), f.local.single().texts)
        assertEquals(1, f.local.single().finishes)
        f.local.single().events.onStart()
        f.local.single().events.onCompleted()
        runCurrent()
        assertEquals(listOf("Finished reply."), f.notices)
        assertEquals(1, f.completed)
        assertTrue(f.errors.isEmpty())

        f.reject = false
        f.output.feedToken("New turn.")
        f.output.finishFeed()
        runCurrent()
        assertEquals(listOf("Finished reply.", "New turn."), f.hostTexts)
        assertEquals(1, f.local.size)
        assertEquals(2, f.completed)
    }

    @Test fun earlyStreamFailureWaitsForFinalAndStoppingInvalidatesOldCallbacks() = runTest {
        val f = Fixture(this, events = listOf(SpeechStreamEvent.Ready,
            SpeechStreamEvent.Failed(DashboardException("speech_stream_403", "private provider detail"))))
        f.output.feedToken("Draft.")
        runCurrent()
        assertTrue(f.local.isEmpty())
        f.output.feedToken(" More text.")
        f.output.reconcileFinal("Final answer.")
        f.output.finishFeed()
        runCurrent()
        val local = f.local.single()
        assertEquals(listOf("Final answer."), local.texts)
        f.output.stop()
        local.events.onStart()
        local.events.onCompleted()
        runCurrent()
        assertTrue(local.closed)
        assertEquals(0, f.completed)
        assertTrue(f.notices.isEmpty())
        assertTrue(f.errors.isEmpty())
    }

    @Test fun providerRejectionOnTheCompatibilityHttpPathStillUsesOfflineVoice() = runTest {
        val f = Fixture(this, events = listOf(SpeechStreamEvent.Ready, SpeechStreamEvent.Fallback))
        f.hostStatus = 400 // The deployed Hermes route masks the upstream 403 as a synthesis failure.
        f.output.feedToken("Whole reply.")
        f.output.finishFeed()
        runCurrent()
        assertEquals(listOf("Whole reply."), f.hostTexts)
        assertEquals(listOf("Whole reply."), f.local.single().texts)
        f.output.shutdown()
    }

    @Test fun neverReplaysWhenTheStreamHasAlreadyHandedAudioToThePlayer() = runTest {
        val f = Fixture(this, events = listOf(SpeechStreamEvent.Ready, SpeechStreamEvent.Start(SpeechPcmFormat(24_000)),
            SpeechStreamEvent.Pcm(byteArrayOf(1, 2)), SpeechStreamEvent.Failed(DashboardException("speech_stream_closed", ""))))
        f.output.feedToken("Partial audio.")
        f.output.finishFeed()
        runCurrent()
        assertTrue(f.local.isEmpty())
        assertEquals(1, f.errors.size)
        assertTrue(f.hostTexts.isEmpty())
    }

    @Test fun neverReplaysWhenTheHttpPlayerAlreadyReceivedAudio() = runTest {
        val f = Fixture(this)
        f.reject = false
        f.failPlayer = true
        f.output.feedToken("Audio reaches the player.")
        f.output.finishFeed()
        runCurrent()
        assertTrue(f.local.isEmpty())
        assertEquals(1, f.errors.size)
    }

    @Test fun anAbsentOfflineVoiceReportsTheHostStatusWithoutRawProviderDetails() = runTest {
        val f = Fixture(this)
        f.output.feedToken("Read this.")
        f.output.finishFeed()
        runCurrent()
        val local = f.local.single()
        local.events.onError("offline pack not installed")
        local.events.onCompleted() // Some TTS engines also signal that their queue drained.
        runCurrent()
        assertEquals(listOf("Hermes speech request failed (HTTP 403). Android voice is unavailable"), f.errors)
        assertEquals(0, f.completed)
        assertTrue(local.closed)
    }

    private class Fixture(test: TestScope, events: List<SpeechStreamEvent>? = null) {
        var reject = true
        var hostStatus = 403
        var failPlayer = false
        val hostTexts = mutableListOf<String>()
        val local = mutableListOf<Local>()
        val notices = mutableListOf<String>()
        val errors = mutableListOf<String>()
        var completed = 0
        private val transport = object : StreamingSpeechTransport {
            override suspend fun transcribe(wav: ByteArray): String = error("Not needed")
            override suspend fun synthesize(text: String): SynthesizedSpeech {
                hostTexts += text
                if (reject) throw DashboardException("http_$hostStatus", "private provider detail")
                return SynthesizedSpeech(byteArrayOf(1, 2), "audio/wav", "test")
            }
            override suspend fun openSpeechStream() = object : NativeSpeechStream {
                override val events = flow { requireNotNull(events).forEach { emit(it) } }
                override fun sendText(text: String) = true
                override fun finish() = true
                override fun stop() = Unit
            }
        }
        private val player = object : SpeechPlayer {
            override fun play(audio: SynthesizedSpeech, onStart: () -> Unit, onDone: () -> Unit, onError: () -> Unit) {
                if (failPlayer) onError() else { onStart(); onDone() }
            }
            override fun stop() = Unit
        }
        val output = HostReplySpeechOutput(
            test,
            host = { callbacks ->
                val dispatcher = StandardTestDispatcher(test.testScheduler)
                if (events == null) HostSpeechOutput(test, transport, player, callbacks, dispatcher)
                else StreamingHostSpeechOutput(test, transport, object : PcmSpeechPlayer {
                    override suspend fun begin(format: SpeechPcmFormat, onStart: () -> Unit) = Unit
                    override suspend fun enqueue(bytes: ByteArray) = Unit
                    override suspend fun finishAndDrain() = Unit
                    override fun stop() = Unit
                }, player, callbacks, dispatcher)
            },
            offline = { Local(it).also(local::add) },
            callbacks = SpeechCallbacks({}, { completed++ }, errors::add),
            onOfflineStart = notices::add,
        )
    }

    private class Local(val events: SpeechCallbacks) : SpeechOutput {
        val texts = mutableListOf<String>()
        var finishes = 0
        var closed = false
        override fun feedToken(delta: String) { texts += delta }
        override fun finishFeed() { finishes++ }
        override fun stop() = Unit
        override fun shutdown() { closed = true }
    }
}
