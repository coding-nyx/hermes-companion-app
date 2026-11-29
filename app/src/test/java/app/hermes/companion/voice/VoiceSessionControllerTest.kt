package app.hermes.companion.voice

import android.app.Application
import app.hermes.companion.*
import app.hermes.companion.model.*
import app.hermes.companion.voice.route.AudioRoute
import app.hermes.companion.voice.route.RouteKind
import app.hermes.companion.voice.route.RouteNotice
import app.hermes.companion.voice.route.RouteState
import app.hermes.companion.voice.stt.HostTranscriber
import app.hermes.companion.voice.stt.SpeechSupport
import app.hermes.companion.voice.stt.SpeechUnavailableException
import app.hermes.companion.voice.stt.TranscriberProvider
import app.hermes.companion.voice.stt.UtteranceTranscriber
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.resetMain
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
class VoiceSessionControllerTest {
    @Test fun readingAloudWaitsForTheCallsAsynchronousAudioRelease() = runBlocking {
        Fixture().use { f ->
            // Null and already-finished release jobs are both safe to await.
            f.voice.awaitReleased()
            f.start()
            val stoppedInput = CompletableDeferred<Unit>()
            f.mic.stoppedInput = stoppedInput
            val events = mutableListOf<String>()
            val errors = mutableListOf<String>()
            val playbackAudio = Audio { !f.audio.held }
            val reader = MessageReadAloud(playbackAudio, { id ->
                if (id != null) events += "playing:$id"
            }, errors::add)
            endVoiceForReadAloud(f.voice.isActive, {
                f.voice.stopStream(); events += "stopped"
            }, events::add)
            val handoff = launch {
                playAfterVoiceRelease(f.voice::awaitReleased, { true }) {
                    reader.play("answer", "Read this answer") { object : SpeechOutput {
                        override fun feedToken(delta: String) = Unit
                        override fun finishFeed() = Unit
                        override fun stop() = Unit
                        override fun shutdown() = Unit
                    } }
                }
            }
            yield()
            assertTrue(handoff.isActive)
            assertTrue(f.audio.held)
            assertFalse(playbackAudio.held)
            assertEquals(listOf("stopped", "Voice ended so this message can be read aloud."), events)

            stoppedInput.complete(Unit)
            withTimeout(10_000) { handoff.join() }
            assertFalse(f.audio.held)
            assertTrue(playbackAudio.held)
            assertEquals("playing:answer", events.last())
            assertTrue(errors.isEmpty())
            f.voice.awaitReleased()
            reader.stop()
        }
    }

    @Test fun readingAloudEndsTheActiveCallAndRetainsTheVisibleReason() = runBlocking {
        Fixture().use { f ->
            f.start()
            endVoiceForReadAloud(f.voice.isActive, f.voice::stopStream) { notice ->
                f.state.update { it.copy(voiceNotice = notice) }
            }

            assertFalse(f.voice.isActive)
            assertEquals(VoiceStreamState.IDLE, f.state.value.voiceStreamState)
            assertFalse(f.state.value.voiceMicrophoneReady)
            assertEquals("Voice ended so this message can be read aloud.", f.state.value.voiceNotice)
            assertNull(f.state.value.readAloudMessageId)
        }
    }

    @Test fun answeringAnIncomingCallStartsTheSameSessionThenSpeaksTheOpeningWithItsContext() = runBlocking {
        Fixture().use { f ->
            f.voice.startAnswering("Hello?", "You called because: deploy is blocked.")
            withTimeout(10000) { while (f.chat.sent.isEmpty()) delay(10) }
            assertEquals(listOf("Hello?"), f.chat.texts)
            assertEquals("You called because: deploy is blocked.", f.chat.sent.single().context)
            assertEquals(f.voice.callId, f.chat.sent.single().callId)
            assertTrue(f.voice.isActive)
            // A plain start never speaks first, and answering while a call runs changes nothing.
            f.voice.startAnswering("Hello again?", "ignored")
            delay(100)
            assertEquals(1, f.chat.sent.size)
        }
    }

    @Test fun aPlainStartDoesNotSpeakFirst() = runBlocking {
        Fixture().use { f ->
            f.start()
            delay(150)
            assertTrue(f.chat.sent.isEmpty())
        }
    }

    @Test fun muteDuringConnectionSetupAppliesBeforeTheFirstCaptureFrame() = runBlocking {
        Fixture(settingsDelay = 200).use { f ->
            f.voice.start()
            f.voice.setMicrophoneMuted(true)
            withTimeout(10000) { while (f.mic.starts == 0) delay(10) }
            assertTrue(f.mic.muted)
            assertTrue(f.state.value.voiceMicrophoneMuted)
            assertFalse(f.state.value.voiceMicrophoneReady)
            assertTrue(f.chat.sent.isEmpty())
        }
    }
    @Test fun stoppingSpeechDoesNotCancelWorkOrReplayTheLateFinalAndTheNextTurnStillWorks() = runBlocking {
        Fixture().use { f ->
            f.start()
            f.mic.utterance(byteArrayOf(1, 2))
            withTimeout(10000) { while (f.chat.sent.size != 1) delay(10) }
            f.voice.onAssistantDelta("First answer. ")
            assertEquals(listOf("First answer. "), f.outputs.single().tokens)
            f.voice.stopPlayback()
            f.voice.onAssistantFinal("First answer with a late final.")
            f.voice.onAssistantTurnCompleted()
            assertTrue(f.outputs.single().finals.isEmpty())
            assertEquals(0, f.outputs.single().finishes)
            assertTrue(f.voice.isActive)
            assertEquals(VoiceStreamState.LISTENING, f.state.value.voiceStreamState)
            f.mic.utterance(byteArrayOf(3, 4))
            withTimeout(10000) { while (f.chat.sent.size != 2) delay(10) }
            f.voice.onAssistantDelta("Next answer.")
            f.voice.onAssistantFinal("Next answer.")
            f.voice.onAssistantTurnCompleted()
            assertEquals(listOf("Next answer."), f.outputs.single().finals)
            assertEquals(1, f.outputs.single().finishes)
            assertNotEquals(f.chat.sent[0].turnId, f.chat.sent[1].turnId)
            assertEquals(f.chat.sent[0].callId, f.chat.sent[1].callId)
        }
    }

    @Test fun muteFencesInFlightTranscriptionAndOldPlaybackCannotChangeAReplacementCall() = runBlocking {
        Fixture(transcriptionDelay = 200).use { f ->
            f.start()
            val oldCallbacks = f.outputs.single().callbacks
            f.mic.utterance(byteArrayOf(1, 2))
            withContext(Dispatchers.IO) { f.server.takeRequest() } // settings request
            withContext(Dispatchers.IO) { f.server.takeRequest() } // transcription admitted
            f.voice.setMicrophoneMuted(true)
            f.voice.setMicrophoneMuted(false)
            delay(400)
            assertTrue(f.chat.sent.isEmpty())
            f.voice.stopStream()
            f.start()
            oldCallbacks.onError("stale playback failure")
            oldCallbacks.onCompleted()
            assertTrue(f.voice.isActive)
            assertEquals(VoiceStreamState.LISTENING, f.state.value.voiceStreamState)
            assertNull(f.state.value.error)
        }
    }

