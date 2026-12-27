package ru.hse.logs

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path

internal class Output(
    private val stdout: Appendable,
    private val stderr: Appendable,
) {
    private data class Message(val destination: Destination, val text: String)

    private val slot = Semaphore(1)
    private val messages = Channel<Message>(1)

    suspend fun write(destination: Destination, text: String) {
        write(destination, { text })
    }

    suspend fun write(destination: Destination, render: () -> String?) {
        slot.acquire()
        try {
            val text = render()
            if (text != null) {
                check(messages.trySend(Message(destination, text)).isSuccess)
                return
            }
        } catch (error: Throwable) {
            slot.release()
            throw error
        }
        slot.release()
    }

    suspend fun awaitIdle() {
        slot.acquire()
        slot.release()
    }

    fun close() {
        messages.close()
    }

    suspend fun consume(destinations: List<Destination>, ready: () -> Unit) {
        val files = mutableMapOf<Destination.File, Appendable>()
        try {
            for (file in destinations.filterIsInstance<Destination.File>().distinct()) {
                files[file] = Files.newBufferedWriter(Path.of(file.path))
            }
            ready()
            for ((destination, text) in messages) {
                val target = when (destination) {
                    Destination.Stdout -> stdout
                    Destination.Stderr -> stderr
                    is Destination.File -> files.getValue(destination)
                }
                runInterruptible {
                    target.append(text)
                    if (target is java.io.Flushable) target.flush()
                    check(target !is PrintStream || !target.checkError()) { "Ошибка записи в $destination" }
                }
                slot.release()
            }
        } finally {
            var failure: Exception? = null
            for (target in files.values) {
                try {
                    (target as java.io.Closeable).close()
                } catch (error: Exception) {
                    if (failure == null) failure = error else failure.addSuppressed(error)
                }
            }
            failure?.let { throw it }
        }
    }
}

internal fun AnalyzerState.snapshot(report: ReportPlan): String = buildString {
    append(tsv(report.name, name, processed))
    report.variables?.let { selection ->
        val variables = variableValues()
        for (variable in selectNames(selection, variables.keys).sorted()) {
            append(tsv("variable", variable, variables.getValue(variable)))
        }
    }
    report.counters?.let { selection ->
        for (counter in selectNames(selection, counters.keys).sorted()) {
            append(tsv("counter", counter))
            for ((key, count) in counters[counter].orEmpty().toSortedMap()) {
                append(tsv("key", key, count))
            }
        }
    }
}
