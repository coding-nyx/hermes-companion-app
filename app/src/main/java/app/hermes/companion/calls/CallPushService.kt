package app.hermes.companion.calls

import app.hermes.companion.CompanionApp
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.PushService
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage

/**
 * Receives what the user's UnifiedPush app delivers. Nothing in a message is shown or trusted: [UnifiedPushCalls.onMessage] keeps only a
 * well-formed invitation id, and the call engine fetches the invitation from the authenticated host before it rings.
 */
class CallPushService : PushService() {
    private val push get() = (application as CompanionApp).callPush as UnifiedPushCalls

    override fun onMessage(message: PushMessage, instance: String) = push.onMessage(message.content)
    override fun onNewEndpoint(endpoint: PushEndpoint, instance: String) = push.onEndpoint(endpoint.url)
    override fun onRegistrationFailed(reason: FailedReason, instance: String) = push.onFailure()
    override fun onUnregistered(instance: String) = push.onUnregistered()
}
