package org.mindcraftce.mindcraftUnleashed.client.llm.acp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.mindcraftce.mindcraftUnleashed.client.llm.EndpointProbe
import org.mindcraftce.mindcraftUnleashed.core.config.LlmConfig
import org.mindcraftce.mindcraftUnleashed.core.llm.SpendMeter
import org.mindcraftce.mindcraftUnleashed.core.llm.model.ChatMessage
import org.mindcraftce.mindcraftUnleashed.core.str
import java.nio.file.Files
import java.nio.file.Path

// the fake agent reports the sessions closed so far in each reply, and reads its stdin in order
@Timeout(60)
class AcpSessionCloseTest {

    @TempDir
    lateinit var workDir: Path

    // the lane gives each test its own agent process
    private fun client(mode: String, lane: String, extra: String = "", reuse: Boolean = true): AcpClient {
        val java = Path.of(System.getProperty("java.home"), "bin", "java")
        val command = "\"$java\" -cp \"${System.getProperty("java.class.path")}\" ${FakeAcpAgent::class.java.name} $mode $extra"
        return AcpClient(LlmConfig(provider = "acp", acpCommand = command, timeoutSeconds = 30, acpReuseSession = reuse), cwdOverride = workDir, lane = lane)
    }

    private suspend fun AcpClient.ask(system: String, vararg user: String): String {
        val response = chatCompletion(listOf(ChatMessage("system", system)) + user.map { ChatMessage("user", it) })
        assertFalse(response.isError, response.content)
        return response.content!!
    }

    @Test
    fun replacedSessionIsClosed() = runBlocking {
        val client = client("close", "replace")
        assertEquals("session=sess_fake_1;closed=", client.ask("rules", "one", "status"))
        assertEquals("session=sess_fake_2;closed=sess_fake_1", client.ask("rules", "another task", "status"))
        client.release()
    }

    @Test
    fun evictedSessionIsClosed() = runBlocking {
        val client = client("close", "evict")
        for (i in 1..4) assertEquals("session=sess_fake_$i;closed=", client.ask("rules $i", "x"))
        assertEquals("session=sess_fake_5;closed=sess_fake_1", client.ask("rules 5", "x"))
        client.release()
    }

    @Test
    fun evictionSparesASessionInTheMiddleOfATurn() = runBlocking {
        val client = client("close", "busy")
        client.ask("rules 1", "x")
        val busy = launch(start = CoroutineStart.UNDISPATCHED) {
            client.chatCompletion(listOf(ChatMessage("system", "rules 1"), ChatMessage("user", "x"), ChatMessage("user", "HANG")))
        }
        for (i in 2..4) client.ask("rules $i", "x")
        assertEquals("session=sess_fake_5;closed=sess_fake_2", client.ask("rules 5", "x"))
        busy.cancel()
        busy.join()
        assertEquals("session=sess_fake_6;closed=sess_fake_2,sess_fake_1", client.ask("rules 1", "x"))
        client.release()
    }

    @Test
    fun sessionCreatedAfterItsTurnWasCancelledIsClosed() = runBlocking {
        val client = client("late", "late")
        client.ask("rules 1", "x")
        assertEquals(null, withTimeoutOrNull(500) { client.ask("rules 2", "x") })
        assertEquals("session=sess_fake_3;closed=sess_fake_2", client.ask("rules 3", "x"))
        client.release()
    }