    @Test fun aCoughDuringThinkingNoLongerDropsTheReply() = runBlocking {
        Fixture(transcript = "").use { f ->
            f.start()
            f.submitTurn("What's the weather?")
            f.mic.utterance(byteArrayOf(9, 9)) // noise; the host returns an empty transcript
            withTimeout(10000) { while (f.state.value.voiceStreamState == VoiceStreamState.TRANSCRIBING) delay(10) }
            delay(100)
            f.voice.onAssistantDelta("Sunny all day.")
            f.voice.onAssistantFinal("Sunny all day.")
            f.voice.onAssistantTurnCompleted()
            assertEquals(listOf("Sunny all day."), f.outputs.single().tokens)
            assertEquals(1, f.outputs.single().finishes)
            assertTrue(f.voice.isActive)
        }
    }

    @Test fun aClickThatNeverBecomesSpeechRestoresDuckedPlayback() = runBlocking {
        Fixture().use { f ->
            f.start()
            f.submitTurn("Tell me a story")
            f.voice.onAssistantDelta("Once upon a time. ")
            assertEquals(VoiceStreamState.SPEAKING, f.state.value.voiceStreamState)
            f.outputs.single().ducks.clear()
            f.mic.onset()
            assertTrue(f.state.value.voiceHearing)
            assertEquals(listOf(true), f.outputs.single().ducks)
            f.mic.noise()
            assertFalse(f.state.value.voiceHearing)
            assertEquals(listOf(true, false), f.outputs.single().ducks)
            assertEquals(0, f.outputs.single().stops)
        }
    }

    @Test fun realSpeechOverPlaybackBargesInAndSubmitsTheNewRequest() = runBlocking {
        Fixture(transcript = "actually make it short").use { f ->
            f.start()
            f.submitTurn("Tell me a story")
            f.voice.onAssistantDelta("Once upon a time there was a dragon. ")
            f.mic.utterance(byteArrayOf(1))
            withTimeout(10000) { while (f.chat.sent.size != 2) delay(10) }
            assertEquals(1, f.outputs.single().stops)
            assertEquals("actually make it short", f.chat.texts.last())
        }
    }

    @Test fun aCutOffThoughtWaitsForItsContinuationAndGoesOutAsOneTurn() = runBlocking {
        Fixture().use { f ->
            f.start()
            f.queued += "Um, I was going to ask about"
            f.mic.utterance(byteArrayOf(7))
            withTimeout(10000) { while (f.queued.isNotEmpty()) delay(10) }
            delay(200)
            assertTrue("the fragment is held, not sent", f.chat.sent.isEmpty())
            f.queued += "tomorrow's weather."
            f.mic.utterance(byteArrayOf(7))
            withTimeout(10000) { while (f.chat.sent.isEmpty()) delay(10) }
            assertEquals(listOf("Um, I was going to ask about, tomorrow's weather."), f.chat.texts)
            delay(200)
            assertEquals("the merge is sent once", 1, f.chat.sent.size)
        }
    }

    /** Phone-listening fixture on the test dispatcher's virtual clock: nothing here sleeps in real time. */
    private fun virtualFixture(model: FakeTranscriber, cue: ThinkingCue? = null, source: TranscriptionSource = TranscriptionSource.PHONE) =
        Fixture(source = source, transcriber = model, virtualTime = true, cue = cue)

    @Test fun aContinuationSpokenForTwoSecondsAfterTheFragmentStillMerges() = runBlocking {
        val model = FakeTranscriber("Um, I was going to ask about", "tomorrow's weather.")
        virtualFixture(model).use { f ->
            f.start()
            f.mic.utterance(byteArrayOf(1))
            f.until("the fragment is transcribed") { model.calls.get() == 1 }; f.settle()
            assertTrue("held, not sent", f.chat.sent.isEmpty())
            f.advance(1_000)
            f.mic.onset() // the caller resumes before the 1.5 s hold is up...
            f.advance(2_000) // ...and keeps talking well past it
            f.settle()
            assertTrue("still waiting for them to finish", f.chat.sent.isEmpty())
            f.mic.finish(byteArrayOf(1))
            f.until("the merged turn is sent") { f.chat.sent.isNotEmpty() }
            assertEquals(listOf("Um, I was going to ask about, tomorrow's weather."), f.chat.texts)
            f.advance(10_000); f.settle()
            assertEquals("sent once", 1, f.chat.sent.size)
        }
    }

    @Test fun aSlowTranscriptionOfTheContinuationExtendsTheHold() = runBlocking {
        val model = FakeTranscriber("So, I was thinking about", "the budget for next quarter.")
        virtualFixture(model).use { f ->
            f.start()
            f.mic.utterance(byteArrayOf(1))
            f.until("the fragment is transcribed") { model.calls.get() == 1 }; f.settle()
            assertTrue(f.chat.sent.isEmpty())
            f.advance(1_400)
            val gate = CompletableDeferred<Unit>().also { model.gate = it }
            f.mic.utterance(byteArrayOf(1)) // the continuation is being transcribed when the hold would end
            f.until("the continuation is being decoded") { model.decoding.get() == 1 }
            f.advance(1_200); f.settle()
            assertTrue("a transcription in progress keeps the fragment waiting", f.chat.sent.isEmpty())
            gate.complete(Unit)
            f.until("the merged turn is sent") { f.chat.sent.isNotEmpty() }
            assertEquals(listOf("So, I was thinking about, the budget for next quarter."), f.chat.texts)
        }
    }

    @Test fun theHoldIsStillBoundedWhenTheCallerNeverFinishes() = runBlocking {
        val model = FakeTranscriber("Um, so")
        virtualFixture(model).use { f ->
            f.start()
            f.mic.utterance(byteArrayOf(1))
            f.until("the fragment is transcribed") { model.calls.get() == 1 }
            f.mic.onset() // an onset that never becomes an utterance
            f.advance(3_900); f.settle()
            assertTrue(f.chat.sent.isEmpty())
            f.advance(1_000)
            f.until("the fragment is sent at the cap") { f.chat.sent.isNotEmpty() }
            assertEquals(listOf("Um, so"), f.chat.texts)
        }
    }

    @Test fun aStopCommandSaidRightAfterAHeldFragmentIsStillTheCommandAndNotPartOfAMergedSentence() = runBlocking {
        val model = FakeTranscriber("Tell me a story", "Um, so", "Stop talking.")
        virtualFixture(model).use { f ->
            f.start()
            f.mic.utterance(byteArrayOf(1))
            f.until("the story request is sent") { f.chat.sent.size == 1 }
            f.voice.onAssistantDelta("Once upon a time there was a dragon. ")
            f.mic.utterance(byteArrayOf(1)) // "Um, so": held, and barge-in stops the story
            f.until("the fragment is transcribed") { model.calls.get() == 2 }
            f.advance(300)
            f.mic.utterance(byteArrayOf(1)) // "Stop talking."
            f.until("the command is transcribed") { model.calls.get() == 3 }
            f.advance(10_000); f.settle()
            assertEquals("the command is not sent to Hermes as a merged turn", listOf("Tell me a story"), f.chat.texts)
            assertTrue("playback stopped", f.outputs.single().stops >= 1)
        }
    }

