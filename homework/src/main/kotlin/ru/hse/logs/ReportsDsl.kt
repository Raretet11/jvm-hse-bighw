package ru.hse.logs

import kotlin.time.Duration

data object ALL

internal sealed interface Selection {
    data object All : Selection
    data class Names(val names: List<String>) : Selection
}

internal sealed interface Trigger {
    data class Periodic(val interval: Duration) : Trigger
    data class AfterEach(val count: Long) : Trigger
}

internal sealed interface Destination {
    data object Stdout : Destination
    data object Stderr : Destination
    data class File(val path: String) : Destination
}

internal data class ReportConfig(
    val name: String,
    val analyzers: List<Selection>,
    val variables: List<Selection>,
    val counters: List<Selection>,
    val triggers: List<Trigger>,
    val destinations: List<Destination>,
)

class Reports internal constructor(internal val entries: List<ReportConfig>)

fun reports(configure: ReportsBuilder.() -> Unit): Reports =
    ReportsBuilder().apply(configure).build()

@LogsDsl
class ReportsBuilder internal constructor() {
    private val entries = mutableListOf<ReportConfig>()

    fun report(name: String, configure: ReportBuilder.() -> Unit) {
        entries.add(ReportBuilder().apply(configure).build(name))
    }

    internal fun build() = Reports(entries.toList())
}

@LogsDsl
@Suppress("UNUSED_PARAMETER")
class ReportBuilder internal constructor() {
    private val analyzers = mutableListOf<Selection>()
    private val variables = mutableListOf<Selection>()
    private val counters = mutableListOf<Selection>()
    private val triggers = mutableListOf<Trigger>()
    private val destinations = mutableListOf<Destination>()

    fun analyzers(all: ALL) { analyzers.add(Selection.All) }
    fun analyzers(vararg names: String) { analyzers.add(Selection.Names(names.toList())) }

    fun variables(all: ALL) { variables.add(Selection.All) }
    fun variables(vararg names: String) { variables.add(Selection.Names(names.toList())) }

    fun counters(all: ALL) { counters.add(Selection.All) }
    fun counters(vararg names: String) { counters.add(Selection.Names(names.toList())) }

    fun every(interval: Duration) { triggers.add(Trigger.Periodic(interval)) }
    fun afterEach(count: Int) = afterEach(count.toLong())
    fun afterEach(count: Long) { triggers.add(Trigger.AfterEach(count)) }

    fun stdout() { destinations.add(Destination.Stdout) }
    fun stderr() { destinations.add(Destination.Stderr) }
    fun file(path: String) { destinations.add(Destination.File(path)) }

    internal fun build(name: String) = ReportConfig(
        name, analyzers.toList(), variables.toList(), counters.toList(), triggers.toList(), destinations.toList(),
    )
}
