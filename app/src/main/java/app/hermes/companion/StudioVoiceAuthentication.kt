package app.hermes.companion

import app.hermes.companion.data.remote.DashboardClient
import app.hermes.companion.model.ProfileRef
import kotlinx.coroutines.CancellationException

/** Validate Studio's existing host-bound session before asking the classic connection to log in. */
internal suspend fun studioAuthenticatedProfiles(api: DashboardClient, origin: String): List<ProfileRef>? {
    // Gated hosts use cookies; ungated hosts attach the bootstrap bearer token.
    if (!api.gated && api.sessionToken.isNullOrBlank()) return null
    return try {
        api.listProfiles(origin)
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        null
    }
}
