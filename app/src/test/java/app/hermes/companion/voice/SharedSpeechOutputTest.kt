package app.hermes.companion.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedSpeechOutputTest {
    private class Engine(val onStart: () -> Unit, val onCompleted: () -> Unit, val onError: (String) -> Unit) : SpeechOutput {
        val fed = mutableListOf<String>()
        var stops = 0
        var shutdowns = 0
        var ducked: Boolean? = null
        override fun feedToken(delta: String) { fed += delta }
        override fun finishFeed() { fed += "<finish>" }
        override fun stop() { stops++ }
        override fun shutdown() { shutdowns++ }
        override fun duck(enabled: Boolean) { ducked = enabled }
    }

    private val built = mutableListOf<Engine>()
    private val shared = SharedSpeechOutput { start, completed, error -> Engine(start, completed, error).also(built::add) }

    private class Events {
        val log = mutableListOf<String>()
        val callbacks = SpeechCallbacks({ log += "start" }, { log += "completed" }, { log += "error:$it" })
    }

    @Test fun oneEngineServesEveryReplyOfTheCall() {
        val first = shared.lend(Events().callbacks)
        first.feedToken("One. ")
        first.shutdown()
        val second = shared.lend(Events().callbacks)
        second.feedToken("Two. ")
        assertEquals("the phone's engine is created once, not once per reply", 1, built.size)
        assertEquals(listOf("One. ", "Two. "), built.single().fed)
    }

    @Test fun finishingAReplyStopsTheEngineButNeverShutsItDown() {
        val lease = shared.lend(Events().callbacks)
        lease.shutdown()
        assertEquals(1, built.single().stops)
        assertEquals(0, built.single().shutdowns)
        shared.close()
        assertEquals("ending the call releases it", 1, built.single().shutdowns)
    }

    @Test fun engineEventsReachOnlyTheReplyThatCurrentlyHoldsIt() {
        val first = Events(); val second = Events()
        val a = shared.lend(first.callbacks)
        built.single().onStart()
        a.shutdown()
        built.single().onCompleted() // a late event from the finished reply
        assertEquals(listOf("start"), first.log)
        shared.lend(second.callbacks)
        built.single().onStart(); built.single().onError("x")
        assertEquals(listOf("start"), first.log)
        assertEquals(listOf("start", "error:x"), second.log)
    }

    @Test fun anOldLeaseCannotFeedOrStopTheNextRepliesSpeech() {
        val old = shared.lend(Events().callbacks)
        val next = shared.lend(Events().callbacks)
        old.feedToken("stale")
        old.stop()
        old.duck(true)
        assertTrue(built.single().fed.isEmpty())
        assertEquals("only the lend itself stopped the previous reply's speech", 1, built.single().stops)
        assertEquals(null, built.single().ducked)
        next.feedToken("fresh")
        next.duck(true)
        assertEquals(listOf("fresh"), built.single().fed)
        assertEquals(true, built.single().ducked)
    }

    @Test fun afterTheCallEndsANewLendBuildsAFreshEngine() {
        shared.lend(Events().callbacks)
        shared.close()
        shared.lend(Events().callbacks)
        assertEquals(2, built.size)
        assertFalse(built[0] === built[1])
    }
}