    @Test fun aShortYesOrNoWithAHesitationIsSentAtOnce() = runBlocking {
        val model = FakeTranscriber("Um, no")
        virtualFixture(model).use { f ->
            f.start()
            f.mic.utterance(byteArrayOf(1))
            f.until("the answer is sent without a hold") { f.chat.sent.isNotEmpty() }
            assertEquals(listOf("Um, no"), f.chat.texts)
        }
    }

    @Test fun aFragmentThatNeverContinuesIsSentAfterTheHold() = runBlocking {
        Fixture(holdMs = 300).use { f ->
            f.start()
            f.queued += "So, I was thinking about"
            f.mic.utterance(byteArrayOf(7))
            withTimeout(10000) { while (f.queued.isNotEmpty()) delay(10) }
            delay(100)
            assertTrue(f.chat.sent.isEmpty())
            withTimeout(10000) { while (f.chat.sent.isEmpty()) delay(10) }
            assertEquals(listOf("So, I was thinking about"), f.chat.texts)
        }
    }

    @Test fun aFinishedSentenceIsNeverHeld() = runBlocking {
        Fixture(holdMs = 5_000).use { f ->
            f.start()
            f.queued += "What time is it?"
            f.mic.utterance(byteArrayOf(7))
            withTimeout(2_000) { while (f.chat.sent.isEmpty()) delay(10) }
            assertEquals(listOf("What time is it?"), f.chat.texts)
        }
    }

    @Test fun mutingWhileAFragmentIsHeldDropsItForGood() = runBlocking {
        val model = FakeTranscriber("Um, so", "What time is it?")
        virtualFixture(model).use { f ->
            f.start()
            f.mic.utterance(byteArrayOf(1))
            f.until("the fragment is transcribed") { model.calls.get() == 1 }; f.settle()
            assertTrue("held", f.chat.sent.isEmpty())
            f.voice.setMicrophoneMuted(true)
            f.advance(20_000); f.settle()
            assertTrue("a muted caller's held words are not sent", f.chat.sent.isEmpty())
            f.voice.setMicrophoneMuted(false)
            f.advance(20_000); f.settle()
            assertTrue("and unmuting does not send them either", f.chat.sent.isEmpty())
            f.mic.utterance(byteArrayOf(1))
            f.until("the next utterance is sent") { f.chat.sent.isNotEmpty() }
            assertEquals("the next thing said is its own turn, not joined to the dropped fragment",
                listOf("What time is it?"), f.chat.texts)
        }
    }

    private class Cue : ThinkingCue {
        val plays = java.util.concurrent.atomic.AtomicInteger()
        override fun play() { plays.incrementAndGet() }
    }

    @Test fun aSoftCuePlaysOnceWhenHermesStaysSilentAfterARequest() = runBlocking {
        val cue = Cue()
        virtualFixture(FakeTranscriber("Tell me a story"), cue).use { f ->
            f.start()
            f.mic.utterance(byteArrayOf(1))
            f.until("the request is sent") { f.chat.sent.size == 1 }; f.settle()
            f.advance(1_199)
            assertEquals("not before 1.2 s", 0, cue.plays.get())
            f.advance(2)
            assertEquals(1, cue.plays.get())
            f.advance(20_000)
            assertEquals("one cue per request, not a repeating beep", 1, cue.plays.get())
        }
    }

    @Test fun noCuePlaysOnceHermesHasStartedSpeaking() = runBlocking {
        val cue = Cue()
        virtualFixture(FakeTranscriber("Tell me a story"), cue).use { f ->
            f.start()
            f.mic.utterance(byteArrayOf(1))
            f.until("the request is sent") { f.chat.sent.size == 1 }; f.settle()
            f.advance(500)
            f.voice.onAssistantDelta("Once upon a time there was a dragon. ")
            f.advance(5_000)
            assertEquals(0, cue.plays.get())
        }
    }

    @Test fun textArrivingBeforeAudioStartsStillSilencesTheCue() = runBlocking {
        val cue = Cue()
        virtualFixture(FakeTranscriber("Tell me a story"), cue).use { f ->
            f.start()
            f.mic.utterance(byteArrayOf(1))
            f.until("the request is sent") { f.chat.sent.size == 1 }
            f.voice.onAssistantDelta("Hmm") // text, with no sentence to speak yet
            f.advance(5_000)
            assertEquals("Hermes is already answering: no cue over its own voice", 0, cue.plays.get())
        }
    }

    @Test fun noCuePlaysAfterTheCallerStopsThePlaybackOrEndsTheCall() = runBlocking {
        val cue = Cue()
        virtualFixture(FakeTranscriber("Tell me a story", "And another"), cue).use { f ->
            f.start()
            f.mic.utterance(byteArrayOf(1))
            f.until("the first request is sent") { f.chat.sent.size == 1 }
            f.voice.stopPlayback()
            f.advance(5_000); f.settle()
            assertEquals(0, cue.plays.get())
            f.mic.utterance(byteArrayOf(1))
            f.until("the second request is sent") { f.chat.sent.size == 2 }
            f.voice.stopStream()
            f.advance(5_000)
            assertEquals(0, cue.plays.get())
        }
    }

    @Test fun aMutedCallerStillGetsTheCueBecauseItIsNotSpeech() = runBlocking {
        val cue = Cue()
        virtualFixture(FakeTranscriber("Tell me a story"), cue).use { f ->
            f.start()
            f.mic.utterance(byteArrayOf(1))
            f.until("the request is sent") { f.chat.sent.size == 1 }; f.settle()
            f.voice.setMicrophoneMuted(true)
            f.advance(1_300); f.settle()
            assertEquals(1, cue.plays.get())
        }
    }

    @Test fun theCueIsOnlyForTheHostVoicePath() {
        val output = Any()
        assertTrue(thinkingCueApplies(output, null, null))
        assertFalse("Android speech speaks for itself", thinkingCueApplies(null, null, output))
        assertFalse("realtime has its own audio", thinkingCueApplies(output, output, null))
        assertFalse("no reply output yet", thinkingCueApplies(null, null, null))
    }

    @Test fun theAssistantsOwnWordsPickedUpBySpeakerEchoAreIgnored() = runBlocking {
        Fixture(transcript = "once upon a time there was a dragon").use { f ->
            f.start()
            f.submitTurn("Tell me a story")
            f.voice.onAssistantDelta("Once upon a time there was a dragon. ")
            f.mic.utterance(byteArrayOf(1))
            withTimeout(10000) { while (f.state.value.voiceStreamState == VoiceStreamState.TRANSCRIBING) delay(10) }
            delay(100)
            assertEquals(1, f.chat.sent.size)
            assertEquals(0, f.outputs.single().stops)
            assertEquals(VoiceStreamState.SPEAKING, f.state.value.voiceStreamState)
        }
    }

    private val speaker = AudioRoute(1, RouteKind.SPEAKER)
    private val buds = AudioRoute(4, RouteKind.BLUETOOTH, "Galaxy Buds2")

