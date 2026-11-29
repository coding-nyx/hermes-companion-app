package app.hermes.companion.calls

import android.content.Intent
import app.hermes.companion.domain.CallInvitation

/**
 * What the ring's buttons carry, and who may use them. The nonce belongs to one invitation and lives in [CallsStore], so an
 * Answer or Decline from the shade still works after Android restarted the app, while another app (or an old notification
 * after the call ended) cannot forge or replay it. The PendingIntents are immutable and their components are not exported.
 */
internal object IncomingCallIntents {
    const val EXTRA_ID = "invitation_id"
    const val EXTRA_ORIGIN = "invitation_origin"
    const val EXTRA_NONCE = "invitation_nonce"

    /** True when [intent] names an invitation and carries that invitation's own live nonce. */
    fun valid(intent: Intent, store: CallsStore): Boolean {
        val id = intent.getStringExtra(EXTRA_ID).orEmpty()
        return id.startsWith("inv_") && intent.getStringExtra(EXTRA_ORIGIN).orEmpty().isNotBlank() &&
            store.nonceValid(id, intent.getStringExtra(EXTRA_NONCE))
    }

    fun id(intent: Intent): String = intent.getStringExtra(EXTRA_ID).orEmpty()
    fun origin(intent: Intent): String = intent.getStringExtra(EXTRA_ORIGIN).orEmpty()

    /** The Decline button: declines the ringing invitation it names, if its nonce is live. False when it was refused. */
    suspend fun decline(intent: Intent, store: CallsStore, calls: IncomingCalls): Boolean {
        if (!valid(intent, store)) return false
        calls.decline(origin(intent), id(intent))
        return true
    }
}
