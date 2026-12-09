package app.hermes.companion

import app.hermes.companion.domain.SelectionRevision

/** Host setup is non-navigation work. Every navigation branch shares one fail-closed ticket gate. */
internal suspend fun completeRosterConnect(
    selection: SelectionRevision,
    ticket: Long,
    load: suspend () -> Unit,
    hostStillActive: () -> Boolean,
    initializeHost: () -> Unit,
    navigate: () -> Unit,
) {
    load()
    if (!hostStillActive()) return
    initializeHost()
    selection.runIfOwned(ticket, navigate)
}