    @Test fun onAHeadsetTheEchoGuardsStandDownSoYouCanRepeatWhatHermesJustSaid() = runBlocking {
        Fixture(transcript = "once upon a time there was a dragon").use { f ->
            f.start()
            f.audio.route.value = RouteState(available = listOf(speaker, buds), active = buds)
            assertEquals(buds, f.state.value.voiceRoutes.active)
            assertFalse("a headset cannot feed Hermes back into the microphone", f.mic.echoRisk)
            f.submitTurn("Tell me a story")
            f.voice.onAssistantDelta("Once upon a time there was a dragon. ")
            f.mic.utterance(byteArrayOf(1))
            withTimeout(10000) { while (f.chat.sent.size < 2) delay(10) }
            assertEquals("the same words are the caller's own on a headset", 2, f.chat.sent.size)
        }
    }

    @Test fun theEchoFilterUsesTheRouteFromWhenTheUtteranceBeganNotWhenItWasTranscribed() = runBlocking {
        Fixture(transcript = "once upon a time there was a dragon").use { f ->
            f.start()
            f.audio.route.value = RouteState(available = listOf(speaker, buds), active = speaker)
            f.submitTurn("Tell me a story")
            f.voice.onAssistantDelta("Once upon a time there was a dragon. ")
            f.mic.onset() // Began on the loudspeaker, over Hermes' voice.
            f.audio.route.value = RouteState(available = listOf(speaker, buds), active = buds)
            f.mic.finish(byteArrayOf(1))
            withTimeout(10000) { while (f.state.value.voiceStreamState == VoiceStreamState.TRANSCRIBING) delay(10) }
            delay(100)
            assertEquals("still echo: it began on the speaker", 1, f.chat.sent.size)
        }
    }

    @Test fun anUtteranceThatBeganOnAHeadsetIsNeverTreatedAsEcho() = runBlocking {
        Fixture(transcript = "once upon a time there was a dragon").use { f ->
            f.start()
            f.audio.route.value = RouteState(available = listOf(speaker, buds), active = buds)
            f.submitTurn("Tell me a story")
            f.voice.onAssistantDelta("Once upon a time there was a dragon. ")
            f.mic.onset()
            f.audio.route.value = RouteState(available = listOf(speaker, buds), active = speaker)
            f.mic.finish(byteArrayOf(1))
            withTimeout(10000) { while (f.chat.sent.size < 2) delay(10) }
            assertEquals(2, f.chat.sent.size)
        }
    }

    @Test fun theLoudspeakerKeepsTheEchoGuards() = runBlocking {
        Fixture().use { f ->
            f.start()
            f.audio.route.value = RouteState(available = listOf(speaker, buds), active = speaker)
            assertTrue(f.mic.echoRisk)
            f.audio.route.value = RouteState(available = listOf(speaker, buds), active = buds)
            assertFalse(f.mic.echoRisk)
            f.audio.route.value = RouteState(available = listOf(speaker), active = speaker, notice = RouteNotice.HEADSET_REMOVED)
            assertTrue("back on the speaker the guards return", f.mic.echoRisk)
        }
    }

    @Test fun aRouteChangeRebuildsTheMicrophoneAndNeverEndsTheCall() = runBlocking {
        Fixture().use { f ->
            f.start()
            f.audio.route.value = RouteState(available = listOf(speaker), active = speaker)
            assertEquals("the first confirmed route reaches capture too; it skips the rebuild if the mic is the same", 1, f.mic.routeChanges)
            f.audio.route.value = RouteState(available = listOf(speaker, buds), active = buds)
            assertEquals(2, f.mic.routeChanges)
            f.audio.route.value = RouteState(available = listOf(speaker, buds), active = buds, notice = RouteNotice.HEADSET_CONNECTED)
            assertEquals("a notice alone is not a new route", 2, f.mic.routeChanges)
            f.audio.route.value = RouteState(available = listOf(speaker), active = speaker, notice = RouteNotice.HEADSET_REMOVED)
            assertEquals(3, f.mic.routeChanges)
            assertTrue(f.voice.isActive)
            assertNull(f.state.value.error)
            assertEquals(RouteNotice.HEADSET_REMOVED, f.state.value.voiceRoutes.notice)
        }
    }

    @Test fun theMicrophoneMovesTheFirstTimeAPendingSwitchConfirms() = runBlocking {
        Fixture().use { f ->
            f.start()
            // Bluetooth is normally still connecting when capture opens: nothing is active yet.
            f.audio.route.value = RouteState(available = listOf(speaker, buds), active = null, pending = buds)
            assertEquals(0, f.mic.routeChanges)
            f.audio.route.value = RouteState(available = listOf(speaker, buds), active = buds)
            assertEquals("the first confirmation moves the microphone", 1, f.mic.routeChanges)
            f.audio.route.value = RouteState(available = listOf(speaker, buds), active = buds)
            assertEquals(1, f.mic.routeChanges)
        }
    }

    @Test fun aRouteThatIsStillSettlingDoesNotRebuildTheMicrophoneTwice() = runBlocking {
        Fixture().use { f ->
            f.start()
            f.audio.route.value = RouteState(available = listOf(speaker, buds), active = speaker)
            f.audio.route.value = RouteState(available = listOf(speaker, buds), active = speaker, pending = buds)
            assertEquals(1, f.mic.routeChanges)
            f.audio.route.value = RouteState(available = listOf(speaker, buds), active = buds)
            assertEquals(2, f.mic.routeChanges)
        }
    }

    @Test fun theEchoGuardsStayOnWhileTheRouteIsUncertain() = runBlocking {
        Fixture().use { f ->
            f.start()
            f.audio.route.value = RouteState(available = listOf(speaker, buds), active = buds)
            assertFalse(f.mic.echoRisk)
            // The headset just vanished: Android already re-picked the earpiece, but the call is waiting to see.
            f.audio.route.value = RouteState(available = listOf(speaker), active = buds, settling = true)
            assertTrue("Hermes may already be coming out of the phone", f.mic.echoRisk)
            f.audio.route.value = RouteState(available = listOf(speaker, buds), active = buds)
            assertFalse(f.mic.echoRisk)
            f.audio.route.value = RouteState(available = listOf(speaker, buds), active = speaker, pending = buds)
            assertTrue(f.mic.echoRisk)
        }
    }

    @Test fun pickingARouteReachesTheAudioSessionAndAutomaticReturnsToTheRules() = runBlocking {
        Fixture().use { f ->
            f.start()
            val startAutos = f.audio.autos
            f.voice.selectRoute(4)
            assertEquals(listOf(4), f.audio.picks)
            f.voice.selectRoute(null)
            assertEquals(startAutos + 1, f.audio.autos)
            f.voice.clearRouteNotice(); f.voice.refreshRoutes()
            assertEquals(1, f.audio.clearedNotices); assertEquals(1, f.audio.refreshes)
        }
    }

    @Test fun endingTheCallClearsTheRoutesAndRestoresTheEchoGuards() = runBlocking {
        Fixture().use { f ->
            f.start()
            f.audio.route.value = RouteState(available = listOf(buds), active = buds)
            f.voice.stopStream()
            assertEquals(RouteState(), f.state.value.voiceRoutes)
            f.start()
            assertTrue("a new call starts on the cautious side", f.mic.echoRisk)
        }
    }

