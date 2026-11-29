package app.hermes.companion.calls

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import app.hermes.companion.CompanionApp
import app.hermes.companion.MainActivity
import kotlinx.coroutines.launch

/** The notification's Decline button. Not exported; only this app's own PendingIntent reaches it. */
class IncomingCallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as CompanionApp
        if (intent.action != DECLINE || intent.getStringExtra(MainActivity.EXTRA_NONCE) != app.launchNonce) return
        val id = intent.getStringExtra(IncomingCallActivity.EXTRA_ID).orEmpty()
        val origin = intent.getStringExtra(IncomingCallActivity.EXTRA_ORIGIN).orEmpty()
        val pending = goAsync()
        app.appScope.launch {
            try { app.incomingCalls.decline(origin, id) } finally { pending.finish() }
        }
    }

    companion object { const val DECLINE = "companion.calls.DECLINE" }
}
