package ru.hse.logs

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

suspend fun runAnalysis(
    inputs: Sources,
    processing: Analyzers,
    reporting: Reports = reports {},
    stdout: Appendable = System.out,
    stderr: Appendable = System.err,
) = coroutineScope {
    val plans = withContext(Dispatchers.IO) { validate(inputs, processing, reporting) }
    val output = Output(stdout, stderr)
    val outputReady = CompletableDeferred<Unit>()
    val writer = launch(Dispatchers.IO) {
        output.consume(plans.map { it.destination }) { outputReady.complete(Unit) }
    }
    outputReady.await()

    val endAllowed = CompletableDeferred<Unit>()
    val periodicOpen = AtomicBoolean(true)
    val workers = processing.entries.associate { config ->
        config.name to AnalyzerWorker(
            config,
            plans.filter { config.name in it.analyzerNames && it.trigger is Trigger.AfterEach },
            output,
            periodicOpen,
        )
    }
    val workerJobs = workers.values.map { worker ->
        launch(Dispatchers.Default) { worker.run(endAllowed) }
    }
    for (worker in workers.values) worker.initialized.await()

    val timers = plans.mapNotNull { plan ->
        val trigger = plan.trigger as? Trigger.Periodic ?: return@mapNotNull null
        launch {
            while (periodicOpen.get()) {
                delay(trigger.interval)
                coroutineScope {
                    for (name in plan.analyzerNames) {
                        if (periodicOpen.get()) launch { workers.getValue(name).request(plan) }
                    }
                }
            }
        }
    }

    val incoming = Channel<Record>()
    val distributor = launch {
        for (record in incoming) {
            for (worker in workers.values) worker.records.send(record)
        }
        for (worker in workers.values) worker.records.close()
    }
    val readers = inputs.entries.map { source ->
        launch(Dispatchers.Default) {
            val records = SourceRecords(
                source,
                { output.write(Destination.Stderr, it) },
                { incoming.send(it) },
            )
            try {
                when (source) {
                    is FileSource -> readFile(source, records)
                    is HttpSource -> readHttp(source, records)
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                throw IllegalStateException("Источник '${source.name}': ${error.message}", error)
            }
        }
    }

    readers.joinAll()
    periodicOpen.set(false)
    for (timer in timers) timer.cancelAndJoin()
    incoming.close()
    distributor.join()
    for (worker in workers.values) worker.drained.await()
    output.awaitIdle()
    endAllowed.complete(Unit)
    workerJobs.joinAll()
    output.close()
    writer.join()
}

private data class SnapshotRequest(val report: ReportPlan, val completed: CompletableDeferred<Unit>)

private class AnalyzerWorker(
    private val config: AnalyzerConfig,
    private val afterEach: List<ReportPlan>,
    private val output: Output,
    private val periodicOpen: AtomicBoolean,
) {
    val records = Channel<Record>(16)
    val initialized = CompletableDeferred<Unit>()
    val drained = CompletableDeferred<Unit>()
    private val requests = Channel<SnapshotRequest>()
    private val state = AnalyzerState(config)

    suspend fun request(report: ReportPlan) {
        val completed = CompletableDeferred<Unit>()
        requests.send(SnapshotRequest(report, completed))
        completed.await()
    }

    suspend fun run(endAllowed: CompletableDeferred<Unit>) {
        val lifecycle = StateContext(state, ::print)
        runBlocks("BEGIN", config.begin, lifecycle)
        initialized.complete(Unit)

        var reading = true
        while (reading) {
            currentCoroutineContext().ensureActive()
            select<Unit> {
                requests.onReceive { request ->
                    output.write(request.report.destination) {
                        if (periodicOpen.get()) state.snapshot(request.report) else null
                    }
                    request.completed.complete(Unit)
                }
                records.onReceiveCatching { result ->
                    val record = result.getOrNull()
                    if (record == null) reading = false else process(record)
                }
            }
        }

        drained.complete(Unit)
        endAllowed.await()
        runBlocks("END", config.end, lifecycle)
    }

    private suspend fun process(record: Record) {
        val condition = ConditionContext(record)
        val action = ActionContext(record, state, ::print)
        for (rule in config.rules) {
            userBlock("правило '${rule.name}'", record) {
                if (rule.condition(condition)) rule.action(action)
            }
        }
        state.processed++
        for (report in afterEach) {
            val count = (report.trigger as Trigger.AfterEach).count
            if (state.processed % count == 0L) {
                output.write(report.destination) { state.snapshot(report) }
            }
        }
    }

    private suspend fun runBlocks(
        phase: String,
        blocks: List<suspend StateContext.() -> Unit>,
        context: StateContext,
    ) {
        for ((index, block) in blocks.withIndex()) {
            userBlock("$phase #${index + 1}") { block(context) }
        }
    }

    private suspend fun print(text: String) {
        output.write(Destination.Stdout, text)
    }

    private suspend inline fun userBlock(label: String, record: Record? = null, block: () -> Unit) {
        currentCoroutineContext().ensureActive()
        try {
            block()
        } catch (error: Throwable) {
            currentCoroutineContext().ensureActive()
            val location = record?.let { ", ${it.location()}" }.orEmpty()
            throw IllegalStateException("Анализатор '${config.name}', $label$location: ${error.message}", error)
        }
    }
}
