package ru.hse.logs

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.milliseconds

internal class SourceRecords(
    private val source: SourceConfig,
    private val diagnostic: suspend (String) -> Unit,
    private val emit: suspend (Record) -> Unit,
) {
    private var number = 0L

    suspend fun accept(line: Long? = null, parse: () -> JsonElement) {
        number++
        val record = try {
            val obj = parse() as? JsonObject ?: error("Ожидается JSON-объект")
            Record(source.name, number, line, parseFields(obj))
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            val location = Record(source.name, number, line, emptyMap()).location()
            val message = "$location: ${error.message}"
            if (source.invalid == FAIL) throw IllegalArgumentException(message, error)
            diagnostic("$message\n")
            return
        }
        emit(record)
    }
}

internal suspend fun readFile(source: FileSource, records: SourceRecords) = withContext(Dispatchers.IO) {
    Files.newInputStream(Path.of(requireNotNull(source.path))).buffered().use { input ->
        var line = 1L
        val pending = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            currentCoroutineContext().ensureActive()
            val size = input.read(buffer)
            if (size == -1) {
                if (source.mode == FOLLOW) {
                    delay(100.milliseconds)
                    continue
                }
                if (pending.size() > 0) {
                    records.accept(line) { parseLine(pending) }
                }
                break
            }
            var start = 0
            for (index in 0 until size) {
                if (buffer[index] == '\n'.code.toByte()) {
                    pending.write(buffer, start, index - start)
                    records.accept(line) { parseLine(pending) }
                    pending.reset()
                    line++
                    start = index + 1
                }
            }
            pending.write(buffer, start, size - start)
        }
    }
}

private fun parseLine(bytes: ByteArrayOutputStream): JsonElement =
    Json.parseToJsonElement(bytes.toByteArray().decodeToString(throwOnInvalidSequence = true))
