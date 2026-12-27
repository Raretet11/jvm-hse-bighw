package ru.hse.logs

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RecordTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun readsScalarTypesAndEscapesTabsAndNewlinesInOutput() = runBlocking {
        val input = dir.resolve("input.ndjson").apply {
            writeText("""{"text":"a\tb\nc\\d","duration":1500,"success":true,"message":null}""")
        }
        val output = StringBuilder()
        runAnalysis(sources { file("app") { path = input.toString() } }, analyzers {
            analyzer("types") {
                on("all") action {
                    assertEquals(1500.0, R.number("duration"))
                    assertTrue(R.boolean("success"))
                    assertNull(R.stringOrNull("message"))
                    assertEquals(FieldValue.Null, R["missing"])
                    val error = assertFailsWith<IllegalArgumentException> { R.numberOrNull("text") }
                    assertTrue("text" in error.message.orEmpty())
                    assertTrue("число" in error.message.orEmpty())
                    assertTrue("строка" in error.message.orEmpty())
                    print(R["text"], R["message"])
                    countBy("values", R.string("text"))
                }
                END { report("values") }
            }
        }, stdout = output)
        assertEquals("types\ta\\tb\\nc\\\\d\tnull\ntypes\tvalues\ta\\tb\\nc\\\\d\t1\n", output.toString())
    }

    @Test
    fun skipsInvalidScalarsAndNestedValues() = runBlocking {
        val input = dir.resolve("input.ndjson").apply {
            writeText("{\"id\":01}\n{\"id\":NaN}\n{\"id\":TRUE}\n{\"id\":FALSE}\n{\"id\":{}}\n{\"id\":1e2}")
        }
        val output = StringBuilder()
        val diagnostics = StringBuilder()
        runAnalysis(
            sources { file("app") { path = input.toString(); invalid = SKIP } },
            analyzers { analyzer("numbers") { on("all") action { print(R.number("id")) } } },
            stdout = output,
            stderr = diagnostics,
        )
        assertEquals("numbers\t100.0\n", output.toString())
        assertEquals(5, diagnostics.lineSequence().count { it.startsWith("Источник 'app'") })
    }
}
