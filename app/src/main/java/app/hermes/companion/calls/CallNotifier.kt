package app.hermes.companion.calls

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import app.hermes.companion.CompanionApp
import app.hermes.companion.MainActivity
import app.hermes.companion.design.R as DesignR
import app.hermes.companion.domain.CallInvitation
import app.hermes.companion.domain.WakePolicy

/** What the call engine needs from the notification shade. Faked in tests. */
interface CallNotifier {
    /** [nonce] is the invitation's own, stored by the call engine, so Answer and Decline keep working after a restart. */
    fun showRinging(invitation: CallInvitation, nonce: String)
    fun cancelRinging()
    fun showMissed(invitation: CallInvitation)
    /** False when Android has this app's notifications off: a call could not be shown, so it must not ring (or count as missed). */
    fun notificationsAllowed(): Boolean
    /** True when Android lets this app take over a locked screen; false shows a heads-up with Answer instead. */
    fun fullScreenAllowed(): Boolean
}

/**
 * The incoming-call notification: a CallStyle card with Answer and Decline, a full-screen intent for
 * [IncomingCallActivity] when Android allows it (a heads-up card otherwise), and a missed-call note.
 * Ringtone and vibration come from the channel, so the user tunes them in system settings; Do Not Disturb
 * silences it like any call and is never overridden here.
 */
