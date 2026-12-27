package ru.hse.logs

import java.net.URI
import java.net.URLDecoder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration

internal data class ReportPlan(
    val name: String,
    val analyzerNames: Set<String>,
    val variables: Selection?,
    val counters: Selection?,
    val trigger: Trigger,
    val destination: Destination,
)

internal fun validate(
    inputs: Sources,
    processing: Analyzers,
    reporting: Reports,
): List<ReportPlan> {
    unique(inputs.entries.map { it.name }, "источники")
    unique(processing.entries.map { it.name }, "анализаторы")
    unique(reporting.entries.map { it.name }, "отчёты")

    val inputPaths = inputs.entries.mapNotNull { source ->
        val label = "Источник '${source.name}'"
        when (source) {
            is FileSource -> parsePath(source.path, "$label: path")
            is HttpSource -> {
                httpUri(source.url, label)
                positive(source.poll, "$label: poll")
                positive(source.timeout, "$label: timeout")
                positive(source.retryDelay, "$label: retry.delay")
                require(source.attempts >= 0) { "$label: retry.attempts должно быть неотрицательным" }
                require(source.maxResponseBytes > 0) { "$label: maxResponseBytes должно быть положительным" }
                null
            }
        }
    }

    val analyzers = processing.entries.associateBy { it.name }
    for (analyzer in processing.entries) {
        val label = "Анализатор '${analyzer.name}'"
        unique(analyzer.rules.map { it.name }, "$label, правила")
        unique(analyzer.variables.map { it.name }, "$label, переменные")
        for (variable in analyzer.variables) {
            require(variable.initial is Number || variable.initial is String || variable.initial is Boolean) {
                "$label: некорректное начальное значение переменной '${variable.name}'"
            }
        }
    }

    val outputPaths = mutableListOf<Path>()
    return reporting.entries.map { report ->
        val label = "Отчёт '${report.name}'"
        val analyzerNames = selectNames(one(report.analyzers, "$label: analyzers"), analyzers.keys, label)
        val variables = optionalSelection(report.variables, "$label: variables")
        val counters = optionalSelection(report.counters, "$label: counters")
        for (name in analyzerNames) {
            require(name in analyzers) { "$label: неизвестный анализатор '$name'" }
            if (variables is Selection.Names) {
                val known = analyzers.getValue(name).variables.map { it.name }.toSet()
                for (variable in variables.names) {
                    require(variable in known) { "$label: неизвестная переменная '$variable' анализатора '$name'" }
                }
            }
        }
        val trigger = one(report.triggers, "$label: every/afterEach")
        when (trigger) {
            is Trigger.Periodic -> positive(trigger.interval, "$label: every")
            is Trigger.AfterEach -> require(trigger.count > 0) { "$label: afterEach должно быть положительным" }
        }
        val destination = when (val target = one(report.destinations, "$label: получатель")) {
            is Destination.File -> {
                val path = parsePath(target.path, "$label: file")
                require(inputPaths.none { sameFile(it, path) }) { "$label: файл '$path' используется как источник" }
                val shared = outputPaths.firstOrNull { sameFile(it, path) }
                if (shared == null) outputPaths.add(path)
                Destination.File((shared ?: path).toString())
            }
            else -> target
        }
        ReportPlan(report.name, analyzerNames, variables, counters, trigger, destination)
    }
}

internal fun httpUri(value: String?, label: String): URI {
    val uri = try {
        URI(requireNotNull(value))
    } catch (error: Exception) {
        throw IllegalArgumentException("$label: некорректный url", error)
    }
    require(uri.scheme.equals("http", true) || uri.scheme.equals("https", true)) {
        "$label: url должен использовать http или https"
    }
    require(uri.host != null && uri.port in -1..65535 && uri.fragment == null && uri.userInfo == null) {
        "$label: некорректный url"
    }
    val queryKeys = uri.rawQuery.orEmpty().split('&').map {
        URLDecoder.decode(it.substringBefore('='), Charsets.UTF_8)
    }
    require("cursor" !in queryKeys) { "$label: url уже содержит параметр cursor" }
    return uri
}

private fun parsePath(value: String?, label: String): Path {
    require(!value.isNullOrBlank()) { "$label: требуется путь" }
    return try {
        resolvePath(Path.of(value).toAbsolutePath(), mutableSetOf())
    } catch (error: Exception) {
        throw IllegalArgumentException("$label: некорректный путь '$value'", error)
    }
}

private fun resolvePath(path: Path, links: MutableSet<Path>): Path {
    val parent = path.parent ?: return path
    val resolved = resolvePath(parent, links).resolve(path.fileName).normalize()
    if (!Files.isSymbolicLink(resolved)) return resolved

    require(links.add(resolved)) { "Циклическая символическая ссылка '$resolved'" }
    try {
        val target = Files.readSymbolicLink(resolved)
        return resolvePath(resolved.parent.resolve(target), links)
    } finally {
        links.remove(resolved)
    }
}

private fun sameFile(first: Path, second: Path): Boolean =
    first == second || Files.exists(first) && Files.exists(second) && Files.isSameFile(first, second)

private fun unique(names: List<String>, label: String) {
    val seen = mutableSetOf<String>()
    for (name in names) {
        require(name.isNotBlank()) { "$label: пустое имя" }
        require(seen.add(name)) { "$label: повторное имя '$name'" }
    }
}

private fun positive(value: Duration, label: String) {
    require(value.isFinite() && value.isPositive()) { "$label: требуется положительный конечный интервал" }
}

private fun <T> one(values: List<T>, label: String): T {
    require(values.size == 1) { "$label: требуется ровно одна настройка" }
    return values.single()
}

private fun optionalSelection(values: List<Selection>, label: String): Selection? {
    require(values.size <= 1) { "$label: повторная настройка" }
    return values.singleOrNull()?.also { selectNames(it, emptySet(), label) }
}

internal fun selectNames(selection: Selection, all: Set<String>, label: String = ""): Set<String> =
    when (selection) {
        Selection.All -> all
        is Selection.Names -> {
            require(selection.names.isNotEmpty()) { "$label: требуется непустой список имён" }
            selection.names.toSet()
        }
    }
