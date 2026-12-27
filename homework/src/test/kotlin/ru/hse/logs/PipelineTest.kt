package ru.hse.logs

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PipelineTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun processesRecordsAndStartsEachRunWithFreshState() = runTest {
        val input = dir.resolve("input.ndjson")
        input.writeText("{\"service\":\"billing\"}\n\n{\"service\":\"orders\"}")
        val reportFile = dir.resolve("report.txt")
        val inputs = sources { file("app") { path = input.toString(); mode = ONCE; invalid = SKIP } }
        val processing = analyzers {
            analyzer("services") {
                val total = variable("total", 0L)
                BEGIN { total.value = 10L }
                on("count") action {
                    total.value++
                    countBy("services", R.string("service"))
                }
                END { print(total.value); report("services") }
            }
        }
        val reporting = reports {
            report("progress") {
                analyzers(ALL)
                variables("total")
                counters("services")
                afterEach(1)
                file(reportFile.toString())
            }
        }
        val output = StringBuilder()
        val diagnostics = StringBuilder()
        repeat(2) { runAnalysis(inputs, processing, reporting, output, diagnostics) }
        val expected = "services\t12\nservices\tservices\tbilling\t1\nservices\tservices\torders\t1\n"
        assertEquals(expected.repeat(2), output.toString())
        assertEquals(2, diagnostics.lines().count { "app" in it && "2" in it })
        assertEquals(2, reportFile.readText().lineSequence().count { it.startsWith("progress\tservices\t") })
        assertTrue("total\t12" in reportFile.readText())
    }

    @Test
    fun rejectsInputAsReportDestinationBeforeTruncation() = runTest {
        val input = dir.resolve("input.ndjson")
        input.writeText("{}")
        val inputs = sources { file("app") { path = input.toString() } }
        val processing = analyzers { analyzer("all") {} }
        val reporting = reports {
            report("progress") { analyzers(ALL); afterEach(1); file(input.toString()) }
        }
        assertFailsWith<IllegalArgumentException> { runAnalysis(inputs, processing, reporting) }
        assertEquals("{}", input.readText())
    }
    @Test
    fun rejectsDanglingReportSymlinkToInputBeforeCreatingFile() = runTest {
        val input = dir.resolve("input.ndjson")
        val output = Files.createSymbolicLink(dir.resolve("report.txt"), input.fileName)
        val inputs = sources { file("app") { path = input.toString() } }
        val processing = analyzers { analyzer("all") {} }
        val reporting = reports {
            report("progress") { analyzers(ALL); afterEach(1); file(output.toString()) }
        }

        assertFailsWith<IllegalArgumentException> { runAnalysis(inputs, processing, reporting) }
        assertTrue(Files.notExists(input))
        assertTrue(Files.isSymbolicLink(output))
    }

}
