package org.mindcraftce.mindcraftUnleashed.client

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.completeWith
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import net.minecraft.client.Minecraft
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicBoolean

suspend fun awaitUntil(
    timeoutMs: Long,
    intervalMs: Long = 25,
    condition: suspend () -> Boolean,
): Boolean {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        if (condition()) return true
        delay(intervalMs)
    }
    return condition()
}

const val CLEANUP_TIMEOUT_MS = 2_000L

// non-cancellable with a timeout so main-thread tasks dropped on disconnect can't hang
suspend fun cleanup(timeoutMs: Long = CLEANUP_TIMEOUT_MS, block: suspend () -> Unit) {
    withContext(NonCancellable) {
        try {
            if (withTimeoutOrNull(timeoutMs) { block() } == null) {
                cleanupLogger.warn("Cleanup did not finish within {}ms, skipping remaining steps", timeoutMs)
            }
        } catch (e: MainThreadTaskDropped) {
            cleanupLogger.warn("Cleanup stopped: {}", e.message)
        }
    }
}

private val cleanupLogger = LoggerFactory.getLogger("MindcraftCleanup")

suspend fun <T> onMainThread(block: () -> T): T {
    val client = Minecraft.getInstance()
    if (client.isSameThread) return block()
    return runQueued(client::execute, block = block)
}

class MainThreadTaskDropped : IllegalStateException("the client dropped this task, the bot left the world")

// a disconnect clears the queue. Tasks run in order, so when a later one gets its turn first the block is gone and its caller
// must not wait any longer. It isn't queued again, it may hold a player or menu of the world that was left
internal suspend fun <T> runQueued(execute: (Runnable) -> Unit, checkMs: Long = 1_000, block: () -> T): T {
    val started = AtomicBoolean()
    val result = CompletableDeferred<T>()
    execute { if (started.compareAndSet(false, true)) result.completeWith(runCatching(block)) }
    while (withTimeoutOrNull(checkMs) { result.join() } == null && !started.get()) {
        execute { if (started.compareAndSet(false, true)) result.completeExceptionally(MainThreadTaskDropped()) }
    }
    return result.await()
}
