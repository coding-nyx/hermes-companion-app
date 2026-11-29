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
    @Test fun aHostFailureMovesTheReplyToThePhoneVoiceAndKeepsItThereForTheRestOfTheCall() = runTest {
        val f = Fixture(this)
        f.output.feedToken("Draft. More")
        f.output.reconcileFinal("Draft. More text.")
        f.output.finishFeed()
        runCurrent()
        assertEquals(listOf("Draft. More text."), f.hostTexts)
        assertEquals(listOf("Draft. More text. "), f.local.single().texts)
        assertEquals(1, f.local.single().finishes)
        f.local.single().events.onStart()
        runCurrent()
        assertEquals("the notice carries what the phone voice was handed", listOf("Draft. More text. "), f.notices)
        f.local.single().events.onCompleted()
        runCurrent()
        assertEquals(1, f.completed)
        assertTrue(f.errors.isEmpty())
        assertEquals(listOf("Hermes speech request failed (HTTP 403)"), f.hostProblems)

        f.reject = false
        f.output.feedToken("Next turn.")
        f.output.finishFeed()
        runCurrent()
        assertEquals("the host is not asked again during this call", listOf("Draft. More text."), f.hostTexts)
        assertEquals(2, f.local.size)
        assertEquals(listOf("Next turn. "), f.local[1].texts)
    }

    @Test fun aStreamingHostFailureIsNoticedOnTheFirstSentenceAndLaterSentencesFollowAsTheyArrive() = runTest {
        val f = Fixture(this, events = listOf(SpeechStreamEvent.Ready,
            SpeechStreamEvent.Failed(DashboardException("speech_stream_403", "private provider detail"))))
        f.output.feedToken("One. ")
        runCurrent()
        assertEquals("the phone voice has the first sentence before the reply is done", listOf("One. "), f.local.single().texts)
        f.local.single().events.onStart()
        runCurrent()
        f.output.feedToken("Two. Three")
        runCurrent()
        assertEquals(listOf("One. ", "Two. "), f.local.single().texts)
        assertEquals(listOf("Two."), f.more)
        f.output.stop()
    }

    @Test fun aNewCallTriesTheHostAgain() = runTest {
        val f = Fixture(this)
        f.output.feedToken("First call.")
        f.output.finishFeed()
        runCurrent()
        assertEquals(1, f.local.size)
        f.output.shutdown()
        val next = Fixture(this)
        next.reject = false
        next.output.feedToken("New call.")
        next.output.finishFeed()
        runCurrent()
        assertEquals(listOf("New call."), next.hostTexts)
        assertTrue(next.local.isEmpty())
    }

    @Test fun aPhoneWithNoVoiceLetsTheNextReplyTryTheHostAgain() = runTest {
        val f = Fixture(this)
        f.output.feedToken("Read this.")
        f.output.finishFeed()
        runCurrent()
        f.local.single().events.onError("offline pack not installed")
        runCurrent()
        assertEquals(listOf(NO_VOICE_PROBLEM), f.errors)
        f.reject = false
        f.output.feedToken("Second.")
        f.output.finishFeed()
        runCurrent()
        assertEquals(listOf("Read this.", "Second."), f.hostTexts)
        assertEquals(1, f.local.size)
    }

    @Test fun intermittentHostFailuresDoNotFlipBackAndForthWithinACall() = runTest {
        val f = Fixture(this)
        f.output.feedToken("A.")
        f.output.finishFeed()
        runCurrent()
        f.reject = false // the host recovers, the call stays on the phone voice
        f.output.stop()
        f.output.feedToken("B.")
        f.output.finishFeed()
        runCurrent()
        f.output.stop()
        f.output.feedToken("C.")
        f.output.finishFeed()
        runCurrent()
        assertEquals(listOf("A."), f.hostTexts)
        assertEquals(3, f.local.size)
    }

    @Test fun earlyStreamFailureSwitchesWithoutWaitingAndStoppingInvalidatesOldCallbacks() = runTest {
        val f = Fixture(this, events = listOf(SpeechStreamEvent.Ready,
            SpeechStreamEvent.Failed(DashboardException("speech_stream_403", "private provider detail"))))
        f.output.feedToken("Draft. More text")
        runCurrent()
        val local = f.local.single()
        assertEquals(listOf("Draft. "), local.texts)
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
        assertEquals(listOf("Whole reply. "), f.local.single().texts)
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

    @Test fun anAbsentOfflineVoiceReportsPlainWordsWithoutRawProviderDetails() = runTest {
        val f = Fixture(this)
        f.output.feedToken("Read this.")
        f.output.finishFeed()
        runCurrent()
        val local = f.local.single()
        local.events.onError("offline pack not installed")
        local.events.onCompleted() // Some TTS engines also signal that their queue drained.
        runCurrent()
        assertEquals(listOf(NO_VOICE_PROBLEM), f.errors)
        assertFalse(f.errors.single().contains("HTTP"))
        assertEquals(0, f.completed)
        assertTrue(local.closed)
    }

    private fun failingStreamFixture(test: TestScope) = Fixture(test, events = listOf(SpeechStreamEvent.Ready,
        SpeechStreamEvent.Failed(DashboardException("speech_stream_403", "private provider detail"))))

    @Test fun aLongToolWaitAfterTheFirstSentenceDoesNotFailThePhoneVoice() = runTest {
        val f = failingStreamFixture(this)
        f.output.feedToken("Checking now.") // no sentence boundary yet: the full stop is the last character so far
        runCurrent()
        advanceTimeBy(30_000); runCurrent()
        assertTrue("a tool run is not a broken voice", f.errors.isEmpty())
        f.output.feedToken(" The build passed. Anything else?")
        runCurrent()
        assertEquals("the held first sentence goes out with what followed", listOf("Checking now. The build passed. Anything else? "), f.local.single().texts)
        f.local.single().events.onStart(); runCurrent()
        advanceTimeBy(30_000); runCurrent()
        assertTrue(f.errors.isEmpty())
        f.output.finishFeed(); runCurrent()
        f.local.single().events.onCompleted(); runCurrent()
        assertEquals(1, f.completed)
        assertTrue(f.errors.isEmpty())
    }

    @Test fun aPhoneVoiceThatNeverStartsAfterTextWasHandedToItStillFailsAfterFifteenSeconds() = runTest {
        val f = failingStreamFixture(this)
        f.output.feedToken("One sentence. Then more")
        runCurrent()
        assertEquals(listOf("One sentence. "), f.local.single().texts)
        advanceTimeBy(14_000); runCurrent()
        assertTrue(f.errors.isEmpty())
        advanceTimeBy(1_500); runCurrent()
        assertEquals(listOf(NO_VOICE_PROBLEM), f.errors)
    }

    @Test fun eachHandOffToAStalledPhoneVoiceRestartsTheWait() = runTest {
        val f = failingStreamFixture(this)
        f.output.feedToken("First one. ")
        runCurrent()
        f.local.single().events.onStart(); runCurrent() // it speaks, then goes quiet
        advanceTimeBy(20_000); runCurrent()
        f.output.feedToken("Second one. ")
        runCurrent()
        advanceTimeBy(14_000); runCurrent()
        assertTrue("fifteen seconds count from the latest hand-off", f.errors.isEmpty())
        advanceTimeBy(1_500); runCurrent()
        assertEquals(listOf(NO_VOICE_PROBLEM), f.errors)
    }

    private fun audioThenFailureFixture(test: TestScope) = Fixture(test, events = listOf(SpeechStreamEvent.Ready,
        SpeechStreamEvent.Start(SpeechPcmFormat(24_000)), SpeechStreamEvent.Pcm(byteArrayOf(1, 2)),
        SpeechStreamEvent.Failed(DashboardException("speech_stream_closed", "provider detail 403"))))

    @Test fun aFailureAfterHostAudioEndsThatReplyInPlainWordsAndRepeatedFailuresMoveTheNextReplyToThePhone() = runTest {
        val f = audioThenFailureFixture(this)
        f.output.feedToken("First reply."); f.output.finishFeed(); runCurrent()
        assertEquals(listOf(VOICE_CUT_OUT), f.errors)
        assertTrue("nothing replayed on the phone", f.local.isEmpty())
        f.output.feedToken("Second reply."); f.output.finishFeed(); runCurrent()
        assertEquals("one failure alone does not change the voice", listOf(VOICE_CUT_OUT, VOICE_CUT_OUT), f.errors)
        assertTrue(f.local.isEmpty())
        f.output.feedToken("Third reply."); f.output.finishFeed(); runCurrent()
        assertEquals("the failure repeated: this reply goes to the phone voice", listOf("Third reply. "), f.local.single().texts)
        assertTrue(f.errors.none { it.contains("Host", ignoreCase = true) || it.contains("stream", ignoreCase = true) })
        f.output.shutdown()
    }

    @Test fun aHostReplyThatCompletesClearsTheCountOfFailures() = runTest {
        val f = Fixture(this)
        f.reject = false
        f.failPlayer = true
        f.output.feedToken("One."); f.output.finishFeed(); runCurrent()
        assertEquals(listOf(VOICE_CUT_OUT), f.errors)
        f.failPlayer = false
        f.output.feedToken("Two."); f.output.finishFeed(); runCurrent()
        assertEquals(1, f.completed)
        f.failPlayer = true
        f.output.feedToken("Three."); f.output.finishFeed(); runCurrent()
        f.failPlayer = false
        f.output.feedToken("Four."); f.output.finishFeed(); runCurrent()
        assertEquals("a failure, a success, a failure: still on the host voice", listOf("One.", "Two.", "Three.", "Four."), f.hostTexts)
        assertTrue(f.local.isEmpty())
    }

    @Test fun aReplyWithNothingToSayCompletesWithoutWakingEitherVoice() = runTest {
        val f = Fixture(this)
        f.output.feedToken("```kotlin\nx()\n```")
        f.output.finishFeed()
        runCurrent()
        f.output.stop()
        val g = Fixture(this)
        g.output.feedToken("   ")
        g.output.finishFeed()
        runCurrent()
        assertTrue(g.errors.isEmpty())
    }

    private class Fixture(test: TestScope, events: List<SpeechStreamEvent>? = null) {
        var reject = true
        var hostStatus = 403
        var failPlayer = false
        val hostTexts = mutableListOf<String>()
        val local = mutableListOf<Local>()
        val notices = mutableListOf<String>()
        val more = mutableListOf<String>()
        val hostProblems = mutableListOf<String>()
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
            onOfflineText = more::add,
            onHostProblem = hostProblems::add,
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