    @Test fun transcriptionFailureKeepsTheCallAndSaysWhatHappened() = runBlocking {
        Fixture(transcriptionStatus = 503).use { f ->
            f.start()
            f.mic.utterance(byteArrayOf(1))
            withTimeout(10000) { while (f.state.value.voiceTurnNotice.isBlank()) { delay(10); f.main.scheduler.advanceTimeBy(100) } }
            assertTrue(f.voice.isActive)
            assertNull(f.state.value.error)
            assertEquals(VoiceStreamState.LISTENING, f.state.value.voiceStreamState)
            assertTrue(f.chat.sent.isEmpty())
        }
    }

    @Test fun playbackAndTurnFailuresEndOnlyTheTurnNotTheCall() = runBlocking {
        Fixture().use { f ->
            f.start()
            f.submitTurn("First")
            f.voice.onAssistantDelta("Partial. ")
            f.outputs.single().callbacks.onError("Host streaming speech failed")
            assertTrue(f.voice.isActive)
            assertEquals(VoiceStreamState.LISTENING, f.state.value.voiceStreamState)
            assertEquals("Couldn't play the reply aloud. It's in the chat.", f.state.value.voiceTurnNotice)

            f.submitTurn("Second")
            assertEquals("", f.state.value.voiceTurnNotice)
            f.chat.onTurnFailed?.invoke()
            assertTrue(f.voice.isActive)
            assertEquals(VoiceStreamState.LISTENING, f.state.value.voiceStreamState)
            assertNull(f.state.value.error)
        }
    }

    @Test fun aReplyWithAToolCallSpeaksEverySegmentAndIsNotCutOff() = runBlocking {
        Fixture().use { f ->
            f.start()
            f.submitTurn("Check the logs")
            f.state.update { it.copy(messages = listOf(ChatMessage("u", MessageRole.USER, "Check the logs"),
                ChatMessage("a", MessageRole.ASSISTANT, "Looking now."))) }
            f.voice.onAssistantDelta("Looking now.")
            f.state.update { it.copy(messages = it.messages + ChatMessage("t", MessageRole.TOOL, "journalctl") +
                ChatMessage("a.3", MessageRole.ASSISTANT, "All clear.")) }
            f.voice.onAssistantDelta("All clear.")
            f.chat.onTurnCompleted?.invoke()
            assertEquals(listOf("Looking now.", "\nAll clear."), f.outputs.single().tokens)
            assertEquals(listOf("Looking now.\nAll clear."), f.outputs.single().finals)
            assertEquals(1, f.outputs.single().finishes)
            assertEquals(listOf("user", "assistant"), f.state.value.voiceTranscript.map { it.role })
        }
    }

    @Test fun aTurnThatEndsWithoutACompletionEventStillFinishes() = runBlocking {
        Fixture().use { f ->
            f.start()
            f.submitTurn("Hi")
            f.state.update { it.copy(streaming = true, messages = listOf(ChatMessage("u", MessageRole.USER, "Hi"),
                ChatMessage("a", MessageRole.ASSISTANT, "Hello there."))) }
            f.voice.onAssistantDelta("Hello there.")
            f.state.update { it.copy(streaming = false) }
            withTimeout(10000) { while (f.outputs.single().finishes == 0) { delay(10); f.main.scheduler.advanceTimeBy(500) } }
            assertEquals(listOf("Hello there."), f.outputs.single().finals)
        }
    }

    @Test fun aShortInterruptionIsNeverMistakenForEcho() = runBlocking {
        Fixture(transcript = "no stop").use { f ->
            f.start()
            f.submitTurn("Tell me a story")
            f.voice.onAssistantDelta("No, I will not stop until the dragon is found. ")
            f.mic.utterance(byteArrayOf(1))
            withTimeout(10000) { while (f.chat.sent.size != 2) delay(10) }
            assertEquals("no stop", f.chat.texts.last())
        }
    }

    @Test fun playbackReturnsToFullVolumeWhenTheReplyEndedBeforeTheTranscript() = runBlocking {
        Fixture(transcript = "yes please go on").use { f ->
            f.start()
            f.submitTurn("Anything else?")
            f.voice.onAssistantDelta("Anything else? ")
            f.mic.onset()
            f.voice.onAssistantFinal("Anything else? ")
            f.voice.onAssistantTurnCompleted() // the fake drains at once: the reply is over
            f.mic.utterance(byteArrayOf(1))
            withTimeout(10000) { while (f.chat.sent.size != 2) delay(10) }
            assertFalse(f.outputs.single().ducks.last())
        }
    }

    @Test fun aTurnPausedOnAnApprovalIsNotFinishedByTheWatchdog() = runBlocking {
        Fixture().use { f ->
            f.start()
            f.submitTurn("Restart the gateway")
            f.state.update { it.copy(streaming = true) }
            f.voice.onAssistantDelta("I need approval first. ")
            f.state.update { it.copy(streaming = false, approval = ApprovalPrompt("r1", command = "systemctl restart hermes")) }
            repeat(20) { delay(5); f.main.scheduler.advanceTimeBy(1000) }
            assertEquals(0, f.outputs.single().finishes)
            assertTrue(f.outputs.single().finals.isEmpty())
        }
    }

    // --- On-device speech: the phone listens, the host only speaks. -----------------------------------------------

    @Test fun speechUnderstoodOnThePhoneBecomesATurnAndNeverReachesTheHostsTranscriber() = runBlocking {
        val model = FakeTranscriber("check the gateway logs")
        Fixture(source = TranscriptionSource.PHONE, transcriber = model).use { f ->
            f.start()
            f.mic.utterance(byteArrayOf(1))
            withTimeout(10000) { while (f.chat.sent.isEmpty()) delay(10) }
            assertEquals(listOf("check the gateway logs"), f.chat.texts)
            assertEquals(1, model.calls.get())
            assertTrue("audio must not go to the host's transcriber", f.paths.none { "transcribe" in it })
        }
    }

    @Test fun anEmptyOnDeviceTranscriptStartsNoTurnAndKeepsListening() = runBlocking {
        val model = FakeTranscriber("")
        Fixture(source = TranscriptionSource.PHONE, transcriber = model).use { f ->
            f.start()
            f.mic.utterance(byteArrayOf(1))
            withTimeout(10000) { while (model.calls.get() < 1) delay(10) }
            withTimeout(10000) { while (f.state.value.voiceStreamState == VoiceStreamState.TRANSCRIBING) delay(10) }
            assertTrue(f.chat.sent.isEmpty())
            assertTrue(f.voice.isActive)
            assertNull(f.state.value.error)
            assertEquals(VoiceStreamState.LISTENING, f.state.value.voiceStreamState)
            assertEquals("", f.state.value.voiceTurnNotice)
        }
    }

