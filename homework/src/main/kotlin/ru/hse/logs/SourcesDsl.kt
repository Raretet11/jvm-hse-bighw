package ru.hse.logs

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

@DslMarker
annotation class LogsDsl

enum class FileMode { ONCE, FOLLOW }
enum class InvalidPolicy { FAIL, SKIP }

val ONCE = FileMode.ONCE
val FOLLOW = FileMode.FOLLOW
val FAIL = InvalidPolicy.FAIL
val SKIP = InvalidPolicy.SKIP

class Sources internal constructor(internal val entries: List<SourceConfig>)

internal sealed interface SourceConfig {
    val name: String
    val invalid: InvalidPolicy
}

internal data class FileSource(
    override val name: String,
    override val invalid: InvalidPolicy,
    val path: String?,
    val mode: FileMode,
) : SourceConfig

internal data class HttpSource(
    override val name: String,
    override val invalid: InvalidPolicy,
    val url: String?,
    val poll: Duration,
    val timeout: Duration,
    val attempts: Int,
    val retryDelay: Duration,
    val maxResponseBytes: Int,
) : SourceConfig

fun sources(configure: SourcesBuilder.() -> Unit): Sources =
    SourcesBuilder().apply(configure).build()

@LogsDsl
class SourcesBuilder internal constructor() {
    private val entries = mutableListOf<SourceConfig>()

    fun file(name: String, configure: FileSourceBuilder.() -> Unit) {
        val settings = FileSourceBuilder().apply(configure)
        entries.add(FileSource(name, settings.invalid, settings.path, settings.mode))
    }

    fun http(name: String, configure: HttpSourceBuilder.() -> Unit) {
        val settings = HttpSourceBuilder().apply(configure)
        entries.add(settings.build(name))
    }

    internal fun build() = Sources(entries.toList())
}

@LogsDsl
class FileSourceBuilder internal constructor() {
    var path: String? = null
    var mode: FileMode = ONCE
    var invalid: InvalidPolicy = FAIL
}

@LogsDsl
class HttpSourceBuilder internal constructor() {
    var url: String? = null
    var poll: Duration = 2.seconds
    var timeout: Duration = 5.seconds
    var invalid: InvalidPolicy = FAIL
    var maxResponseBytes: Int = 1048576
    private var retries = RetryBuilder()

    fun retry(configure: RetryBuilder.() -> Unit) {
        retries = RetryBuilder().apply(configure)
    }

    internal fun build(name: String) =
        HttpSource(name, invalid, url, poll, timeout, retries.attempts, retries.delay, maxResponseBytes)
}

@LogsDsl
class RetryBuilder internal constructor() {
    var attempts: Int = 0
    var delay: Duration = 1.seconds
}
