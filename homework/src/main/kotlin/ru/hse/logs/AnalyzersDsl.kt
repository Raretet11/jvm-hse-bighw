package ru.hse.logs

class Analyzers internal constructor(internal val entries: List<AnalyzerConfig>)

internal data class AnalyzerConfig(
    val name: String,
    val variables: List<Variable<*>>,
    val rules: List<Rule>,
    val begin: List<suspend StateContext.() -> Unit>,
    val end: List<suspend StateContext.() -> Unit>,
)

class Variable<T : Any> internal constructor(internal val name: String, internal val initial: T)

internal data class Rule(
    val name: String,
    val condition: ConditionContext.() -> Boolean,
    val action: suspend ActionContext.() -> Unit,
)

@LogsDsl
class ConditionContext internal constructor(val R: Record)

@LogsDsl
open class StateContext internal constructor(
    private val state: AnalyzerState,
    private val output: suspend (String) -> Unit,
) {
    var <T : Any> Variable<T>.value: T
        get() = state.get(this)
        set(value) { state.set(this, value) }

    fun countBy(name: String, key: String) {
        val counter = state.counters.getOrPut(name) { mutableMapOf() }
        counter[key] = Math.incrementExact(counter[key] ?: 0L)
    }

    suspend fun print(vararg values: Any?) {
        output(tsv(state.name, *values))
    }

    suspend fun report(name: String) {
        for ((key, count) in state.counters[name].orEmpty().toSortedMap()) {
            output(tsv(state.name, name, key, count))
        }
    }
}

@LogsDsl
class ActionContext internal constructor(
    val R: Record,
    state: AnalyzerState,
    output: suspend (String) -> Unit,
) : StateContext(state, output)

internal class AnalyzerState(config: AnalyzerConfig) {
    val name = config.name
    private val variables = config.variables.associateWithTo(mutableMapOf()) { it.initial }
    val counters = mutableMapOf<String, MutableMap<String, Long>>()
    var processed = 0L

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> get(variable: Variable<T>): T = variables.getValue(variable) as T

    fun <T : Any> set(variable: Variable<T>, value: T) {
        require(variable in variables) { "Переменная '${variable.name}' не принадлежит анализатору '$name'" }
        variables[variable] = value
    }

    fun variableValues(): Map<String, Any> = variables.entries.associate { it.key.name to it.value }
}

fun analyzers(configure: AnalyzersBuilder.() -> Unit): Analyzers =
    AnalyzersBuilder().apply(configure).build()

@LogsDsl
class AnalyzersBuilder internal constructor() {
    private val entries = mutableListOf<AnalyzerConfig>()

    fun analyzer(name: String, configure: AnalyzerBuilder.() -> Unit) {
        entries.add(AnalyzerBuilder().apply(configure).build(name))
    }

    internal fun build() = Analyzers(entries.toList())
}

@LogsDsl
class AnalyzerBuilder internal constructor() {
    private val variables = mutableListOf<Variable<*>>()
    private val rules = mutableListOf<Rule>()
    private val begin = mutableListOf<suspend StateContext.() -> Unit>()
    private val end = mutableListOf<suspend StateContext.() -> Unit>()

    fun <T : Any> variable(name: String, initial: T): Variable<T> =
        Variable(name, initial).also { variables.add(it) }

    fun BEGIN(block: suspend StateContext.() -> Unit) {
        begin.add(block)
    }

    fun END(block: suspend StateContext.() -> Unit) {
        end.add(block)
    }

    fun on(name: String, condition: ConditionContext.() -> Boolean = { true }): RuleBuilder =
        RuleBuilder { action -> rules.add(Rule(name, condition, action)) }

    internal fun build(name: String) =
        AnalyzerConfig(name, variables.toList(), rules.toList(), begin.toList(), end.toList())
}

@LogsDsl
class RuleBuilder internal constructor(
    private val register: (suspend ActionContext.() -> Unit) -> Unit,
) {
    infix fun action(block: suspend ActionContext.() -> Unit) {
        register(block)
    }
}
