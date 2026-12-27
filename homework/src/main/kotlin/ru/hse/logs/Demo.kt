package ru.hse.logs

import kotlin.time.Duration.Companion.seconds

internal fun demoSources(options: DemoOptions) = sources {
    file("application") {
        path = options.input
        mode = if (options.scenario == "follow") FOLLOW else ONCE
        invalid = SKIP
    }
    if (options.scenario == "mixed") {
        http("billing") {
            url = options.url
            poll = 1.seconds
            timeout = 5.seconds
            retry {
                attempts = 3
                delay = 1.seconds
            }
        }
    }
}

internal fun demoAnalyzers() = analyzers {
    analyzer("errors") {
        on("count-errors") { R.stringOrNull("level") == "ERROR" } action {
            countBy("services", R.string("service"))
        }
        END {
            report("services")
        }
    }
    analyzer("slow_requests") {
        val total = variable("total", 0L)
        BEGIN {
            print("Starting slow request analysis")
        }
        on("slow") { (R.numberOrNull("duration") ?: 0.0) >= 1000.0 } action {
            total.value++
            print(R["timestamp"], R["service"], R["message"])
        }
        END {
            print("Slow requests:", total.value)
        }
    }
}

internal fun demoReports(options: DemoOptions) = reports {
    if (options.scenario == "follow" || options.scenario == "mixed") {
        report("statistics") {
            analyzers(ALL)
            every(2.seconds)
            stderr()
        }
    }
    options.report?.let { path ->
        report("errors_by_service") {
            analyzers("errors")
            counters("services")
            afterEach(2)
            file(path)
        }
    }
}
