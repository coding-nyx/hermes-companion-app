package app.hermes.companion.voice.stt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechSupportTest {
    private fun check(vararg abis: String, probe: () -> Boolean = { true }) = OnDeviceCheck(arrayOf(*abis), probe).supported

    @Test fun anArmProcessWhoseLibraryLoadsIsSupported() {
        assertTrue(check("arm64-v8a", "armeabi-v7a", "armeabi"))
        assertTrue(check("arm64-v8a"))
    }

    @Test fun anX86PhoneThatTranslatesArmAppsIsNotSupportedBecauseThisProcessRunsAsX86() {
        // SUPPORTED_ABIS lists arm64-v8a second on such a device, so "any ABI is arm64" would wrongly say yes.
        var probed = false
        assertFalse(OnDeviceCheck(arrayOf("x86_64", "arm64-v8a", "x86", "armeabi-v7a")) { probed = true; true }.supported)
        assertFalse("the library is never loaded when the ABI already rules the phone out", probed)
        assertFalse(check("x86_64", "x86"))
        assertFalse(check("armeabi-v7a", "armeabi"))
        assertFalse(check())
    }

    @Test fun aLibraryThatCannotLoadMeansNotSupportedNeverACrash() {
        assertFalse(check("arm64-v8a") { false })
        // The probe fails with Errors, not Exceptions: runCatching must catch Throwable.
        for (error in listOf<Throwable>(UnsatisfiedLinkError("dlopen failed"), NoClassDefFoundError("x"), OutOfMemoryError("map failed"), RuntimeException("x"))) {
            assertFalse(error.toString(), check("arm64-v8a") { throw error })
        }
    }

    @Test fun theAnswerIsComputedOnceAndRemembered() {
        var probes = 0
        val c = OnDeviceCheck(arrayOf("arm64-v8a")) { probes++; true }
        assertEquals(0, probes)
        assertTrue(c.supported); assertTrue(c.supported); assertTrue(c.supported)
        assertEquals("one-time probe", 1, probes)
        var failures = 0
        val bad = OnDeviceCheck(arrayOf("arm64-v8a")) { failures++; throw UnsatisfiedLinkError() }
        assertFalse(bad.supported); assertFalse(bad.supported)
        assertEquals(1, failures)
    }

    @Test fun theWakeWordNoteNamesTheSwitchAndSaysItIsSeparate() {
        val note = SpeechSupport.WAKE_WORD_NOTE
        assertTrue(note, note.contains("Keep awake during voice") && note.contains("Android's own recogniser"))
        assertTrue(note, note.contains("may use a network service") && note.contains("separate from this setting"))
    }

    @Test fun loadingNeedsAGigabyteAndAHalfFreeAndAnUnstrainedPhone() {
        assertTrue(SpeechSupport.enoughMemory(1_500_000_000L, lowMemory = false))
        assertTrue(SpeechSupport.enoughMemory(3_000_000_000L, lowMemory = false))
        assertFalse("just under the threshold", SpeechSupport.enoughMemory(1_499_999_999L, lowMemory = false))
        assertFalse("plenty free but Android says it is low", SpeechSupport.enoughMemory(3_000_000_000L, lowMemory = true))
        assertFalse(SpeechSupport.enoughMemory(0, lowMemory = false))
    }

    @Test fun everyFailureBecomesPlainWordsNeverARawMessage() {
        assertEquals(SpeechSupport.UNSUPPORTED, UnsatisfiedLinkError("dlopen failed: libsherpa-onnx-jni.so").speechProblem())
        assertEquals(SpeechSupport.UNSUPPORTED, NoClassDefFoundError("com/k2fsa/sherpa/onnx/OfflineRecognizer").speechProblem())
        assertEquals(SpeechSupport.LOW_MEMORY, SpeechUnavailableException(SpeechSupport.LOW_MEMORY).speechProblem())
        assertEquals(SpeechSupport.BROKEN, java.io.IOException("/data/user/0/app.hermes.companion/no_backup/stt/encoder.onnx corrupt").speechProblem())
        assertEquals(SpeechSupport.BROKEN, IllegalStateException("internal detail").speechProblem())
        listOf(SpeechSupport.UNSUPPORTED, SpeechSupport.BROKEN, SpeechSupport.LOW_MEMORY, SpeechSupport.MISSING, SpeechSupport.DAMAGED).forEach {
            assertFalse(it, it.contains("Exception") || it.contains("/data/") || it.contains("checksum", ignoreCase = true))
        }
    }

    @Test fun theUnsupportedWordsNameTheTwoWaysOut() {
        assertTrue(SpeechSupport.UNSUPPORTED.contains("64-bit ARM"))
        assertTrue(SpeechSupport.UNSUPPORTED.contains("Hermes host") && SpeechSupport.UNSUPPORTED.contains("Android voice"))
    }
}
