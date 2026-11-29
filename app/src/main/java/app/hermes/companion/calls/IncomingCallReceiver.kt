package app.hermes.companion.calls

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import app.hermes.companion.CompanionApp
import kotlinx.coroutines.launch

/** The notification's Decline button. Not exported; only this app's own PendingIntent, with the invitation's nonce, reaches it. */
class IncomingCallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != DECLINE) return
        val runtime = (context.applicationContext as android.app.Application).callsRuntime()
        val pending = goAsync()
        (context.applicationContext as? CompanionApp)?.appScope.let { it ?: kotlinx.coroutines.GlobalScope }.launch {
            try { IncomingCallIntents.decline(intent, runtime.store, runtime.calls) } finally { pending.finish() }
        }
    }

    companion object { const val DECLINE = "companion.calls.DECLINE" }
}
