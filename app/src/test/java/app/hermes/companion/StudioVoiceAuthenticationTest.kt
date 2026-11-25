package app.hermes.companion

import app.hermes.companion.data.remote.HostClientPool
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class StudioVoiceAuthenticationTest {
    @Test fun cookieAuthenticatedStudioConnectionCanReuseItsHostSession() = runBlocking {
        MockWebServer().use { server ->
            val origin = server.url("/").toString().trimEnd('/')
            val api = HostClientPool().forOrigin(origin)
            server.enqueue(MockResponse().addHeader("Set-Cookie", "hermes_session=studio-cookie; Path=/").setBody("{}"))
            api.passwordLogin(origin, "studio", "fixture-password")
            server.takeRequest()
            assertNull(api.sessionToken)
            server.enqueue(MockResponse().setBody("""{"profiles":[{"id":"knight"}]}"""))

            assertEquals("knight", studioAuthenticatedProfiles(api, origin)?.single()?.id)
            assertEquals("hermes_session=studio-cookie", server.takeRequest().getHeader("Cookie"))
            api.closeRpc()
        }
    }

    @Test fun tokenOnlyStudioConnectionCanReuseItsValidatedHostSession() = runBlocking {
        MockWebServer().use { server ->
            val origin = server.url("/").toString().trimEnd('/')
            val api = HostClientPool().forOrigin(origin).apply { gated = false; sessionToken = "studio-token" }
            server.enqueue(MockResponse().setBody("""{"profiles":[{"id":"knight","name":"Knight"}]}"""))

            assertEquals("knight", studioAuthenticatedProfiles(api, origin)?.single()?.id)
            val request = server.takeRequest()
            assertEquals("/api/profiles", request.path)
            assertEquals("Bearer studio-token", request.getHeader("Authorization"))
            assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
            api.closeRpc()
        }
    }

    @Test fun expiredStudioSessionRequiresTheScopedLoginFallback() = runBlocking {
        MockWebServer().use { server ->
            val origin = server.url("/").toString().trimEnd('/')
            val api = HostClientPool().forOrigin(origin)
            server.enqueue(MockResponse().addHeader("Set-Cookie", "hermes_session=expired-cookie; Path=/").setBody("{}"))
            api.passwordLogin(origin, "studio", "fixture-password")
            server.takeRequest()
            server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"unauthorized"}"""))

            assertNull(studioAuthenticatedProfiles(api, origin))
            val request = server.takeRequest()
            assertEquals("hermes_session=expired-cookie", request.getHeader("Cookie"))
            assertNull(request.getHeader("Authorization"))
            assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
            api.closeRpc()
        }
    }

    @Test fun anUnauthenticatedClientDoesNotStartANetworkProbe() = runBlocking {
        MockWebServer().use { server ->
            val origin = server.url("/").toString().trimEnd('/')
            val api = HostClientPool().forOrigin(origin)
            assertNull(studioAuthenticatedProfiles(api, origin))
            assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
            api.closeRpc()
        }
    }
}
