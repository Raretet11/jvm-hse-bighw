package ru.hse.logs

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class OutputTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun slowWriterStopsProcessingAndDeliversEveryRequiredSnapshot() = runBlocking {
        val input = dir.resolve("input.ndjson").apply { writeText("{}\n".repeat(12)) }
        val chunks = mutableListOf<String>()
        val entered = CompletableDeferred<Unit>()
        val secondRecord = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val processed = AtomicInteger()

        val target = object : Appendable {
            override fun append(value: CharSequence?): Appendable {
                if (chunks.isEmpty()) {
                    entered.complete(Unit)
                    check(release.await(5, TimeUnit.SECONDS))
                }
                chunks.add(value.toString())
                return this
            }

            override fun append(value: CharSequence?, start: Int, end: Int): Appendable =
                append(value?.subSequence(start, end))

            override fun append(value: Char): Appendable = append(value.toString())
        }

        withTimeout(10.seconds) {
            val job = launch {
                runAnalysis(
                    sources { file("app") { path = input.toString() } },
                    analyzers {
                        analyzer("a") {
                            val total = variable("total", 0)
                            on("all") action {
                                total.value++
                                if (processed.incrementAndGet() == 2) secondRecord.complete(Unit)
                                print(total.value)
                            }
                        }
                    },
                    reports {
                        report("progress") { analyzers(ALL); variables(ALL); afterEach(2); stdout() }
                    },
                    stdout = target,
                )
            }
            try {
                entered.await()
                secondRecord.await()
                assertEquals(2, processed.get())
            } finally {
                release.countDown()
            }
            job.join()
        }
        val expected = (1..12).flatMap { number ->
            val rows = listOf("a\t$number\n")
            if (number % 2 == 0) rows + "progress\ta\t$number\nvariable\ttotal\t$number\n" else rows
        }
        assertEquals(expected, chunks)
    }

    @Test
    fun cancellationInterruptsBlockingWriter() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val target = object : Appendable {
            override fun append(value: CharSequence?): Appendable {
                entered.complete(Unit)
                release.await()
                return this
            }

            override fun append(value: CharSequence?, start: Int, end: Int): Appendable = append(value)
            override fun append(value: Char): Appendable = append(value.toString())
        }

        val job = launch {
            runAnalysis(sources {}, analyzers {
                analyzer("a") { BEGIN { print("output") } }
            }, stdout = target)
        }
        try {
            withTimeout(3.seconds) { entered.await() }
            job.cancel()
            assertNotNull(withTimeoutOrNull(1.seconds) { job.join() })
        } finally {
            release.countDown()
            job.join()
        }
    }

    @Test
    fun failsBeforeEndWhenWritingARecordFails() = runBlocking {
        val input = dir.resolve("input.ndjson").apply { writeText("{}") }
        val ended = AtomicBoolean()
        val destination = object : Appendable {
            override fun append(value: CharSequence?): Appendable = throw IOException("write failed")
            override fun append(value: CharSequence?, start: Int, end: Int): Appendable = append(value)
            override fun append(value: Char): Appendable = append(value.toString())
        }

        withTimeout(3.seconds) {
            val error = assertFailsWith<IOException> {
                runAnalysis(
                    sources { file("app") { path = input.toString() } },
                    analyzers {
                        analyzer("a") {
                            on("all") action { print("output") }
                            END { ended.set(true) }
                        }
                    },
                    stdout = destination,
                )
            }
            assertEquals("write failed", error.message)
        }
        assertFalse(ended.get())
    }

    @Test
    fun preservesAllReportsSharingOneFileAndCountsNonMatchingRecords() = runBlocking {
        val input = dir.resolve("input.ndjson").apply { writeText("{}\n{}\n{}") }
        val destination = dir.resolve("reports.txt").apply { writeText("old results") }
        runAnalysis(
            sources { file("app") { path = input.toString() } },
            analyzers {
                analyzer("a") { on("none") { false } action { error("unexpected rule match") } }
                analyzer("b") {}
            },
            reports {
                report("first") { analyzers(ALL); afterEach(1); file(destination.toString()) }
                report("second") { analyzers("a"); counters("unused"); afterEach(2); file(destination.toString()) }
            },
        )
        val lines = destination.readText().lines().filter(String::isNotEmpty)
        assertEquals(8, lines.size)
        assertEquals(listOf("first\ta\t1", "first\ta\t2", "first\ta\t3"), lines.filter { it.startsWith("first\ta\t") })
        assertEquals(listOf("first\tb\t1", "first\tb\t2", "first\tb\t3"), lines.filter { it.startsWith("first\tb\t") })
        val index = lines.indexOf("second\ta\t2")
        assertTrue(index >= 0)
        assertEquals("counter\tunused", lines[index + 1])
    }
}
