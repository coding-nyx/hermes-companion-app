package app.hermes.companion.voice.route

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * On the realtime path the audio session is acquired and released from the peer's worker thread, not main.
 * The router must still do all of its work on one thread, whichever thread calls it.
 */
class RouterThreadConfinementTest {
    /** Stands in for the main thread: one thread, and [isDispatchNeeded] true everywhere else. */
    private class FakeMain : CoroutineDispatcher() {
        private val executor = Executors.newSingleThreadExecutor { Thread(it, "fake-main").apply { isDaemon = true } }
        @Volatile private var thread: Thread? = null
        init { executor.submit { thread = Thread.currentThread() }.get() }
        override fun isDispatchNeeded(context: CoroutineContext) = Thread.currentThread() !== thread
        override fun dispatch(context: CoroutineContext, block: Runnable) { executor.execute(block) }
        fun block(latch: CountDownLatch) { executor.execute { latch.await() } }
        /** Returns once everything queued so far has run: a latch, not a guess at how long that takes. */
        fun drain() { executor.submit {}.get(10, TimeUnit.SECONDS) }
        fun <T> call(block: () -> T): T = executor.submit<T> { block() }.get(10, TimeUnit.SECONDS)
        fun shutdown() = executor.shutdownNow()
    }

    private val main = FakeMain()
    private val workers = Executors.newFixedThreadPool(8) { Thread(it, "worker").apply { isDaemon = true } }

    @After fun close() { main.shutdown(); workers.shutdownNow() }

    private fun phone(vararg extra: DeviceInfo) = FakePort().apply { communication += listOf(EARPIECE, SPEAKER) + extra; active = EARPIECE }
    private fun router(port: FakePort, hop: Long = 3_000) = AudioManagerRouter(port, main, settleMs = 200, bluetoothSettleMs = 300, removalGraceMs = 100, hopTimeoutMs = hop)

    private fun <T> parallel(count: Int, call: (Int) -> T): List<T> {
        val start = CountDownLatch(1)
        val futures = (0 until count).map { i -> workers.submit<T> { start.await(); call(i) } }
        start.countDown()
        return futures.map { it.get(10, TimeUnit.SECONDS) }
    }

    @Test fun concurrentStartsFromWorkerThreadsMakeOneRouterAndTouchThePlatformOnlyOnMain() {
        val port = phone(); val router = router(port)
        assertTrue(parallel(8) { router.start() }.all { it })
        assertEquals("one listener", 1, port.listenCalls)
        assertEquals("one switch", listOf(SPEAKER.id), port.requested)
        assertEquals(RouteKind.SPEAKER, router.state.value.active?.kind)
        assertEquals(setOf("fake-main"), port.threads)
    }

    @Test fun startingFromAWorkerReturnsOnlyAfterTheRouteIsApplied() {
        val port = phone(BUDS); val router = router(port)
        workers.submit { router.start() }.get(5, TimeUnit.SECONDS)
        assertEquals("the caller sees a consistent, finished state", RouteKind.BLUETOOTH, router.state.value.active?.kind)
        assertEquals(BUDS.id, port.active?.id)
    }

    @Test fun startSelectAndStopRacingFromThreeThreadsLeaveOneConsistentEndState() {
        repeat(20) {
            val port = phone(BUDS).apply { stallIds += BUDS.id }; val router = router(port)
            val a = workers.submit<Boolean> { router.start() }
            val b = workers.submit<Boolean> { router.select(SPEAKER.id) }
            val c = workers.submit { router.stop() }
            a.get(5, TimeUnit.SECONDS); b.get(5, TimeUnit.SECONDS); c.get(5, TimeUnit.SECONDS)
            router.stop() // Whichever order they ran in, the end is a stopped router.
            main.drain()
            assertEquals(RouteState(), router.state.value)
            assertNull(port.listener)
            assertEquals(setOf("fake-main"), port.threads)
            assertTrue("at most one switch to each device", port.requested.groupingBy { it }.eachCount().values.all { it <= 2 })
        }
    }

    @Test fun deviceCallbacksFromAnyThreadAreCoalescedOntoMain() {
        val port = phone(); val router = router(port); router.start()
        port.communication += BUDS
        val before = port.requested.size
        parallel(8) { port.listener?.invoke() }
        main.drain()
        assertEquals("one evaluation, one switch", 1, port.requested.size - before)
        assertEquals(RouteKind.BLUETOOTH, router.state.value.active?.kind)
        assertEquals(setOf("fake-main"), port.threads)
    }

    @Test fun onTheMainThreadEverythingRunsInlineWithoutHoppingAndWithCallbacksOnMain() {
        val port = phone(BUDS); val router = router(port)
        val outcome = main.call {
            val started = router.start()
            repeat(6) { port.listener?.invoke() } // The production path: device callbacks arrive on main.
            val picked = router.select(SPEAKER.id)
            val auto = router.automatic()
            val mic = router.preferredInput()
            router.stop()
            listOf(started, picked, auto, mic == null)
        }
        assertEquals(listOf(true, true, true, true), outcome)
        assertEquals(RouteState(), router.state.value)
        assertNull(port.listener)
        assertEquals(setOf("fake-main"), port.threads)
    }

    @Test fun aStopWhoseCallerGaveUpWaitingStillRunsWhenMainFreesUp() {
        val port = phone(BUDS); val router = router(port, hop = 100)
        router.start()
        assertEquals(BUDS.id, port.active?.id)
        val hold = CountDownLatch(1)
        main.block(hold)
        // The realtime teardown: release() runs on the worker and main is stalled longer than the wait.
        workers.submit { router.stop() }.get(5, TimeUnit.SECONDS)
        assertTrue("main hasn't run it yet", port.listener != null)
        hold.countDown(); main.drain()
        assertNull("listener unregistered", port.listener)
        assertNull("the communication device we set is cleared", port.active)
        assertTrue(port.clears >= 1)
        assertEquals(RouteState(), router.state.value)
    }

    @Test fun aCallbackQueuedBeforeAStopDoesNotSilenceARestartedRouter() {
        val port = phone(); val router = router(port, hop = 100)
        router.start()
        val hold = CountDownLatch(1)
        main.block(hold)
        workers.submit { router.stop() }.get(5, TimeUnit.SECONDS) // Queued first, runs when main frees up.
        port.listener?.invoke() // Queued behind it; the stop cancels it before it runs.
        hold.countDown(); main.drain()
        assertTrue(router.start())
        port.communication += BUDS
        port.listener?.invoke(); main.drain()
        assertEquals("callbacks are not dropped after a restart", RouteKind.BLUETOOTH, router.state.value.active?.kind)
    }

    @Test fun aBusyMainThreadMakesAWorkerCallGiveUpInsteadOfHanging() {
        val port = phone(); val router = router(port, hop = 100)
        val hold = CountDownLatch(1)
        main.block(hold)
        try {
            assertFalse("gives up, does not hang", workers.submit<Boolean> { router.start() }.get(5, TimeUnit.SECONDS))
        } finally { hold.countDown() }
    }
}
