package app.hermes.companion

import android.app.Application
import android.content.Context
import app.companion.backend.AgentConnection
import app.companion.backend.AgentRuntime
import app.hermes.companion.data.local.OperatorCred
import app.hermes.companion.data.local.OperatorCredStore
import app.hermes.companion.data.remote.HostClientPool
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Tests the authentication and Forget seam used by CompanionViewModel.connect. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
class DashboardSessionCredentialsTest {
    private fun store() = OperatorCredStore(RuntimeEnvironment.getApplication()
        .getSharedPreferences("dashboard-session-${UUID.randomUUID()}", Context.MODE_PRIVATE))
    private fun connection(origin: String) = AgentConnection.create(AgentRuntime.HERMES, origin, "Fixture host")
    private fun loginResponse() = MockResponse().addHeader("Set-Cookie", "hermes_session=fixture-cookie; Path=/").setBody("{}")
    private fun bootstrapResponse() = MockResponse().setBody("<script>window.__HERMES_SESSION_TOKEN__ = \"fixture-token\";</script>")

    @Test fun studioGatedVoiceLoginNeverSavesPasswordOrSessionToken() = runBlocking {
        MockWebServer().use { server ->
            val origin = server.url("/").toString().trimEnd('/')
            val clients = HostClientPool()
            val store = store()
            val sessions = DashboardSessionCredentials(clients, store)
            server.enqueue(loginResponse())

            sessions.passwordLogin(origin, "studio", "studio-password", "basic", reuseAuthenticatedSession = true)

            assertTrue(clients.forOrigin(origin).gated)
            assertEquals("/auth/password-login", server.takeRequest().path)
            assertNull(store.load(origin))
            assertTrue(store.loadAll().isEmpty())
        }
    }

    @Test fun studioUngatedVoiceLoginKeepsBootstrapTokenOnlyInMemory() = runBlocking {
        MockWebServer().use { server ->
            val origin = server.url("/").toString().trimEnd('/')
            val clients = HostClientPool()
            val store = store()
            server.enqueue(bootstrapResponse())

            DashboardSessionCredentials(clients, store).adoptLoopbackToken(origin, reuseAuthenticatedSession = true)

            assertEquals("fixture-token", clients.forOrigin(origin).sessionToken)
            assertNull(store.load(origin))
        }
    }

    @Test fun classicGatedConnectStillSavesOperatorCredentials() = runBlocking {
        MockWebServer().use { server ->
            val origin = server.url("/").toString().trimEnd('/')
            val clients = HostClientPool()
            val store = store()
            server.enqueue(loginResponse())

            DashboardSessionCredentials(clients, store).passwordLogin(origin, "classic", "classic-password", "basic",
                reuseAuthenticatedSession = false)

            assertEquals(OperatorCred(origin, "classic", "classic-password", "", "password"), store.load(origin))
        }
    }

    @Test fun classicUngatedConnectStillSavesBootstrapToken() = runBlocking {
        MockWebServer().use { server ->
            val origin = server.url("/").toString().trimEnd('/')
            val store = store()
            server.enqueue(bootstrapResponse())

            DashboardSessionCredentials(HostClientPool(), store).adoptLoopbackToken(origin, reuseAuthenticatedSession = false)

            assertEquals(OperatorCred(origin, sessionToken = "fixture-token", authMode = "token"), store.load(origin))
        }
    }

    @Test fun studioForgetStopsOriginAudioAndClearsCookieAndTokenWithoutUnpairingDevice() = runBlocking {
        MockWebServer().use { server ->
            val origin = server.url("/").toString().trimEnd('/')
            val clients = HostClientPool()
            val store = store()
            val sessions = DashboardSessionCredentials(clients, store)
            val api = clients.forOrigin(origin)
            server.enqueue(loginResponse())
            sessions.passwordLogin(origin, "studio", "studio-password", "basic", reuseAuthenticatedSession = true)
            server.takeRequest()
            api.sessionToken = "in-memory-session"
            api.companionAuth = "device:pairing"
            val stopped = mutableListOf<String>()

            sessions.forgetStudioConnection(connection(origin)) {
                // Audio teardown happens before dashboard authentication is discarded.
                assertEquals("in-memory-session", api.sessionToken)
                stopped += it
            }

            assertEquals(listOf(origin), stopped)
            assertNull(api.sessionToken)
            assertNull(store.load(origin))
            assertEquals("device:pairing", api.companionAuth)
            assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS)) // local logout
            server.enqueue(MockResponse().setBody("{\"profiles\":[{\"id\":\"knight\"}]}"))
            api.listProfiles(origin)
            val request = server.takeRequest()
            assertNull(request.getHeader("Cookie"))
            assertNull(request.getHeader("Authorization"))
            assertNull(request.getHeader("X-Hermes-Session-Token"))
        }
    }

    @Test fun studioForgetPreservesClassicCredentialsEvenForTheSameOrigin() = runBlocking {
        MockWebServer().use { server ->
            val origin = server.url("/").toString().trimEnd('/')
            val otherOrigin = "https://classic.example"
            val clients = HostClientPool()
            val store = store()
            val sessions = DashboardSessionCredentials(clients, store)
            server.enqueue(loginResponse())
            sessions.passwordLogin(origin, "classic", "classic-password", "basic", reuseAuthenticatedSession = false)
            val classic = store.load(origin)
            val other = OperatorCred(otherOrigin, "other", "other-password", "other-token", "password")
            store.save(other)
            clients.forOrigin(otherOrigin).sessionToken = other.sessionToken
            server.enqueue(loginResponse())
            sessions.passwordLogin(origin, "studio", "studio-password", "basic", reuseAuthenticatedSession = true)

            sessions.forgetStudioConnection(connection(origin)) {}

            assertEquals(classic, store.load(origin))
            assertEquals(other, store.load(otherOrigin))
            assertNull(clients.forOrigin(origin).sessionToken)
            assertEquals(other.sessionToken, clients.forOrigin(otherOrigin).sessionToken)
        }
    }

    @Test fun forgettingAnotherRuntimeDoesNotClearHermesAuthenticationOrStopAudio() {
        val origin = "https://shared.example"
        val clients = HostClientPool()
        val api = clients.forOrigin(origin).apply { sessionToken = "classic-token" }
        DashboardSessionCredentials(clients, store()).forgetStudioConnection(
            AgentConnection.create(AgentRuntime.OPENCLAW, origin, "Other runtime")) { fail("Hermes audio must continue") }
        assertEquals("classic-token", api.sessionToken)
    }
}
