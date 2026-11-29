package app.hermes.companion.calls

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import app.hermes.companion.CompanionApp
import kotlinx.coroutines.launch

/** The notification's Decline button. Not exported; only this app's own PendingIntent, with the invitation's nonce, reaches it. */
class IncomingCallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as CompanionApp
        if (intent.action != DECLINE) return
        val pending = goAsync()
        app.appScope.launch {
            try { IncomingCallIntents.decline(intent, app.callsStore, app.incomingCalls) } finally { pending.finish() }
        }
    }

    companion object { const val DECLINE = "companion.calls.DECLINE" }
}
