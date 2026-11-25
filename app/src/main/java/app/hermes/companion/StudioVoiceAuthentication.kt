package app.hermes.companion

import app.hermes.companion.data.remote.DashboardClient
import app.hermes.companion.model.ProfileRef
import kotlinx.coroutines.CancellationException

/** Validate the shared classic DashboardClient session for this origin before logging in. */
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
