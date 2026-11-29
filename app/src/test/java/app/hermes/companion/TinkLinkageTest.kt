package app.hermes.companion

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.aead.AeadConfig
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The call push connector needs Tink 1.17 and security-crypto 1.0.0 was built for 1.5: both now resolve to tink-android 1.17.0.
 * This proves the classes security-crypto uses are still there and the encryption primitives work. The Android Keystore-backed master
 * key is not available under Robolectric; EncryptedSharedPreferences itself is exercised on a device.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
class TinkLinkageTest {
    @Test fun theClassesSecurityCryptoLoadsAreOnTheClasspathAtOneVersion() {
        for (name in listOf("com.google.crypto.tink.integration.android.AndroidKeysetManager", "com.google.crypto.tink.integration.android.AndroidKeystoreKmsClient",
            "com.google.crypto.tink.aead.AesGcmKeyManager", "com.google.crypto.tink.daead.DeterministicAeadConfig", "androidx.security.crypto.EncryptedSharedPreferences",
            "androidx.security.crypto.MasterKeys")) assertNotNull(name, Class.forName(name))
    }

    @Test fun anAeadRoundTripWorksWithTheForcedTinkVersion() {
        AeadConfig.register()
        val aead = KeysetHandle.generateNew(KeyTemplates.get("AES256_GCM")).getPrimitive(Aead::class.java)
        val secret = "device credential".toByteArray()
        val sealed = aead.encrypt(secret, "context".toByteArray())
        assertTrue(sealed.size > secret.size)
        assertArrayEquals(secret, aead.decrypt(sealed, "context".toByteArray()))
        ApplicationProvider.getApplicationContext<Application>()
    }
}
