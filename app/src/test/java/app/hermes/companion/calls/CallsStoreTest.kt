package app.hermes.companion.calls

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.hermes.companion.domain.CallRecord
import app.hermes.companion.domain.CallTrigger
import app.hermes.companion.domain.QuietHours
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
class CallsStoreTest {
    private fun store(name: String = "store-${System.nanoTime()}") =
        CallsStore(ApplicationProvider.getApplicationContext<Application>().getSharedPreferences(name, 0))

    @Test fun everythingIsOffByDefault() {
        val policy = store().policy()
        assertFalse(policy.enabled)
        assertTrue(policy.hosts.isEmpty())
        assertEquals(QuietHours(true, 22 * 60, 8 * 60), policy.quiet)
        assertEquals("", store().pushServer)
    }

    @Test fun consentIsKeptPerHostAndSurvivesARestart() {
        val name = "persist-${System.nanoTime()}"
        store(name).apply {
            setEnabled(true)
            setAgent("http://lab:9120", "coder", true, 5L)
            setAgent("http://home:9120", "writer", true, 6L)
            setSchedule("http://lab:9120", "daily", true)
            setQuiet(QuietHours(false, 60, 120))
        }
        val policy = store(name).policy()
        assertTrue(policy.enabled)
        assertEquals(setOf("coder"), policy.consentFor("http://lab:9120").agents)
        assertEquals(setOf("writer"), policy.consentFor("http://home:9120").agents)
        assertEquals(setOf("daily"), policy.consentFor("http://lab:9120").schedules)
        assertEquals(QuietHours(false, 60, 120), policy.quiet)
        assertEquals(emptySet<String>(), policy.consentFor("http://unknown").agents)
    }

    @Test fun switchingAnAgentOnClearsItsPauseAndOffLeavesNoConsent() {
        val s = store()
        s.setAgent("o", "coder", true, 100L)
        assertEquals(100L, s.policy().consentFor("o").pauseClearedAtMs["coder"])
        s.setAgent("o", "coder", false, 200L)
        assertFalse("coder" in s.policy().consentFor("o").agents)
        assertEquals("turning it off does not clear a pause", 100L, s.policy().consentFor("o").pauseClearedAtMs["coder"])
        s.clearPause("o", "coder", 300L)
        assertEquals(300L, s.policy().consentFor("o").pauseClearedAtMs["coder"])
    }

    @Test fun historyIsNewestFirstUpdatesInPlaceAndIsCapped() {
        val s = store()
        repeat(120) { s.record(CallRecord("r$it", "o", "coder", "coder", "x", CallTrigger.CHAT, it.toLong(), "answered")) }
        assertEquals(100, s.history().size)
        assertEquals("r119", s.history().first().id)
        s.record(CallRecord("r119", "o", "coder", "coder", "x", CallTrigger.CHAT, 119L, "missed"))
        assertEquals("missed", s.history().first { it.id == "r119" }.outcome)
        assertEquals(100, s.history().size)
        s.clearHistory()
        assertTrue(s.history().isEmpty())
    }

    @Test fun blockedRecordsKeepTheirReasonAndDoNotCountAsRung() {
        val s = store()
        s.record(CallRecord("b", "o", "coder", "coder", "x", CallTrigger.TEST, 1L, "blocked", "quiet_hours", rang = false))
        val back = s.history().single()
        assertEquals("quiet_hours", back.detail)
        assertFalse(back.rang)
        assertEquals(CallTrigger.TEST, back.trigger)
    }

    @Test fun anInvitationIsHandledOnce() {
        val s = store()
        assertTrue(s.markHandled("inv_1"))
        assertFalse(s.markHandled("inv_1"))
        assertTrue(s.markHandled("inv_2"))
        repeat(80) { s.markHandled("inv_x$it") }
        assertTrue("the oldest ids age out", s.markHandled("inv_1"))
    }

    @Test fun pushSettingsDefaultToNoneAndTrimTheServer() {
        val s = store()
        s.pushServer = " https://ntfy.example.com/ "
        assertEquals("https://ntfy.example.com", s.pushServer)
        s.pushEndpoint = "https://ntfy.example.com/upabc"
        assertEquals("https://ntfy.example.com/upabc", s.pushEndpoint)
    }

    @Test fun anInvitationsNonceIsRandomPerInvitationSurvivesARestartAndDiesWithTheCall() {
        val name = "nonce-${System.nanoTime()}"
        val a = store(name).issueNonce("inv_a")
        val b = store(name).issueNonce("inv_b")
        assertEquals(32, a.length)
        assertFalse(a == b)
        val restarted = store(name)
        assertTrue(restarted.nonceValid("inv_a", a))
        assertTrue(restarted.nonceValid("inv_b", b))
        assertFalse("another invitation's nonce", restarted.nonceValid("inv_a", b))
        assertFalse(restarted.nonceValid("inv_a", ""))
        assertFalse(restarted.nonceValid("inv_a", null))
        assertFalse(restarted.nonceValid("inv_unknown", a))
        restarted.revokeNonce("inv_a")
        assertFalse(restarted.nonceValid("inv_a", a))
        assertTrue(restarted.nonceValid("inv_b", b))
        val fresh = restarted.issueNonce("inv_b")
        assertFalse("a new ring replaces the old nonce", restarted.nonceValid("inv_b", b))
        assertTrue(restarted.nonceValid("inv_b", fresh))
    }

    @Test fun onlyTheNewestNoncesAreKept() {
        val s = store()
        val first = s.issueNonce("inv_0")
        repeat(10) { s.issueNonce("inv_${it + 1}") }
        assertFalse(s.nonceValid("inv_0", first))
    }
}