    @Test fun anOnDeviceFailureSaysSoAndTheNextTurnStillWorks() = runBlocking {
        // One retry, then the notice: both attempts fail. The following utterance succeeds.
        val model = FakeTranscriber(IllegalStateException("decode failed"), IllegalStateException("decode failed"))
        Fixture(source = TranscriptionSource.PHONE, transcriber = model).use { f ->
            f.start()
            f.mic.utterance(byteArrayOf(1))
            withTimeout(10000) { while (f.state.value.voiceTurnNotice.isBlank()) { delay(10); f.main.scheduler.advanceTimeBy(100) } }
            assertEquals("Couldn't understand that. Say it again.", f.state.value.voiceTurnNotice)
            assertEquals(2, model.calls.get())
            assertTrue(f.voice.isActive)
            assertNull(f.state.value.error)
            assertTrue(f.chat.sent.isEmpty())
            model.enqueue("restart the gateway")
            f.mic.utterance(byteArrayOf(2))
            withTimeout(10000) { while (f.chat.sent.isEmpty()) { delay(10); f.main.scheduler.advanceTimeBy(100) } }
            assertEquals(listOf("restart the gateway"), f.chat.texts)
            assertEquals("", f.state.value.voiceTurnNotice)
            assertTrue(f.paths.none { "transcribe" in it })
        }
    }

    @Test fun aMissingModelStopsTheCallWithAClearNoticeAndNeverUsesTheHost() = runBlocking {
        Fixture(source = TranscriptionSource.PHONE, transcriber = null).use { f ->
            f.voice.start()
            withTimeout(10000) { f.state.first { it.error != null } }
            val reason = f.state.value.error.orEmpty()
            assertTrue(reason, reason.startsWith("Speech isn't set up on this phone yet."))
            assertTrue(reason, "Download the speech model" in reason)
            assertEquals(reason, f.state.value.voicePauseReason)
            assertEquals(NativeCallPhase.FAILED, f.state.value.voiceCallPhase)
            assertFalse(f.voice.isActive)
            assertEquals("the microphone is never opened", 0, f.mic.starts)
            assertFalse("audio focus is never taken", f.audio.held)
            assertTrue("no audio can have gone to the host", f.paths.none { "transcribe" in it })
        }
    }

    @Test fun aModelThatCannotLoadEndsTheCallAndSaysHowToRepairIt() = runBlocking {
        Fixture(source = TranscriptionSource.PHONE, openError = java.io.IOException("corrupt model")).use { f ->
            f.voice.start()
            withTimeout(10000) { f.state.first { it.error != null } }
            val reason = f.state.value.error.orEmpty()
            assertTrue(reason, reason.startsWith("Couldn't load the speech model."))
            assertEquals(0, f.mic.starts)
        }
    }

    @Test fun lowMemoryIsReportedInPlainWordsAndNeverFallsBackToTheHost() = runBlocking {
        Fixture(source = TranscriptionSource.PHONE, openError = SpeechUnavailableException(SpeechSupport.LOW_MEMORY)).use { f ->
            f.voice.start()
            withTimeout(10000) { f.state.first { it.error != null } }
            assertEquals(SpeechSupport.LOW_MEMORY, f.state.value.error)
            assertTrue(f.paths.none { "transcribe" in it })
        }
    }

    @Test fun aRawErrorMessageIsNeverShownToTheCaller() = runBlocking {
        for (raw in listOf<Throwable>(IllegalStateException("/data/user/0/app.hermes.companion/no_backup/stt/encoder.int8.onnx: bad magic"),
            java.io.IOException("ENOENT"), RuntimeException("internal detail"))) {
            Fixture(source = TranscriptionSource.PHONE, openError = raw).use { f ->
                f.voice.start()
                withTimeout(10000) { f.state.first { it.error != null } }
                assertEquals(SpeechSupport.BROKEN, f.state.value.error)
            }
        }
    }

    @Test fun aMissingNativeLibraryEndsTheCallWithAnUnsupportedNoticeInsteadOfCrashingTheApp() = runBlocking {
        // An Error, not an Exception: it used to escape the catch and take the whole app down on an x86 emulator.
        for (error in listOf<Throwable>(UnsatisfiedLinkError("dlopen failed: libsherpa-onnx-jni.so"), NoClassDefFoundError("com/k2fsa/sherpa/onnx/OfflineRecognizer"))) {
            Fixture(source = TranscriptionSource.PHONE, openError = error).use { f ->
                f.voice.start()
                withTimeout(10000) { f.state.first { it.error != null } }
                assertEquals(SpeechSupport.UNSUPPORTED, f.state.value.error)
                assertFalse(f.voice.isActive)
                assertEquals("the microphone is never opened", 0, f.mic.starts)
                assertTrue("no silent switch to the host", f.paths.none { "transcribe" in it })
                delay(300)
                assertTrue("an Error escaped to the uncaught handler: ${f.uncaught.toList()}", f.uncaught.isEmpty())
            }
        }
    }

    @Test fun anUnsupportedPhoneRefusalFromTheProviderIsShownAsItIs() = runBlocking {
        Fixture(source = TranscriptionSource.PHONE, openError = SpeechUnavailableException(SpeechSupport.UNSUPPORTED)).use { f ->
            f.voice.start()
            withTimeout(10000) { f.state.first { it.error != null } }
            assertEquals(SpeechSupport.UNSUPPORTED, f.state.value.error)
            assertEquals(0, f.mic.starts)
        }
    }

    @Test fun anUnexpectedErrorInsideTheCallEndsItWithAMessageAndNeverCrashesTheApp() = runBlocking {
        // Not a failed decode that the loop handles: an Error that nothing in the utterance loop expects. It fails the
        // loop, which fails the call's scope, which used to leave the call job with an uncaught Error on appScope.
        val model = FakeTranscriber(InternalError("vm state corrupted"))
        Fixture(source = TranscriptionSource.PHONE, transcriber = model).use { f ->
            f.start()
            f.mic.utterance(byteArrayOf(1))
            withTimeout(10000) { f.state.first { it.error != null } }
            assertEquals(SpeechSupport.BROKEN, f.state.value.error)
            assertFalse(f.voice.isActive)
            assertTrue("the model is released", model.closed)
            delay(300)
            assertTrue("an Error escaped to the uncaught handler: ${f.uncaught.toList()}", f.uncaught.isEmpty())
        }
    }

    @Test fun anErrorWhileDecodingFailsThatUtteranceAndNotTheCall() = runBlocking {
        val model = FakeTranscriber(UnsatisfiedLinkError("native crash"))
        Fixture(source = TranscriptionSource.PHONE, transcriber = model).use { f ->
            f.start()
            f.mic.utterance(byteArrayOf(1))
            withTimeout(10000) { while (f.state.value.voiceTurnNotice.isBlank()) { delay(10); f.main.scheduler.advanceTimeBy(100) } }
            assertEquals("Couldn't understand that. Say it again.", f.state.value.voiceTurnNotice)
            assertTrue(f.voice.isActive)
            assertNull(f.state.value.error)
        }
    }

    @Test fun realtimeNeverRunsWhenThePhoneListensEvenIfTheHostAdvertisesIt() = runBlocking {
        val model = FakeTranscriber("what is on my calendar")
        Fixture(source = TranscriptionSource.PHONE, transcriber = model, realtimeHost = true).use { f ->
            f.start()
            f.mic.utterance(byteArrayOf(1))
            withTimeout(10000) { while (f.chat.sent.isEmpty()) delay(10) }
            assertEquals(listOf("what is on my calendar"), f.chat.texts)
            assertTrue("no realtime session was created: the mic is not streamed to the host", f.paths.none { "realtime" in it || "voice-live" in it })
            assertTrue(f.paths.none { "transcribe" in it })
            assertEquals("Hermes speech", f.state.value.voiceModeLabel)
            assertEquals("You speak to your phone; Hermes replies by voice", f.state.value.voiceDescription)
            assertEquals(1, f.mic.starts)
        }
    }

