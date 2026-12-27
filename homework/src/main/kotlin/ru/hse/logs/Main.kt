package ru.hse.logs

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

private const val defaultInput = "homework/examples/application.ndjson"
private const val defaultUrl = "http://127.0.0.1:8080/logs"

fun main(args: Array<String>) {
    if (args.contentEquals(arrayOf("--help"))) {
        println(
            """
            Использование: [file|mixed|follow] [--input PATH] [--url URL] [--report PATH]
              file    прочитать файл один раз (по умолчанию)
              mixed   обработать файл и HTTP-источник
              follow  следить за дописыванием файла до Ctrl+C
              --input PATH   файл логов ($defaultInput)
              --url URL      адрес HTTP-источника ($defaultUrl)
              --report PATH  сохранять снимки в файл после каждых двух записей
            """.trimIndent(),
        )
        return
    }

    val finished = CountDownLatch(1)
    val runtime = Runtime.getRuntime()
    var hook: Thread? = null
    try {
        val options = parseArgs(args)
        // The analyzer owns the retry policy, including disconnects before response headers.
        System.setProperty("jdk.httpclient.redirects.retrylimit", "1")
        runBlocking {
            val job = coroutineContext.job
            val shutdown = Thread({
                job.cancel()
                // A native write to an unread pipe may ignore thread interruption.
                finished.await(1, TimeUnit.SECONDS)
            }, "log-analyzer-shutdown")
            runtime.addShutdownHook(shutdown)
            hook = shutdown
            runAnalysis(demoSources(options), demoAnalyzers(), demoReports(options))
        }
    } catch (error: CancellationException) {
        return
    } catch (error: Exception) {
        System.err.println(error.message ?: error.javaClass.simpleName)
        finished.countDown()
        exitProcess(1)
    } finally {
        finished.countDown()
        hook?.let {
            try {
                runtime.removeShutdownHook(it)
            } catch (_: IllegalStateException) {
                // Ctrl+C already started JVM shutdown.
            }
        }
    }
}

internal data class DemoOptions(
    val scenario: String,
    val input: String,
    val url: String,
    val report: String?,
)

internal fun parseArgs(args: Array<String>): DemoOptions {
    val scenario = args.firstOrNull()?.takeUnless { it.startsWith("--") } ?: "file"
    require(scenario in setOf("file", "mixed", "follow")) { "Неизвестный сценарий '$scenario'. См. --help" }

    val settings = mutableMapOf<String, String>()
    var index = if (args.firstOrNull() == scenario) 1 else 0
    while (index < args.size) {
        val option = args[index++]
        require(option in setOf("--input", "--url", "--report")) { "Неизвестный параметр '$option'" }
        val value = args.getOrNull(index++)?.takeUnless { it.startsWith("--") }
        require(value != null) { "Не задано значение $option" }
        require(settings.put(option, value) == null) { "Повторный параметр '$option'" }
    }
    return DemoOptions(
        scenario,
        settings["--input"] ?: defaultInput,
        settings["--url"] ?: defaultUrl,
        settings["--report"],
    )
}
