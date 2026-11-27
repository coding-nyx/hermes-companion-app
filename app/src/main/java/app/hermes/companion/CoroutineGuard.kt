package app.hermes.companion

import kotlinx.coroutines.CoroutineExceptionHandler

/**
 * The last line of defence for background work. A coroutine that fails with nothing to catch it reaches the thread's
 * uncaught-exception handler, which on Android ends the app. Anything that gets this far is logged instead: the
 * work that failed is lost, but the app and the person's conversation are not.
 *
 * This is a backstop, not a way to handle errors. Code that can fail in a way a person should hear about catches
 * it and says so (see the speech code); this only stops the ones nobody expected from taking the app down.
 */
internal val AppCoroutineGuard = CoroutineExceptionHandler { _, error ->
    runCatching { android.util.Log.e("Companion", "Unhandled failure in background work: ${error.javaClass.name}", error) }
}
