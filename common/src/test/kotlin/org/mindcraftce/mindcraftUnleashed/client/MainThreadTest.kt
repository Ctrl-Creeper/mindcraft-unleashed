package org.mindcraftce.mindcraftUnleashed.client

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class MainThreadTest {
    // one thread that runs its tasks in order, like the client's
    private val main = Executors.newSingleThreadExecutor()
    private val runs = AtomicInteger()

    @AfterEach
    fun stop() {
        main.shutdownNow()
    }

    // on its own scope, so a caller that waits forever fails the test instead of hanging it
    private fun <T> call(execute: (Runnable) -> Unit = main::execute, block: () -> T): Result<T> = runBlocking {
        val caller = CoroutineScope(Dispatchers.IO).async { runCatching { runQueued(execute, checkMs = 50, block = block) } }
        withTimeout(5_000) { caller.await() }
    }

    private fun droppingFirst(): (Runnable) -> Unit {
        var submitted = 0
        return { task -> if (++submitted > 1) main.execute(task) }
    }

    @Test
    fun aDroppedTaskFailsInsteadOfHangingAndNeverRuns() {
        val result = call(droppingFirst()) { runs.incrementAndGet() }
        assertTrue(result.exceptionOrNull() is MainThreadTaskDropped, result.toString())
        assertEquals(0, runs.get())
    }

    @Test
    fun aBusyMainThreadIsNotADrop() {
        main.execute { Thread.sleep(400) }
        assertEquals(1, call { runs.incrementAndGet() }.getOrThrow())
    }

    @Test
    fun aSlowBlockRunsOnce() {
        val result = call {
            Thread.sleep(400)
            runs.incrementAndGet()
        }
        assertEquals(1, result.getOrThrow())
        assertEquals(1, runs.get())
    }

    @Test
    fun errorsAndNullsReachTheCaller() {
        assertEquals("no player", call { error("no player") }.exceptionOrNull()?.message)
        val nothing = call<String?> { null }
        assertTrue(nothing.isSuccess)
        assertNull(nothing.getOrNull())
    }

    @Test
    fun cleanupSurvivesADroppedTask() = runBlocking {
        cleanup { runQueued(droppingFirst(), checkMs = 50) { runs.incrementAndGet() } }
        assertEquals(0, runs.get())
    }
}
