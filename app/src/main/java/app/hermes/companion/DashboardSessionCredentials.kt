package app.hermes.companion

import app.companion.backend.AgentConnection
import app.companion.backend.AgentRuntime
import app.hermes.companion.data.local.OperatorCred
import app.hermes.companion.data.local.OperatorCredStore
import app.hermes.companion.data.remote.HostClientPool
import app.hermes.companion.domain.OriginPolicy

/** Studio borrows the classic client in memory, but never owns a classic saved credential. */
internal class DashboardSessionCredentials(
    private val clients: HostClientPool,
    private val operatorCreds: OperatorCredStore,
) {
    suspend fun passwordLogin(origin: String, username: String, password: String, provider: String,
        reuseAuthenticatedSession: Boolean) {
        val api = clients.forOrigin(origin)
        api.passwordLogin(origin, username, password, provider)
        if (!reuseAuthenticatedSession) operatorCreds.save(OperatorCred(
            origin = origin, username = username, password = password,
            sessionToken = api.sessionToken.orEmpty(), authMode = "password",
        ))
    }

    suspend fun adoptLoopbackToken(origin: String, reuseAuthenticatedSession: Boolean) {
        val api = clients.forOrigin(origin)
        api.useLoopback()
        api.adoptLoopbackToken(origin)
        if (!reuseAuthenticatedSession) operatorCreds.save(OperatorCred(
            origin = origin, sessionToken = api.sessionToken.orEmpty(), authMode = "token",
        ))
    }

    fun forgetStudioConnection(connection: AgentConnection, stopOriginWork: (String) -> Unit) {
        if (connection.runtime != AgentRuntime.HERMES) return
        val origin = OriginPolicy.canonicalize(connection.endpoint)
        stopOriginWork(origin)
        clients.existing(origin)?.clearSession()
        // Neither Studio login branch writes OperatorCredStore, so there is no Studio-owned
        // entry to delete. Preserve independent classic logins, even for this same origin.
    }
}
