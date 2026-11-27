package app.hermes.companion

import android.app.Application
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
class CoroutineGuardTest {
    private val uncaught = CopyOnWriteArrayList<Throwable>()
    private var previous: Thread.UncaughtExceptionHandler? = null
    @Before fun capture() { previous = Thread.getDefaultUncaughtExceptionHandler(); Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught += e } }
    @After fun restore() { Thread.setDefaultUncaughtExceptionHandler(previous) }

    @Test fun theAppScopeCarriesTheBackstop() {
        val app = CompanionApp()
        assertNotNull("appScope needs a CoroutineExceptionHandler", app.appScope.coroutineContext[CoroutineExceptionHandler])
        app.appScope.cancel()
    }

    @Test fun anUnexpectedFailureInAppScopeIsLoggedNotFatal() = runBlocking<Unit> {
        val app = CompanionApp()
        for (error in listOf<Throwable>(UnsatisfiedLinkError("x"), OutOfMemoryError("y"), IllegalStateException("z"))) {
            app.appScope.launch(Dispatchers.Default) { throw error }
        }
        delay(300)
        assertTrue("reached the uncaught handler: ${uncaught.toList()}", uncaught.isEmpty())
        // The scope survives: a SupervisorJob keeps later work running.
        var ran = false
        app.appScope.launch(Dispatchers.Default) { ran = true }
        delay(200)
        assertTrue(ran)
        app.appScope.cancel()
    }

    @Test fun aScopeLikeViewModelScopeHasNoHandlerOfItsOwn() {
        // Documents why the guard exists without leaking a real uncaught exception into whichever test runs next in
        // this JVM (the coroutine test library keeps them and reports them at the next runTest).
        val bare = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        assertEquals(null, bare.coroutineContext[CoroutineExceptionHandler])
        assertNotNull((bare + AppCoroutineGuard).coroutineContext[CoroutineExceptionHandler])
        bare.cancel()
    }

    @Test fun theGuardAlsoCoversAScopeBuiltFromAnUnguardedOne() = runBlocking<Unit> {
        val guarded = CoroutineScope(SupervisorJob() + Dispatchers.Default + AppCoroutineGuard)
        guarded.launch { throw OutOfMemoryError("x") }
        delay(300)
        assertTrue(uncaught.toList().toString(), uncaught.isEmpty())
        guarded.cancel()
    }
}
