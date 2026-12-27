package ru.hse.logs

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.appendText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class LifecycleTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun processesEmptyInputWithAllLifecycleBlocksInOrder() = runBlocking {
        val output = StringBuilder()
        runAnalysis(sources {}, analyzers {
            analyzer("empty") {
                val total = variable("total", 0)
                BEGIN { total.value = 10; print("first") }
                BEGIN { print(total.value) }
                END { print("last", total.value) }
                END { print("finished") }
            }
        }, stdout = output)
        assertEquals("empty\tfirst\nempty\t10\nempty\tlast\t10\nempty\tfinished\n", output.toString())
    }

    @Test
    fun waitsForEveryAnalyzerToDrainBeforeRunningEnd() = runBlocking {
        val input = dir.resolve("input.ndjson").apply { writeText("{}") }
        val fastSawRecord = CompletableDeferred<Unit>()
        val slowSawRecord = CompletableDeferred<Unit>()
        val releaseSlow = CompletableDeferred<Unit>()
        val ended = AtomicBoolean()

        withTimeout(5.seconds) {
            val job = launch {
                runAnalysis(sources { file("app") { path = input.toString() } }, analyzers {
                    analyzer("fast") {
                        on("all") action { fastSawRecord.complete(Unit) }
                        END { ended.set(true) }
                    }
                    analyzer("slow") {
                        on("all") action {
                            slowSawRecord.complete(Unit)
                            releaseSlow.await()
                        }
                    }
                })
            }
            fastSawRecord.await()
            slowSawRecord.await()
            assertFalse(ended.get())
            releaseSlow.complete(Unit)
            job.join()
            assertTrue(ended.get())
        }
    }

    @Test
    fun takesPeriodicSnapshotWhileFollowWaitsForNewlineAndCancelsWithoutEnd() = runBlocking {
        val input = dir.resolve("follow.ndjson").apply { writeText("{\"id\":7}") }
        val firstSnapshot = CompletableDeferred<String>()
        val recorded = CompletableDeferred<Double>()
        val ended = AtomicBoolean()
        val destination = object : Appendable {
            override fun append(value: CharSequence?): Appendable {
                firstSnapshot.complete(value.toString())
                return this
            }

            override fun append(value: CharSequence?, start: Int, end: Int): Appendable =
                append(value?.subSequence(start, end))

            override fun append(value: Char): Appendable = append(value.toString())
        }
        withTimeout(5.seconds) {
            val job = launch {
                runAnalysis(
                    sources { file("follow") { path = input.toString(); mode = FOLLOW } },
                    analyzers {
                        analyzer("watch") {
                            on("all") action { recorded.complete(R.number("id")) }
                            END { ended.set(true) }
                        }
                    },
                    reports {
                        report("tick") { analyzers(ALL); every(25.milliseconds); stderr() }
                    },
                    stderr = destination,
                )
            }
            assertEquals("tick\twatch\t0\n", firstSnapshot.await())
            assertFalse(recorded.isCompleted)
            input.appendText("\n")
            assertEquals(7.0, recorded.await())
            job.cancelAndJoin()
            assertFalse(ended.get())
        }
    }

    @Test
    fun preservesOriginalUserFailureAndSkipsEnd() = runBlocking {
        val input = dir.resolve("input.ndjson").apply { writeText("{}") }
        val cause = IllegalArgumentException("bad rule")
        val ended = mutableListOf<Boolean>()
        val error = assertFailsWith<IllegalStateException> {
            runAnalysis(sources { file("app") { path = input.toString() } }, analyzers {
                analyzer("failed") {
                    on("broken") action { throw cause }
                    END { ended.add(true) }
                }
            })
        }
        assertTrue(generateSequence<Throwable>(error) { it.cause }.any { it === cause })
        assertTrue(listOf("failed", "broken", "app", "1").all { it in error.message.orEmpty() })
        assertTrue(ended.isEmpty())
    }

    @Test
    fun treatsTimeoutInsideBeginAsUserFailure() = runBlocking {
        withTimeout(3.seconds) {
            val error = assertFailsWith<IllegalStateException> {
                runAnalysis(sources {}, analyzers {
                    analyzer("timeout") {
                        BEGIN { withTimeout(20.milliseconds) { kotlinx.coroutines.awaitCancellation() } }
                        END { error("END should not run") }
                    }
                })
            }
            assertTrue("timeout" in error.message.orEmpty())
            assertTrue("BEGIN" in error.message.orEmpty())
        }
    }

    @Test
    fun reportsIdleAnalyzerWhileAnotherAnalyzerIsBusy() = runBlocking {
        val input = dir.resolve("input.ndjson").apply { writeText("{}\n") }
        val busy = CompletableDeferred<Unit>()
        val idleSnapshot = CompletableDeferred<Unit>()
        val target = object : Appendable {
            override fun append(value: CharSequence?): Appendable {
                if (value.toString().startsWith("tick\tidle\t")) idleSnapshot.complete(Unit)
                return this
            }

            override fun append(value: CharSequence?, start: Int, end: Int): Appendable =
                append(value?.subSequence(start, end))

            override fun append(value: Char): Appendable = append(value.toString())
        }

        withTimeout(3.seconds) {
            val job = launch {
                runAnalysis(
                    sources { file("app") { path = input.toString(); mode = FOLLOW } },
                    analyzers {
                        analyzer("busy") {
                            on("all") action {
                                busy.complete(Unit)
                                kotlinx.coroutines.awaitCancellation()
                            }
                        }
                        analyzer("idle") {}
                    },
                    reports {
                        report("tick") { analyzers(ALL); every(25.milliseconds); stderr() }
                    },
                    stderr = target,
                )
            }
            busy.await()
            idleSnapshot.await()
            job.cancelAndJoin()
        }
    }

    @Test
    fun sendsAllRecordsToBothAnalyzersInSourceOrder() = runBlocking {
        val first = dir.resolve("first.ndjson").apply { writeText("{\"id\":1}\n{\"id\":2}\n") }
        val second = dir.resolve("second.ndjson").apply { writeText("{\"id\":3}\n{\"id\":4}\n") }
        val seen = (1..2).map { CopyOnWriteArrayList<Pair<String, Double>>() }
        runAnalysis(
            sources {
                file("first") { path = first.toString() }
                file("second") { path = second.toString() }
            },
            analyzers {
                for ((i, entries) in seen.withIndex()) {
                    analyzer("a$i") {
                        on("all") action { entries.add(R.source to R.number("id")) }
                    }
                }
            },
        )
        for (entries in seen) {
            assertEquals(listOf(1.0, 2.0), entries.filter { it.first == "first" }.map { it.second })
            assertEquals(listOf(3.0, 4.0), entries.filter { it.first == "second" }.map { it.second })
        }
    }
}
