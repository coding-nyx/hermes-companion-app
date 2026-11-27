package app.hermes.companion.data.local

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
class HermesUpdateStoreTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = context.getSharedPreferences("companion.update.v1", Context.MODE_PRIVATE)
    @Before fun reset() { prefs.edit().clear().commit() }

    @Test fun nothingIsRememberedUntilSomethingIsSaved() {
        val s = PrefsHermesUpdateStore(context)
        assertNull(s.lastCheck("lab")); assertNull(s.pending("lab"))
    }

    @Test fun aCheckIsRememberedPerHost() {
        val s = PrefsHermesUpdateStore(context)
        s.saveCheck("lab", UpdateCheckRecord(1_000L, true, 3, "0.22.5", "Fix cron drift"))
        s.saveCheck("hub", UpdateCheckRecord(2_000L, false, 0, "0.22.2", ""))
        assertEquals(UpdateCheckRecord(1_000L, true, 3, "0.22.5", "Fix cron drift"), PrefsHermesUpdateStore(context).lastCheck("lab")) // a new instance, as after a restart
        assertEquals(false, s.lastCheck("hub")?.updateAvailable)
    }

    @Test fun aPendingUpdateSurvivesARestartAndIsClearedWhenItEnds() {
        PrefsHermesUpdateStore(context).savePending("lab", PendingUpdate("act1", 5_000L, "0.22.5"))
        val after = PrefsHermesUpdateStore(context)
        assertEquals(PendingUpdate("act1", 5_000L, "0.22.5"), after.pending("lab"))
        assertNull(after.pending("hub"))
        after.clearPending("lab")
        assertNull(PrefsHermesUpdateStore(context).pending("lab"))
    }

    @Test fun aPendingUpdateWithNoActionIdIsStillRemembered() {
        PrefsHermesUpdateStore(context).savePending("lab", PendingUpdate("", 9L, ""))
        assertEquals(PendingUpdate("", 9L, ""), PrefsHermesUpdateStore(context).pending("lab"))
    }

    @Test fun clearingAPendingUpdateKeepsTheLastCheck() {
        val s = PrefsHermesUpdateStore(context)
        s.saveCheck("lab", UpdateCheckRecord(1L, true, 1, "v", "s")); s.savePending("lab", PendingUpdate("a", 2L, "v"))
        s.clearPending("lab")
        assertEquals(1L, s.lastCheck("lab")?.atMs)
    }

    @Test fun aClearedCheckIsForgottenAndOtherHostsAndPendingAreKept() {
        val s = PrefsHermesUpdateStore(context)
        s.saveCheck("lab", UpdateCheckRecord(1L, true, 1, "v", "s")); s.saveCheck("hub", UpdateCheckRecord(2L, false, 0, "v", ""))
        s.savePending("lab", PendingUpdate("a", 2L, "v"))
        s.clearCheck("lab")
        assertNull(PrefsHermesUpdateStore(context).lastCheck("lab"))
        assertEquals(2L, s.lastCheck("hub")?.atMs)
        assertEquals("a", s.pending("lab")?.actionId)
    }

    @Test fun aWronglyTypedValueIsIgnoredNotACrash() {
        prefs.edit().putString("lab.check.at", "oops").putString("lab.pending.at", "oops").commit()
        val s = PrefsHermesUpdateStore(context)
        assertNull(s.lastCheck("lab")); assertNull(s.pending("lab"))
    }
}
