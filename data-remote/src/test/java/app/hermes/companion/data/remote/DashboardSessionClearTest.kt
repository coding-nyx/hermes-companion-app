package app.hermes.companion.data.remote

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class DashboardSessionClearTest {
    @Test fun aReadRejectedAfterClearSessionCannotRecoverBootstrapAuthentication() = runBlocking {
        MockWebServer().use { server ->
            val release = CountDownLatch(1)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.path == "/api/profiles") {
                        check(release.await(5, TimeUnit.SECONDS))
                        return MockResponse().setResponseCode(401).setBody("{\"error\":\"unauthorized\"}")
                    }
                    return MockResponse().setBody("<script>window.__HERMES_SESSION_TOKEN__ = \"fresh-token\";</script>")
                }
            }
            val origin = server.url("/").toString().trimEnd('/')
            val api = DashboardClient().apply { bindOrigin(origin); sessionToken = "old-token" }
            val pending = async(Dispatchers.Default) { runCatching { api.listProfiles(origin) }.exceptionOrNull() }
            try {
                assertEquals("Bearer old-token", server.takeRequest(5, TimeUnit.SECONDS)?.getHeader("Authorization"))
                api.clearSession()
            } finally { release.countDown() }

            assertEquals("http_401", (pending.await() as DashboardException).code)
            assertNull(api.sessionToken)
            assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
        }
    }
    @Test fun clearSessionRejectsLateLoginCookiesAndStillAllowsAFreshLogin() = runBlocking {
        MockWebServer().use { server ->
            val release = CountDownLatch(1)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.path == "/auth/password-login") {
                        check(release.await(5, TimeUnit.SECONDS))
                        return MockResponse().addHeader("Set-Cookie", "hermes_session=fixture-cookie; Path=/").setBody("{}")
                    }
                    return MockResponse().setBody("""{"profiles":[{"id":"knight"}]}""")
                }
            }
            val origin = server.url("/").toString().trimEnd('/')
            val api = DashboardClient().apply { bindOrigin(origin) }
            val pending = async(Dispatchers.Default) { api.passwordLogin(origin, "studio", "fixture-password") }
            try {
                assertEquals("/auth/password-login", server.takeRequest(5, TimeUnit.SECONDS)?.path)
                api.clearSession()
            } finally { release.countDown() }
            pending.await()

            api.listProfiles(origin)
            assertNull(server.takeRequest().getHeader("Cookie"))
            assertNull(api.sessionToken)

            api.passwordLogin(origin, "classic", "fixture-password")
            server.takeRequest()
            api.listProfiles(origin)
            assertEquals("hermes_session=fixture-cookie", server.takeRequest().getHeader("Cookie"))
        }
    }

    @Test fun clearSessionRejectsALateBootstrapToken() = runBlocking {
        MockWebServer().use { server ->
            val release = CountDownLatch(1)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    check(release.await(5, TimeUnit.SECONDS))
                    return MockResponse().setBody("<script>window.__HERMES_SESSION_TOKEN__ = \"late-token\";</script>")
                }
            }
            val origin = server.url("/").toString().trimEnd('/')
            val api = DashboardClient().apply { bindOrigin(origin); sessionToken = "old-token" }
            val pending = async(Dispatchers.Default) { api.adoptLoopbackToken(origin) }
            try {
                assertEquals("/", server.takeRequest(5, TimeUnit.SECONDS)?.path)
                api.clearSession()
                assertNull(api.sessionToken)
            } finally { release.countDown() }

            assertNull(pending.await())
            assertNull(api.sessionToken)
        }
    }
}
