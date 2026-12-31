package org.mindcraftce.mindcraftUnleashed.client.scripting

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.graalvm.polyglot.proxy.ProxyExecutable
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mindcraftce.mindcraftUnleashed.client.agent.Agent
import sun.misc.Unsafe

class GraalScriptsTest {
    // never touched, these scripts don't use the bot
    private val agent = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }
        .let { (it.get(null) as Unsafe).allocateInstance(Agent::class.java) as Agent }

    @Test
    fun aCancelledScriptStopsRunning() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val signal = ProxyExecutable { entered.complete(Unit) }
        val script = CoroutineScope(Dispatchers.Default).launch {
            // ends by itself after a while so a failure doesn't leave it spinning
            GraalScripts.run(agent, "args.entered(); const end = Date.now() + 15000; while (Date.now() < end) {}",
                mapOf("entered" to signal), timeoutMs = 60_000)
        }
        entered.await()
        script.cancel()
        assertNotNull(withTimeoutOrNull(5_000) { script.join() }, "the script is still running")
    }

    @Test
    fun aFinishedScriptReturnsItsValue() = runBlocking {
        assertTrue("42" in GraalScripts.run(agent, "40 + args.n", mapOf("n" to 2), timeoutMs = 20_000))
    }
}
