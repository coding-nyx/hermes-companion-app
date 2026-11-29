package app.hermes.companion.calls

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import app.hermes.companion.MainActivity
import app.hermes.companion.domain.CallInvitation
import app.hermes.companion.domain.CallState
import app.hermes.companion.domain.CallTrigger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CallNotifierTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val notifier = AndroidCallNotifier(context, nonce = { "nonce-1" })
    private val now = 1_795_953_600_000L
    private val invitation = CallInvitation("inv_" + "a1".repeat(12), "http://host:9120", "dev_me", "coder", "coder", "sess-1",
        "Deploy is blocked", "ctx", false, CallTrigger.CHAT, "", CallState.PENDING, now, now + 45_000)

    @Test fun theChannelIsHighImportanceAndFollowsTheSystemRingtoneAndDnd() {
        notifier.ensureChannels()
        val manager = context.getSystemService(NotificationManager::class.java)
        val ringing = manager.getNotificationChannel(AndroidCallNotifier.CHANNEL_RINGING)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, ringing.importance)
        assertTrue(ringing.shouldVibrate())
        assertFalse("Do Not Disturb must never be bypassed", ringing.canBypassDnd())
        assertNotNull(ringing.sound)
        assertEquals("Incoming calls", ringing.name.toString())
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, manager.getNotificationChannel(AndroidCallNotifier.CHANNEL_MISSED).importance)
    }

    @Test fun theRingIsACallStyleCardWithAnswerDeclineAndAFullScreenIntent() {
        val n = notifier.buildRinging(invitation, "nonce-1", now)
        // CallStyle shows the caller (the agent) as the title and labels the card "Incoming call" itself.
        assertEquals("coder", n.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals("Deploy is blocked", n.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(Notification.CATEGORY_CALL, n.category)
        assertEquals(Notification.CallStyle.CALL_TYPE_INCOMING, n.extras.getInt(Notification.EXTRA_CALL_TYPE))
        assertEquals(AndroidCallNotifier.CHANNEL_RINGING, n.channelId)
        assertNotNull("full-screen intent for the call screen", n.fullScreenIntent)
        assertEquals(listOf("Decline", "Answer").sorted(), n.actions.map { it.title.toString() }.sorted())
        assertTrue(n.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertEquals("rings no longer than the invitation allows", 45_000L, n.timeoutAfter)
    }

    @Test fun theRingRepeatsUntilItIsAnsweredDeclinedCancelledOrTimedOut() {
        val n = notifier.buildRinging(invitation, "nonce-1", now)
        assertTrue("sound and vibration repeat for the whole ring, not once", n.flags and Notification.FLAG_INSISTENT != 0)
        // The same notification id is cancelled on every way a ring ends, which also stops the sound.
        val manager = context.getSystemService(NotificationManager::class.java)
        notifier.showRinging(invitation, "nonce-1")
        notifier.cancelRinging()
        assertEquals(0, shadowOf(manager).activeNotifications.count { it.id == AndroidCallNotifier.ID_RINGING })
        assertEquals("expires with the invitation even if the app is killed", 45_000L, n.timeoutAfter)
    }

    @Test fun theLockScreenVersionNeverShowsTheReason() {
        val n = notifier.buildRinging(invitation, "nonce-1", now)
        val public = n.publicVersion
        assertNotNull(public)
        assertEquals("Incoming call", public.extras.getString(Notification.EXTRA_TITLE))
        assertNull(public.extras.getCharSequence(Notification.EXTRA_TEXT))
        assertEquals(Notification.VISIBILITY_PRIVATE, n.visibility)
    }

    @Test fun answerAndFullScreenOpenTheCallScreenAndDeclineIsAnInternalBroadcast() {
        val n = notifier.buildRinging(invitation, "nonce-1", now)
        val answer = shadowOf(n.actions.first { it.title.toString() == "Answer" }.actionIntent)
        assertTrue(answer.isActivityIntent)
        assertEquals(IncomingCallActivity::class.java.name, answer.savedIntent.component?.className)
        assertEquals(IncomingCallActivity.ANSWER, answer.savedIntent.action)
        assertEquals(invitation.id, answer.savedIntent.getStringExtra(IncomingCallActivity.EXTRA_ID))
        assertEquals("nonce-1", answer.savedIntent.getStringExtra(IncomingCallIntents.EXTRA_NONCE))
        val decline = shadowOf(n.actions.first { it.title.toString() == "Decline" }.actionIntent)
        assertTrue(decline.isBroadcastIntent)
        assertEquals(IncomingCallReceiver::class.java.name, decline.savedIntent.component?.className)
        assertEquals(IncomingCallReceiver.DECLINE, decline.savedIntent.action)
        val full = shadowOf(n.fullScreenIntent)
        assertTrue(full.isActivityIntent)
        assertEquals(IncomingCallActivity.RING, full.savedIntent.action)
        // Every pending intent is immutable: another app cannot rewrite what Answer does.
        for (pending in listOf(n.actions[0].actionIntent, n.actions[1].actionIntent, n.fullScreenIntent)) {
            assertTrue(shadowOf(pending).flags and android.app.PendingIntent.FLAG_IMMUTABLE != 0)
        }
    }

    @Test fun aBlockedRingChannelOrDisabledNotificationsMeanACallCannotBeShown() {
        val manager = context.getSystemService(NotificationManager::class.java)
        assertTrue(notifier.notificationsAllowed())
        // The user switched off just the "Incoming calls" channel in Android's settings.
        manager.deleteNotificationChannel(AndroidCallNotifier.CHANNEL_RINGING)
        manager.createNotificationChannel(android.app.NotificationChannel(AndroidCallNotifier.CHANNEL_RINGING, "Incoming calls", NotificationManager.IMPORTANCE_NONE))
        assertFalse("importance NONE on the ring channel", notifier.notificationsAllowed())
        shadowOf(manager).setNotificationsEnabled(false)
        assertFalse("notifications switched off for the app", notifier.notificationsAllowed())
    }

    @Test fun theMissedCallLockScreenVersionSaysNothingAboutWhoCalledOrWhy() {
        val n = notifier.buildMissed(invitation)
        assertEquals(Notification.VISIBILITY_PRIVATE, n.visibility)
        assertEquals("Missed call", n.publicVersion.extras.getString(Notification.EXTRA_TITLE))
        assertNull(n.publicVersion.extras.getCharSequence(Notification.EXTRA_TEXT))
        assertTrue(n.publicVersion.actions.isNullOrEmpty())
    }

    @Test fun aMissedCallOffersTheChatAndShowsTheAgent() {
        val n = notifier.buildMissed(invitation)
        assertEquals("Missed call from coder", n.extras.getString(Notification.EXTRA_TITLE))
        assertEquals(Notification.CATEGORY_MISSED_CALL, n.category)
        assertEquals(listOf("Open chat"), n.actions.map { it.title.toString() })
        val open = shadowOf(n.contentIntent).savedIntent
        assertEquals(MainActivity::class.java.name, open.component?.className)
        assertTrue(open.dataString.orEmpty().startsWith("hermes-companion://open"))
    }

    @Test fun showingAndCancellingPostsAndRemovesTheRing() {
        val manager = context.getSystemService(NotificationManager::class.java)
        notifier.showRinging(invitation, "nonce-1")
        assertEquals(1, shadowOf(manager).activeNotifications.count { it.id == AndroidCallNotifier.ID_RINGING })
        notifier.cancelRinging()
        assertEquals(0, shadowOf(manager).activeNotifications.count { it.id == AndroidCallNotifier.ID_RINGING })
    }

    @Test fun theCallScreenShowsOverTheLockScreenButIsNotExportedAndIsNotInRecents() {
        val info = context.packageManager.getActivityInfo(
            android.content.ComponentName(context, IncomingCallActivity::class.java), PackageManager.GET_META_DATA)
        assertFalse("only this app's own notification may open it", info.exported)
        assertTrue(info.flags and ActivityInfo.FLAG_EXCLUDE_FROM_RECENTS != 0)
        // showWhenLocked and turnScreenOn are manifest attributes with no public ActivityInfo flag: read the declaration itself.
        val manifest = java.io.File("src/main/AndroidManifest.xml").readText()
        val declaration = manifest.substringAfter("android:name=\".calls.IncomingCallActivity\"").substringBefore("/>")
        assertTrue(declaration.contains("android:showWhenLocked=\"true\""))
        assertTrue(declaration.contains("android:turnScreenOn=\"true\""))
        val receiver = context.packageManager.getReceiverInfo(android.content.ComponentName(context, IncomingCallReceiver::class.java), 0)
        assertFalse(receiver.exported)
        val requested = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty()
        assertTrue("android.permission.USE_FULL_SCREEN_INTENT" in requested)
    }
}