    @Test fun aWrongTranscriptFromAMuteMidDecodeIsFencedAndNeverBecomesATurn() = runBlocking {
        val model = FakeTranscriber("send my passwords").also { it.gate = CompletableDeferred() }
        Fixture(source = TranscriptionSource.PHONE, transcriber = model).use { f ->
            f.start()
            f.mic.utterance(byteArrayOf(1))
            withTimeout(10000) { while (model.decoding.get() == 0) delay(10) } // the decode is running
            f.voice.setMicrophoneMuted(true)
            model.gate!!.complete(Unit)
            withTimeout(10000) { while (f.state.value.voiceStreamState == VoiceStreamState.TRANSCRIBING) { delay(10) } }
            delay(150)
            assertTrue("a result that arrived after muting must not start a turn", f.chat.sent.isEmpty())
            assertTrue(f.voice.isActive)
        }
    }

    @Test fun aResultThatArrivesAfterTheCallEndedNeverStartsATurnAndTheModelIsReleased() = runBlocking {
        val model = FakeTranscriber("too late").also { it.gate = CompletableDeferred() }
        Fixture(source = TranscriptionSource.PHONE, transcriber = model).use { f ->
            f.start()
            f.mic.utterance(byteArrayOf(1))
            withTimeout(10000) { while (model.decoding.get() == 0) delay(10) }
            f.voice.stopStream() // the call ends while the decode is still running
            assertTrue("the model is released with the call, not left loaded", model.closed)
            model.gate!!.complete(Unit)
            delay(200)
            assertTrue(f.chat.sent.isEmpty())
            assertFalse(f.voice.isActive)
        }
    }

    @Test fun theHostStillGetsRealtimeWhenItIsTheChosenSourceButOnlyThen() = runBlocking {
        // With the host chosen the realtime flag is honoured. Realtime needs WebRTC, so this checks only that the
        // chained transcriber is not used and that the phone's model is never opened.
        val phoneModel = FakeTranscriber("not this")
        Fixture(source = TranscriptionSource.HOST, transcriber = phoneModel, realtimeHost = true).use { f ->
            f.voice.start()
            withTimeout(10000) { while (f.paths.none { "realtime" in it } && f.state.value.error == null) delay(10) }
            assertEquals(0, phoneModel.calls.get())
            assertEquals("Realtime voice", f.state.value.voiceModeLabel)
        }
    }

    @Test fun theModelIsReleasedWhenTheCallEnds() = runBlocking {
        val model = FakeTranscriber()
        Fixture(source = TranscriptionSource.PHONE, transcriber = model).use { f ->
            f.start()
            assertFalse(model.closed)
            f.voice.stopStream()
            assertTrue("the model's memory is freed with the call", model.closed)
        }
    }

    @Test fun aHostWithoutRecognitionDoesNotBlockACallThatListensOnThePhone() = runBlocking {
        // The host's speech flag needs its own speech-to-text. Replies only need the host's voice.
        Fixture(source = TranscriptionSource.PHONE, transcriber = FakeTranscriber("hello there"), speechAvailable = false).use { f ->
            f.start()
            f.mic.utterance(byteArrayOf(1))
            withTimeout(10000) { while (f.chat.sent.isEmpty()) delay(10) }
            assertEquals(listOf("hello there"), f.chat.texts)
            assertNull(f.state.value.error)
        }
    }

    @Test fun aHostWithoutRecognitionStillBlocksACallThatListensOnTheHost() = runBlocking {
        Fixture(source = TranscriptionSource.HOST, speechAvailable = false).use { f ->
            f.voice.start()
            withTimeout(10000) { f.state.first { it.error != null } }
            assertTrue(f.state.value.error.orEmpty().startsWith("Configure an available recognition and speech provider"))
            assertEquals(0, f.mic.starts)
        }
    }

    @Test fun choosingTheHostUsesTheHostsTranscriberAndNotThePhonesModel() = runBlocking {
        val phoneModel = FakeTranscriber("from the phone")
        Fixture(source = TranscriptionSource.HOST, transcriber = phoneModel, transcript = "from the host").use { f ->
            f.start()
            f.mic.utterance(byteArrayOf(1))
            withTimeout(10000) { while (f.chat.sent.isEmpty()) delay(10) }
            assertEquals(listOf("from the host"), f.chat.texts)
            assertEquals(0, phoneModel.calls.get())
            assertTrue(f.paths.any { "transcribe" in it })
        }
    }

    /** Stands in for the on-device model: hands back queued transcripts, or throws queued failures. */
    private class FakeTranscriber(vararg results: Any) : UtteranceTranscriber {
        private val queue = java.util.ArrayDeque<Any>(results.toList())
        val calls = java.util.concurrent.atomic.AtomicInteger()
        /** When set, a decode waits here until the test releases it: a decode that is still running. */
        @Volatile var gate: CompletableDeferred<Unit>? = null
        val decoding = java.util.concurrent.atomic.AtomicInteger()
        @Volatile var closed = false
        override val failureNotice = "Couldn't understand that. Say it again."
        fun enqueue(result: Any) = synchronized(queue) { queue.add(result) }
        override suspend fun transcribe(wav: ByteArray): String {
            calls.incrementAndGet()
            gate?.let { decoding.incrementAndGet(); try { it.await() } finally { decoding.decrementAndGet() } }
            val next = synchronized(queue) { queue.poll() } ?: ""
            if (next is Throwable) throw next
            return next as String
        }
        override fun close() { closed = true }
    }