    @Test
    fun agentWithoutSessionCloseKeepsWorking() = runBlocking {
        val client = client("noclose", "unsupported")
        client.ask("rules", "one", "status")
        assertEquals("session=sess_fake_2;closed=sess_fake_1", client.ask("rules", "two", "status"))
        assertEquals("session=sess_fake_3;closed=sess_fake_1,sess_fake_2", client.ask("rules", "three", "status"))
        client.release()
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun releaseClosesOpenSessions() = runBlocking {
        val log = workDir.resolve("closed.txt")
        val client = client("close", "release", "\"$log\"")
        client.ask("rules 1", "x")
        client.ask("rules 2", "x")
        client.release()
        assertEquals(listOf("sess_fake_1", "sess_fake_2"), Files.readAllLines(log))
    }

    @Test
    fun retiredClientClosesItsSessionsAndSparesTheSharedAgent() = runBlocking {
        val old = client("close", "retire")
        val next = client("close", "retire")
        old.ask("rules 1", "x")
        val busy = launch(start = CoroutineStart.UNDISPATCHED) {
            old.chatCompletion(listOf(ChatMessage("system", "rules 2"), ChatMessage("user", "HANG")))
        }
        // the third session exists only once the second was created
        assertEquals("session=sess_fake_3;closed=", next.ask("rules", "x"))
        old.retire()
        assertEquals("session=sess_fake_4;closed=sess_fake_1", next.ask("rules b", "x"))
        busy.cancel()
        busy.join()
        old.ask("rules 3", "x")
        assertEquals("session=sess_fake_6;closed=sess_fake_1,sess_fake_2,sess_fake_5", next.ask("rules c", "x"))
        next.release()
    }

    @Test
    fun endpointProbeLeavesNoSession() = runBlocking {
        val java = Path.of(System.getProperty("java.home"), "bin", "java")
        val config = LlmConfig(provider = "acp", acpCwd = workDir.toString(),
            acpCommand = "\"$java\" -cp \"${System.getProperty("java.class.path")}\" ${FakeAcpAgent::class.java.name} close")
        val meter = object : SpendMeter {
            override val paused = false
            override fun record(costUsd: Double?, tokens: Int) {}
        }
        EndpointProbe.run(config, meter)
        assertEquals("session=sess_fake_2;closed=sess_fake_1", EndpointProbe.run(config, meter).str("reply"))
    }

    @Test
    fun withoutReuseASessionIsClosedAfterItsTurn() = runBlocking {
        val client = client("close", "no-reuse", reuse = false)
        assertEquals("session=sess_fake_1;closed=", client.ask("rules 1", "x"))
        assertEquals("session=sess_fake_2;closed=sess_fake_1", client.ask("rules 2", "x"))
        client.release()
    }

    @Test
    fun releaseIsFinal() = runBlocking {
        val client = client("close", "final")
        client.ask("rules", "x")
        client.release()
        val after = client.chatCompletion(listOf(ChatMessage("user", "x")))
        assertTrue(after.isError && "closed" in after.content.orEmpty(), after.content)
    }

    @Test
    fun retireAndReleaseDoNotHangOnAnAgentThatStoppedReading() = runBlocking {
        val client = client("stuck", "stuck")
        client.ask("idle", "x")
        val agent = ProcessHandle.of(client.ask("rules", "STOP").toLong()).get()
        val writing = launch(Dispatchers.IO) { client.chatCompletion(listOf(ChatMessage("system", "rules 2"), ChatMessage("user", "x"))) }
        // larger than any pipe buffer
        val blocked = launch(Dispatchers.IO) {
            client.chatCompletion(listOf(ChatMessage("system", "rules"), ChatMessage("user", "STOP"), ChatMessage("user", "y".repeat(1_000_000))))
        }
        delay(500)
        val stopping = CoroutineScope(Dispatchers.IO).launch {
            client.retire()
            client.release()
        }
        assertNotNull(withTimeoutOrNull(10_000) { stopping.join() }, "still waiting for the agent to read")
        withTimeoutOrNull(2_000) { while (agent.isAlive) delay(20) }
        assertFalse(agent.isAlive)
        writing.join()
        blocked.join()
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun releaseStopsTheWholeProcessTree() = runBlocking {
        val client = client("tree", "tree")
        val handles = client.ask("rules", "x").split(",").map { ProcessHandle.of(it.toLong()).get() }
        try {
            // the child ignores SIGTERM
            assertTrue(handles.all { it.isAlive })
            client.release()
            withTimeoutOrNull(2_000) { while (handles.any { it.isAlive }) delay(20) }
            assertEquals(emptyList<Long>(), handles.filter { it.isAlive }.map { it.pid() })
        } finally {
            handles.forEach { it.destroyForcibly() }
        }
    }
}
