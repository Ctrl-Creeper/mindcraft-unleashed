package org.mindcraftce.mindcraftUnleashed.core.llm

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mindcraftce.mindcraftUnleashed.core.config.LlmConfig
import org.mindcraftce.mindcraftUnleashed.core.llm.model.ChatMessage
import org.mindcraftce.mindcraftUnleashed.core.llm.model.LlmResponse
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

class StalledResponseTest {
    private val done = CountDownLatch(1)
    private val pool = Executors.newCachedThreadPool()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply { executor = pool }

    @AfterEach
    fun stop() {
        done.countDown()
        server.stop(0)
        pool.shutdownNow()
    }

    private fun chunk(text: String) = """data: {"choices":[{"delta":{"content":"$text"}}]}""" + "\n\n"

    // on its own scope, so a client that never returns fails the test instead of hanging it
    private fun ask(onToken: ((String) -> Unit)?): LlmResponse? = runBlocking {
        val call = CoroutineScope(Dispatchers.IO).async { client().chatCompletion(hi, onToken = onToken) }
        withTimeoutOrNull(10_000) { call.await() }
    }

    private val hi = listOf(ChatMessage("user", "hi"))

    private fun client() = OpenAiClient(LlmConfig(provider = "openai", apiKey = "k", model = "m",
        baseUrl = "http://127.0.0.1:${server.address.port}/v1", timeoutSeconds = 2, maxRetries = 0))

    private fun stallAfter(body: String) = server.apply {
        createContext("/") { ex ->
            ex.requestBody.readAllBytes()
            ex.sendResponseHeaders(200, 0)
            ex.responseBody.write(body.toByteArray())
            ex.responseBody.flush()
            done.await()
        }
        start()
    }

    @Test
    fun aStreamThatGoesSilentIsAnError() {
        stallAfter(chunk("a"))
        val tokens = mutableListOf<String>()
        val response = ask(tokens::add)
        assertNotNull(response, "still waiting for the stalled stream")
        assertTrue(response!!.isError && "no data for 2s" in response.content.orEmpty(), response.content)
        assertEquals(listOf("a"), tokens)
    }

    @Test
    fun aBodyThatGoesSilentIsAnError() {
        stallAfter("{")
        val response = ask(null)
        assertNotNull(response, "still waiting for the stalled body")
        assertTrue(response!!.isError && "no data for 2s" in response.content.orEmpty(), response.content)
    }

    @Test
    fun cancellingAStalledRequestIsNotAnError() = runBlocking {
        stallAfter(chunk("a"))
        val reading = CompletableDeferred<Unit>()
        var returned: LlmResponse? = null
        val caller = CoroutineScope(Dispatchers.IO).launch { returned = client().chatCompletion(hi, onToken = { reading.complete(Unit) }) }
        reading.await()
        delay(200)
        caller.cancel()
        assertNotNull(withTimeoutOrNull(1_500) { caller.join() }, "the cancel did not reach the read")
        assertNull(returned)
    }

    @Test
    fun timeSpentInTheCallbackDoesNotCount() {
        server.createContext("/") { ex ->
            ex.requestBody.readAllBytes()
            ex.sendResponseHeaders(200, 0)
            ex.responseBody.use { it.write((chunk("a") + "data: [DONE]\n\n").toByteArray()) }
        }
        server.start()
        val response = ask { Thread.sleep(3_000) }
        assertFalse(response!!.isError, response.content)
        assertEquals("a", response.content)
    }

    @Test
    fun aSlowStreamMayRunLongerThanTheTimeout() {
        server.createContext("/") { ex ->
            ex.requestBody.readAllBytes()
            ex.sendResponseHeaders(200, 0)
            ex.responseBody.use { out ->
                for (i in 1..9) {
                    out.write(chunk("$i").toByteArray())
                    out.flush()
                    Thread.sleep(300)
                }
                out.write("data: [DONE]\n\n".toByteArray())
            }
        }
        server.start()
        val response = ask {}
        assertFalse(response!!.isError, response.content)
        assertEquals("123456789", response.content)
    }
}