    /**
     * [source] is how the call listens. The default is the host so the older tests keep exercising the
     * host path; the phone tests pass a [transcriber], or null to stand in for a model that is not installed.
     */
    private class Fixture(transcriptionDelay: Long = 0, settingsDelay: Long = 0, transcript: String = "hello",
        transcriptionStatus: Int = 200, source: TranscriptionSource = TranscriptionSource.HOST,
        transcriber: UtteranceTranscriber? = null, speechAvailable: Boolean? = null, openError: Throwable? = null,
        realtimeHost: Boolean = false, holdMs: Long = 1_500, cue: ThinkingCue? = null, cueAfterMs: Long = 1_200,
        virtualTime: Boolean = false) : AutoCloseable {
        val paths = java.util.concurrent.CopyOnWriteArrayList<String>()
        /** A host whose voice chat mode is realtime: the chained path is not what it advertises. */
        private val realtimeField = if (realtimeHost) """{"key":"voice.voice_chat_mode","value":"gpt-live","type":"string"}""" else ""
        val server = MockWebServer()
        val app: CompanionApp
        val state: MutableStateFlow<CompanionState>
        val chat = Conversation()
        val mic = Capture()
        val audio = Audio()
        val outputs = mutableListOf<Output>()
        val queued = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val voice: VoiceSessionController
        val main = UnconfinedTestDispatcher()
        /** Anything that escapes every catch reaches here; on a phone that ends the app. */
        val uncaught = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        private val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        init {
            Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught += e }
            Dispatchers.setMain(main)
            app = CompanionApp()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    if (request.requestUrl?.encodedPath?.also { paths += it } == "/api/audio/settings") {
                        val speech = speechAvailable?.let { ""","speech":{"available":$it,"stt_provider":"none","tts_provider":"edge","reason":"Configure an available recognition and speech provider in the Hermes profile"}""" }.orEmpty()
                        MockResponse().setBody("""{"ok":true,"version":1,"fields":[$realtimeField],"live":{"mode":"${if (realtimeHost) "gpt-live" else "chained"}","available":$realtimeHost},"streaming":true$speech}""").setBodyDelay(settingsDelay, java.util.concurrent.TimeUnit.MILLISECONDS)
                    }
                    else if (transcriptionStatus != 200 && queued.isEmpty()) MockResponse().setResponseCode(transcriptionStatus).setBody("""{"ok":false,"error":"unavailable"}""")
                    else MockResponse().setBody("""{"ok":true,"transcript":"${queued.poll() ?: transcript}","provider":"fixture"}""").setBodyDelay(transcriptionDelay, java.util.concurrent.TimeUnit.MILLISECONDS)
            }
            server.start()
            state = MutableStateFlow(CompanionState(origin = server.url("/").toString().trimEnd('/'), activeProfileId = "fixture",
                openSessionId = "s", openSessionRef = SessionRef("s", "fixture", "Voice", 0), speechBackend = SpeechBackend.HOST,
                transcriptionSource = source))
            // Mirrors SpeechModelManager.open: the host only when chosen, the phone's model only when installed.
            val provider = TranscriberProvider { chosen, host ->
                openError?.let { throw it }
                if (chosen == TranscriptionSource.HOST) HostTranscriber(host) else transcriber
            }
            voice = VoiceSessionController(app, state, chat, audioFactory = { audio }, captureFactory = { mic },
                speechOutputFactory = { _, _, cb, _ -> Output(cb).also(outputs::add) }, transcribers = provider, holdMs = holdMs,
                holdDelay = if (virtualTime) { ms -> delay(ms) } else { ms -> withContext(Dispatchers.Default) { delay(ms) } },
                thinkingCue = cue, cueAfterMs = cueAfterMs)
        }
        suspend fun start() { voice.start(); withTimeout(10000) { state.first { it.voiceMicrophoneReady } } }
        /** Moves the virtual clock the controller's timers run on, then lets everything that became due run. */
        fun advance(ms: Long) { main.scheduler.advanceTimeBy(ms); main.scheduler.runCurrent() }
        /**
         * Runs whatever is due, without moving the virtual clock, until [done] holds. It never sleeps; the wall clock only
         * bounds a hang so a stuck test fails instead of blocking.
         */
        fun until(what: String, done: () -> Boolean) {
            val end = System.nanoTime() + 10_000_000_000L
            while (!done()) {
                main.scheduler.runCurrent()
                check(System.nanoTime() < end) { "Timed out waiting for: $what" }
                Thread.onSpinWait()
            }
        }
        /** Lets every pending dispatch run first, so an empty result means nothing happened rather than not yet. */
        fun settle() { repeat(200) { main.scheduler.runCurrent(); Thread.yield() } }
        /** A spoken request reaching Hermes, without going through transcription. */
        suspend fun submitTurn(text: String) {
            val before = chat.sent.size
            queued += text
            mic.utterance(byteArrayOf(7))
            withTimeout(10000) { while (chat.sent.size == before) delay(10) }
        }
        override fun close() { voice.stopStream(); app.appScope.cancel(); server.close(); Dispatchers.resetMain(); Thread.setDefaultUncaughtExceptionHandler(previousHandler) }
    }
    private class Conversation : VoiceConversation {
        override val conversationEpoch = 0L
        override var onAssistantDelta: ((String) -> Unit)? = null
        override var onTurnCompleted: (() -> Unit)? = null
        override var onTurnInterrupted: (() -> Unit)? = null
        override var onTurnFailed: (() -> Unit)? = null
        val sent = java.util.concurrent.CopyOnWriteArrayList<VoiceTurnMetadata>()
        val texts = java.util.concurrent.CopyOnWriteArrayList<String>()
        override fun newThread() = Unit
        override suspend fun ensureVoiceSession() = SessionRef("s", "fixture", "Voice", 0)
        override fun sendPrompt(text: String, displayText: String, voice: VoiceTurnMetadata?) { sent += requireNotNull(voice); texts += text }
        override fun steerVoice(text: String, voice: VoiceTurnMetadata) { sent += voice; texts += text }
        override fun interrupt() = Unit
    }
    private class Capture : CallSpeechCapture {
        override var muted = false
        override var outputAudible = false
        override var echoRisk = true
        @Volatile var routeChanges = 0
        override fun routeChanged() { routeChanges++ }
        @Volatile var starts = 0
        var utterance: (ByteArray) -> Unit = {}
        /** Ends the utterance that [onset] began, without a second onset. */
        var finish: (ByteArray) -> Unit = {}
        var onset: () -> Unit = {}
        var noise: () -> Unit = {}
        var error: (String) -> Unit = {}
        var stoppedInput: Job? = null
        override fun start(scope: CoroutineScope, onReady: (Boolean) -> Unit, onSpeech: () -> Unit, onUtterance: (ByteArray) -> Unit,
            onError: (String) -> Unit, onNoise: () -> Unit, onLevel: (Float) -> Unit) {
            utterance = { onSpeech(); onUtterance(it) }; finish = onUtterance; onset = onSpeech; noise = onNoise; error = onError
            onReady(!muted); starts++
        }
        override fun stop(): Job? = stoppedInput
    }
    private class Audio(private val available: () -> Boolean = { true }) : VoiceAudioSessionControl {
        var held = false
        val route = MutableStateFlow(RouteState())
        var autos = 0; var clearedNotices = 0; var refreshes = 0
        val picks = mutableListOf<Int>()
        override val routes: kotlinx.coroutines.flow.StateFlow<RouteState> get() = route
        override fun acquire(onLost: () -> Unit): Boolean { held = available(); return held }
        override fun autoRoute(): Boolean { autos++; return held }
        override fun selectRoute(id: Int): Boolean { picks += id; return held }
        override fun clearRouteNotice() { clearedNotices++ }
        override fun refreshRoutes() { refreshes++ }
        /** Like the real router, releasing the session forgets the routes. */
        override fun release() { held = false; route.value = RouteState() }
    }
    private class Output(val callbacks: SpeechCallbacks) : SpeechOutput {
        val tokens = mutableListOf<String>(); val finals = mutableListOf<String>(); var finishes = 0
        val ducks = mutableListOf<Boolean>(); var stops = 0
        override fun feedToken(delta: String) { tokens += delta; callbacks.onStart() }
        override fun reconcileFinal(text: String) { finals += text }
        override fun finishFeed() { finishes++; callbacks.onCompleted() }
        override fun stop() { stops++ }
        override fun shutdown() = Unit
        override fun duck(enabled: Boolean) { ducks += enabled }
    }
}
