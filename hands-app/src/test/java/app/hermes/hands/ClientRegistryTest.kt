package app.hermes.hands

import android.app.Application
import android.content.Context
import app.hermes.hands.engine.ShizukuController
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/** Credential table: one client per calling package, and a client can end its own access. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, instrumentedPackages = ["app.hermes.hands"],
    shadows = [ClientRegistryTest.RecordingTokens::class])
class ClientRegistryTest {
    @Implements(ClientTokens::class, isInAndroidSdk = false)
    class RecordingTokens {
        @Implementation fun __constructor__(context: Context) = Unit
        @Implementation fun clients(): List<ClientTokens.Client> = live.map { ClientTokens.Client(it, "Companion") }
        @Implementation fun revoke(clientId: String) { live.remove(clientId); revoked += clientId }
        companion object {
            val live = mutableListOf<String>()
            val revoked = mutableListOf<String>()
        }
    }

    private fun registry() = ClientRegistry(
        RuntimeEnvironment.getApplication().getSharedPreferences("registry-${System.nanoTime()}", Context.MODE_PRIVATE))

    @Test fun reapprovingTheSamePackageReplacesTheOldCredential() {
        val registry = registry()
        val first = registry.issueFor("Companion", "app.hermes.companion")
        val second = registry.issueFor("Companion", "app.hermes.companion")
        assertEquals(listOf(first.client), second.replaced)
        assertNull("the old token must stop working", registry.authenticate(first.token))
        assertEquals(second.client, registry.authenticate(second.token))
        assertEquals(1, registry.clients().size)
    }

    @Test fun differentPackagesAndUnknownCallersKeepTheirOwnCredentials() {
        val registry = registry()
        val a = registry.issueFor("Companion", "app.hermes.companion")
        val b = registry.issueFor("Other app", "com.example.other")
        val remote = registry.issueFor("Desk laptop", null)
        val remoteAgain = registry.issueFor("Desk laptop", null)
        assertTrue(b.replaced.isEmpty() && remote.replaced.isEmpty() && remoteAgain.replaced.isEmpty())
        assertEquals(4, registry.clients().size)
        assertNotNull(registry.authenticate(a.token))
    }

    @Test fun replacingStillWorksAtTheClientLimit() {
        val registry = registry()
        repeat(31) { registry.issueFor("Remote $it", null) }
        registry.issueFor("Companion", "app.hermes.companion")
        assertEquals(32, registry.clients().size)
        registry.issueFor("Companion", "app.hermes.companion") // replaces, so it fits
        assertEquals(32, registry.clients().size)
        assertThrows(IllegalStateException::class.java) { registry.issueFor("One more", null) }
    }

    @Test fun revokeRemovesEveryRowOfAClient() {
        val registry = registry()
        val issued = registry.issueFor("Companion", "app.hermes.companion")
        registry.revoke(issued.client.id)
        assertNull(registry.authenticate(issued.token))
        assertTrue(registry.clients().isEmpty())
    }

    @Test fun revokeSelfCommandRemovesOnlyTheCallersCredentialEvenDuringPrivateEntry() {
        RecordingTokens.live.clear(); RecordingTokens.revoked.clear()
        RecordingTokens.live += listOf("companion", "laptop")
        val ctx = RuntimeEnvironment.getApplication()
        val runtime = HandsRuntime(ctx, ShizukuController(ctx))
        val reply = runtime.command(ClientTokens.Client("companion", "Companion"),
            JSONObject().put("action", HandsRuntime.REVOKE_SELF).put("controller_id", "companion-local-ui"))
        assertTrue(reply.toString(), reply.getBoolean("ok"))
        assertTrue(reply.getJSONObject("result").getBoolean("revoked"))
        assertEquals(listOf("companion"), RecordingTokens.revoked)
        assertEquals(listOf("laptop"), RecordingTokens.live)
        // The credential is gone, so a second attempt is refused like any revoked client.
        val again = runtime.command(ClientTokens.Client("companion", "Companion"),
            JSONObject().put("action", HandsRuntime.REVOKE_SELF).put("controller_id", "companion-local-ui"))
        assertEquals("unauthorized", again.getJSONObject("error").getString("code"))
    }
}
