package com.notakari.hashiri.check

import com.notakari.hashiri.repo.SourceEntry
import com.notakari.hashiri.runtime.EngineOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

// One source to check, with its code already read.
public data class CheckJob(val entry: SourceEntry, val code: String?, val hashMatches: Boolean? = null)

// How a run over many sources behaves.
public data class RunSettings(
    val parallel: Int = 8,
    val depth: CheckDepth = CheckDepth.Quick,
    val retryFailed: Boolean = true,
    val retryWaitMillis: Long = 5_000,
    val sourceTimeoutMillis: Long = 180_000,
)

// What a run tells its watcher while it goes.
public interface RunListener {
    public fun started(entry: SourceEntry) {}

    public fun step(entry: SourceEntry, step: CheckStep) {}

    public fun finished(report: SourceReport) {}
}

// Checks many sources at once, each in its own engine, so one broken or stuck source never stops the rest.
public class CheckRunner(private val options: () -> EngineOptions, private val settings: RunSettings = RunSettings()) {
    public suspend fun run(jobs: List<CheckJob>, listener: RunListener = object : RunListener {}): List<SourceReport> {
        val reports = arrayOfNulls<SourceReport>(jobs.size)
        val gate = Semaphore(settings.parallel.coerceIn(1, 64))
        coroutineScope {
            jobs.forEachIndexed { index, job ->
                launch {
                    gate.withPermit {
                        listener.started(job.entry)
                        reports[index] = checkOne(job, listener).also(listener::finished)
                    }
                }
            }
        }
        return reports.filterNotNull()
    }

    private suspend fun checkOne(job: CheckJob, listener: RunListener): SourceReport {
        val first = once(job, listener)
        if (!settings.retryFailed || first.outcome != Outcome.Fail) return first
        delay(settings.retryWaitMillis)
        val second = once(job, listener)
        return second.copy(attempts = 2)
    }

    private suspend fun once(job: CheckJob, listener: RunListener): SourceReport {
        val check = SourceCheck(job.entry, job.code, options(), settings.depth, job.hashMatches) { listener.step(job.entry, it) }
        val started = com.notakari.hashiri.nowMillis()
        return try {
            withTimeoutOrNull(settings.sourceTimeoutMillis) { check.run() } ?: stuck(job, started)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Throwable) {
            val step = CheckStep("engine", Outcome.Fail, error.message ?: error.toString())
            SourceReport(job.entry.id, job.entry.name, job.entry.version, listOf(step), com.notakari.hashiri.nowMillis() - started, started)
        }
    }

    private fun stuck(job: CheckJob, started: Long): SourceReport {
        val step = CheckStep("time", Outcome.Fail, "the whole check took longer than ${settings.sourceTimeoutMillis / 1000} s")
        return SourceReport(job.entry.id, job.entry.name, job.entry.version, listOf(step), settings.sourceTimeoutMillis, started)
    }
}
