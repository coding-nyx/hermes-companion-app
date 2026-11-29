package app.hermes.companion.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TurnMergeTest {
    private val unfinished = listOf(
        "Um, I was going to ask about",
        "um I was going to ask about tomorrow",
        "I think we should go with the second one so that",
        "and then there is the question of the",
        "I wanted it to be like",
        "I wanted to know whether the build, and",
        "So,",
        "Hold on...",
        "Can you check the",
        "Uh",
        "Well, I think that",
    )
    private val finished = listOf(
        "Hello",
        "Yes.",
        "What's the weather like where I am?",
        "Set a reminder for 6 pm to call mom.",
        "Actually make it short",
        "No, the other one.",
        "Stop!",
        "Check the gateway logs",
        "Uh, set a timer.",
        "Um, I was going to ask about, uh, tomorrow.",
        "Mm-hmm.",
        "uh-huh",
        "Mhm",
        "Uh-uh.",
        "So.",
        "Well.",
        "Like that.",
        "Do it then",
        "Is that from",
        "Yes please go on",
        "Please log in",
        "That is what I meant.",
        "",
    )

    @Test fun unfinishedTranscriptsAreHeld() {
        for (text in unfinished) assertTrue("should hold: $text", TurnMerge.looksIncomplete(text))
    }

    @Test fun finishedTranscriptsAreSentAtOnce() {
        for (text in finished) assertFalse("should send: $text", TurnMerge.looksIncomplete(text))
    }

    @Test fun aFragmentAndItsContinuationJoinIntoOneTurn() {
        assertEquals("Um, I was going to ask about, tomorrow's weather.", TurnMerge.merge("Um, I was going to ask about", "tomorrow's weather."))
        assertEquals("So, what next?", TurnMerge.merge("So,", "what next?"))
        assertEquals("Hold on, I have it.", TurnMerge.merge("Hold on...", "I have it."))
        assertEquals("Only this", TurnMerge.merge("", "Only this"))
        assertEquals("Only this", TurnMerge.merge("Only this", ""))
    }

    @Test fun shortCommandsAreNeverHeld() {
        for (text in listOf("Um, no", "Uh, yes", "Stop", "Cancel", "Pause", "Um, stop", "Yeah um okay", "No, the", "Uh, cancel that")) {
            assertFalse("should send at once: $text", TurnMerge.looksIncomplete(text))
        }
    }

    @Test fun controlPhrasesAreRecognisedOnTheirOwn() {
        assertEquals(TurnMerge.Control.STOP_SPEAKING, TurnMerge.control("Stop talking."))
        assertEquals(TurnMerge.Control.STOP_SPEAKING, TurnMerge.control("stop speaking"))
        assertEquals(TurnMerge.Control.CANCEL_TASK, TurnMerge.control("Cancel that task!"))
        assertEquals(TurnMerge.Control.CANCEL_TASK, TurnMerge.control("cancel the task"))
        assertNull(TurnMerge.control("Um, so, stop talking."))
        assertNull(TurnMerge.control("please stop talking about that"))
    }

    @Test fun theHoldNeverExceedsTheDocumentedBound() {
        assertTrue(TurnMerge.HOLD_MS <= 1_500)
    }

    @Test fun theEndOfSpeechWaitStaysWithinTheSettingAndTheDocumentedWindow() {
        for (base in listOf(600, 900, 1400)) for (audible in listOf(false, true))
            for (voiced in listOf(0, 400, 600, 999, 1_000, 2_500, 4_000, 4_020, 10_000, 29_000)) {
                val wait = adaptiveQuietMs(base, voiced, audible)
                assertTrue("base=$base voiced=$voiced wait=$wait", wait in 600..1_400)
                assertTrue("never more than 300 ms above the setting", wait <= base + 300)
                assertTrue("never more than 200 ms below the setting", wait >= base - 200)
            }
        assertEquals("a hesitation of a second or so waits longer", 1_200, adaptiveQuietMs(900, 800, false))
        assertEquals("a normal sentence uses the setting", 900, adaptiveQuietMs(900, 2_500, false))
        assertEquals("a long monologue ends sooner", 700, adaptiveQuietMs(900, 6_000, false))
        assertEquals("the fastest setting never drops below 600", 600, adaptiveQuietMs(600, 6_000, false))
        assertEquals("the slowest setting is capped at 1.4 s", 1_400, adaptiveQuietMs(1400, 800, false))
    }

    @Test fun aShortWordLikeStopOrYesIsNeverMadeToWaitLonger() {
        assertEquals("under 0.6 s of speech is a command-sized word", 900, adaptiveQuietMs(900, 400, false))
        assertEquals("and so is anything said over Hermes talking", 900, adaptiveQuietMs(900, 800, true))
    }
}
