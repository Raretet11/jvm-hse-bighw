package ru.hse.logs

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class HttpReaderTest {
    @Test
    fun retriesSameCursorAndResetsRetryBudgetAfterSuccess() = runBlocking {
        val cursor = "страница 1 /+?=&"
        val calls = mutableListOf<String>()
        withServer({ exchange ->
            val query = exchange.requestURI.rawQuery
            val decoded = URLDecoder.decode(query, Charsets.UTF_8)
            val index = synchronized(calls) {
                calls.add(decoded)
                calls.size
            }
            when (index) {
                1 -> exchange.respond(429, "")
                2 -> exchange.respond(200, """{"records":[{"id":1}],"nextCursor":"$cursor","done":false}""")
                3 -> exchange.respond(503, "")
                4 -> exchange.respond(200, """{"records":[],"nextCursor":"next","done":false}""")
                else -> exchange.respond(200, """{"records":[{"id":2}],"nextCursor":null,"done":true}""")
            }
        }) { address ->
            val output = StringBuilder()
            runAnalysis(httpInput("$address?fixed=yes"), analyzer(), stdout = output)
            assertEquals("ids\t1.0\nids\t2.0\n", output.toString())
        }
        assertEquals(
            listOf("fixed=yes", "fixed=yes", "fixed=yes&cursor=$cursor", "fixed=yes&cursor=$cursor", "fixed=yes&cursor=next"),
            calls,
        )
    }

    @Test
    fun doesNotRepeatGetAfterDisconnectWhenRetriesAreDisabled() = runBlocking {
        val calls = AtomicInteger()
        withServer({
            calls.incrementAndGet()
        }) { address ->
            assertFailsWith<IllegalStateException> {
                runAnalysis(httpInput(address, attempts = 0), analyzer())
            }
        }
        assertEquals(1, calls.get())
    }

    @Test
    fun rejectsOversizedChunkedBodyWithoutRetrying() = runBlocking {
        var calls = 0
        withServer({ exchange ->
            calls++
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.write(ByteArray(256) { ' '.code.toByte() })
        }) { address ->
            val error = assertFailsWith<IllegalStateException> {
                runAnalysis(httpInput(address, limit = 64), analyzer())
            }
            assertTrue(generateSequence<Throwable>(error) { it.cause }.any {
                it.message.orEmpty().contains("maxResponseBytes")
            })
        }
        assertEquals(1, calls)
    }

    @Test
    fun rejectsInvalidEnvelopeBeforeEmittingRecordsEvenWithSkip() = runBlocking {
        withServer({ exchange ->
            exchange.respond(200, """{"records":[{"id":1}],"nextCursor":null,"done":false}""")
        }) { address ->
            val output = StringBuilder()
            assertFailsWith<IllegalStateException> {
                runAnalysis(httpInput(address), analyzer(), stdout = output)
            }
            assertEquals("", output.toString())
        }
    }

    @Test
    fun rejectsUppercaseDoneBeforeEmittingRecords() = runBlocking {
        withServer({ exchange ->
            exchange.respond(200, """{"records":[{"id":1}],"nextCursor":null,"done":TRUE}""")
        }) { address ->
            val output = StringBuilder()
            assertFailsWith<IllegalStateException> {
                runAnalysis(httpInput(address), analyzer(), stdout = output)
            }
            assertEquals("", output.toString())
        }
    }

    @Test
    fun timesOutWhenResponseBodyStalls() = runBlocking {
        val release = CountDownLatch(1)
        withServer({ exchange ->
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.write('{'.code)
            exchange.responseBody.flush()
            release.await(5, TimeUnit.SECONDS)
        }) { address ->
            try {
                withTimeout(3.seconds) {
                    val error = assertFailsWith<IllegalStateException> {
                        runAnalysis(httpInput(address, timeout = 500.milliseconds, attempts = 0), analyzer())
                    }
                    assertTrue(error.message.orEmpty().contains("Тайм-аут"))
                }
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun cancelsWhileReadingResponseBody() = runBlocking {
        val headersSent = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        withServer({ exchange ->
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.write('{'.code)
            exchange.responseBody.flush()
            headersSent.complete(Unit)
            release.await(5, TimeUnit.SECONDS)
        }) { address ->
            try {
                withTimeout(3.seconds) {
                    val job = launch { runAnalysis(httpInput(address, timeout = 30.seconds), analyzer()) }
                    headersSent.await()
                    job.cancelAndJoin()
                }
            } finally {
                release.countDown()
            }
        }
    }

    private fun httpInput(address: String, limit: Int = 1024, timeout: Duration = 2.seconds, attempts: Int = 1) =
        sources {
            http("api") {
                url = address
                poll = 10.milliseconds
                this.timeout = timeout
                maxResponseBytes = limit
                invalid = SKIP
                retry {
                    this.attempts = attempts
                    delay = 10.milliseconds
                }
            }
        }

    private fun analyzer() = analyzers {
        analyzer("ids") {
            on("id") action { print(R.number("id")) }
        }
    }

    private suspend fun withServer(handler: (HttpExchange) -> Unit, block: suspend (String) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/logs") { exchange -> exchange.use(handler) }
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}/logs")
        } finally {
            server.stop(0)
        }
    }

    private fun HttpExchange.respond(status: Int, json: String) {
        val bytes = json.toByteArray()
        sendResponseHeaders(status, if (bytes.isEmpty()) -1L else bytes.size.toLong())
        if (bytes.isNotEmpty()) responseBody.write(bytes)
    }
}
