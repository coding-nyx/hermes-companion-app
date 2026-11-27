package app.hermes.companion.voice.stt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechSupportTest {
    @Test fun onlySixtyFourBitArmPhonesAreSupported() {
        assertTrue(SpeechSupport.arm64(arrayOf("arm64-v8a", "armeabi-v7a", "armeabi")))
        assertTrue(SpeechSupport.arm64(arrayOf("arm64-v8a")))
        assertFalse(SpeechSupport.arm64(arrayOf("x86_64", "x86")))
        assertFalse(SpeechSupport.arm64(arrayOf("armeabi-v7a", "armeabi")))
        assertFalse(SpeechSupport.arm64(emptyArray()))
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