class AndroidCallNotifier(
    private val context: Context,
    private val nonce: () -> String = { (context.applicationContext as CompanionApp).launchNonce },
) : CallNotifier {
    private val manager: NotificationManager? get() = context.getSystemService(NotificationManager::class.java)

    override fun notificationsAllowed(): Boolean {
        val nm = manager ?: return true
        if (!nm.areNotificationsEnabled()) return false
        // The user can also switch off just the ring channel in Android's settings: nothing could be shown or heard then either.
        val channel = nm.getNotificationChannel(CHANNEL_RINGING) ?: run { ensureChannels(); nm.getNotificationChannel(CHANNEL_RINGING) }
        return channel?.importance != NotificationManager.IMPORTANCE_NONE
    }

    override fun fullScreenAllowed(): Boolean {
        val nm = manager ?: return false
        return if (android.os.Build.VERSION.SDK_INT >= 34) nm.canUseFullScreenIntent() else true
    }

    fun ensureChannels() {
        val nm = manager ?: return
        nm.createNotificationChannel(NotificationChannel(CHANNEL_RINGING, "Incoming calls", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "When an agent you allowed calls you. Follows Do Not Disturb."
            setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 700, 500, 700, 500)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            setBypassDnd(false)
        })
        nm.createNotificationChannel(NotificationChannel(CHANNEL_MISSED, "Missed calls", NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "A call from an agent that you didn't answer."
        })
    }

    private fun activityIntent(invitation: CallInvitation, nonce: String, action: String, request: Int): PendingIntent {
        val intent = Intent(context, IncomingCallActivity::class.java).setAction(action)
            .putExtra(IncomingCallActivity.EXTRA_ID, invitation.id).putExtra(IncomingCallActivity.EXTRA_ORIGIN, invitation.origin)
            .putExtra(IncomingCallIntents.EXTRA_NONCE, nonce)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return PendingIntent.getActivity(context, request, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun declineIntent(invitation: CallInvitation, nonce: String): PendingIntent {
        val intent = Intent(context, IncomingCallReceiver::class.java).setAction(IncomingCallReceiver.DECLINE)
            .putExtra(IncomingCallActivity.EXTRA_ID, invitation.id).putExtra(IncomingCallActivity.EXTRA_ORIGIN, invitation.origin)
            .putExtra(IncomingCallIntents.EXTRA_NONCE, nonce)
        return PendingIntent.getBroadcast(context, REQUEST_DECLINE, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    /** Built separately from [showRinging] so a test can inspect exactly what the user will see and what the actions do. */
    fun buildRinging(invitation: CallInvitation, nonce: String, now: Long = System.currentTimeMillis()): Notification {
        val caller = Person.Builder().setName(invitation.agent).setKey("${invitation.origin}|${invitation.profile}").setBot(true).setImportant(true).build()
        val remaining = invitation.remainingMs(now).coerceAtLeast(1_000L)
        return NotificationCompat.Builder(context, CHANNEL_RINGING)
            .setSmallIcon(DesignR.drawable.ic_stat_companion)
            .setContentTitle("${invitation.agent} is calling")
            .setContentText(invitation.reason.ifBlank { "Hermes wants to talk" })
            .setStyle(NotificationCompat.CallStyle.forIncomingCall(caller, declineIntent(invitation, nonce), activityIntent(invitation, nonce, IncomingCallActivity.ANSWER, REQUEST_ANSWER)))
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(NotificationCompat.Builder(context, CHANNEL_RINGING).setSmallIcon(DesignR.drawable.ic_stat_companion)
                .setContentTitle("Incoming call").build())
            .setContentIntent(activityIntent(invitation, nonce, IncomingCallActivity.RING, REQUEST_RING))
            // The system shows this over a locked screen only when the full-screen permission is on; otherwise it stays a heads-up card.
            .setFullScreenIntent(activityIntent(invitation, nonce, IncomingCallActivity.RING, REQUEST_FULL_SCREEN), true)
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(false)
            .setTimeoutAfter(remaining)
            .setWhen(invitation.createdAtMs)
            .build()
            // A ring is not a one-shot chime: repeat the sound and vibration until the notification goes (answer, decline, expiry).
            .apply { flags = flags or Notification.FLAG_INSISTENT }
    }

    override fun showRinging(invitation: CallInvitation, nonce: String) {
        val nm = manager ?: return
        if (!nm.areNotificationsEnabled()) return
        ensureChannels()
        nm.notify(ID_RINGING, buildRinging(invitation, nonce))
    }

    override fun cancelRinging() { manager?.cancel(ID_RINGING) }

    fun buildMissed(invitation: CallInvitation): Notification {
        val open = PendingIntent.getActivity(context, REQUEST_MISSED,
            Intent(context, MainActivity::class.java).setAction(Intent.ACTION_VIEW)
                .setData(Uri.parse(WakePolicy.deepLink(invitation.sessionId, invitation.profile, invitation.origin)))
                .putExtra(MainActivity.EXTRA_NONCE, nonce())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(context, CHANNEL_MISSED)
            .setSmallIcon(DesignR.drawable.ic_stat_companion)
            .setContentTitle("Missed call from ${invitation.agent}")
            .setContentText(invitation.reason.ifBlank { "Open the chat to reply" })
            .setCategory(NotificationCompat.CATEGORY_MISSED_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            // On the lock screen nothing says who called or why.
            .setPublicVersion(NotificationCompat.Builder(context, CHANNEL_MISSED).setSmallIcon(DesignR.drawable.ic_stat_companion)
                .setContentTitle("Missed call").setCategory(NotificationCompat.CATEGORY_MISSED_CALL).build())
            .setContentIntent(open)
            .addAction(0, "Open chat", open)
            .setAutoCancel(true)
            .build()
    }

    override fun showMissed(invitation: CallInvitation) {
        val nm = manager ?: return
        if (!nm.areNotificationsEnabled()) return
        ensureChannels()
        nm.notify(ID_MISSED_BASE + (invitation.id.hashCode() and 0xFFFF), buildMissed(invitation))
    }

    companion object {
        const val CHANNEL_RINGING = "incoming_calls"
        const val CHANNEL_MISSED = "incoming_calls_missed"
        const val ID_RINGING = 7101
        private const val ID_MISSED_BASE = 71_000
        private const val REQUEST_RING = 7102
        private const val REQUEST_ANSWER = 7103
        private const val REQUEST_DECLINE = 7104
        private const val REQUEST_FULL_SCREEN = 7105
        private const val REQUEST_MISSED = 7106
    }
}
