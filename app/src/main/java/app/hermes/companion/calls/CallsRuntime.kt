package app.hermes.companion.calls

import android.app.Application

/** What the call screen and the notification buttons need from the app. A seam so they can be driven in tests without the whole app. */
interface CallsRuntime {
    val store: CallsStore
    val calls: IncomingCalls
    /** The per-process secret on intents this process creates for the main activity. */
    val launchNonce: String
}

/** Implemented by the application. */
interface CallsRuntimeProvider { val callsRuntime: CallsRuntime }

/** Tests install a runtime here; the real app never does. */
object CallsRuntimeTestHook { @Volatile var override: CallsRuntime? = null }

internal fun Application.callsRuntime(): CallsRuntime = CallsRuntimeTestHook.override ?: (this as CallsRuntimeProvider).callsRuntime
