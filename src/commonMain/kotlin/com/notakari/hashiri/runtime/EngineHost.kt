package com.notakari.hashiri.runtime

import com.notakari.hashiri.browser.PageBrowser
import com.notakari.hashiri.net.ExchangeListener
import com.notakari.hashiri.net.HttpRules
import com.notakari.hashiri.net.Transport

// The kinds of lines a source writes to its console.
public enum class LogLevel { Debug, Log, Info, Warn, Error }

// One console line from a source.
public data class LogLine(val sourceId: String, val level: LogLevel, val text: String, val at: Long)

// What a source asks a real browser to do through executeInWebView.
public data class PageJob(
    val url: String?,
    val html: String?,
    val baseUrl: String?,
    val script: String,
    val timeoutMillis: Long,
    val beforePageScripts: Boolean,
)

// What the app around the engine gives every source: settings, saved state, a browser and a place for logs.
public interface EngineHost {
    public fun setting(sourceId: String, key: String): String? = null

    public suspend fun store(sourceId: String, key: String, json: String) {}

    public suspend fun retrieve(sourceId: String, key: String): String? = null

    public suspend fun runPage(sourceId: String, job: PageJob): Result<String> =
        Result.failure(UnsupportedOperationException("executeInWebView needs a browser, and this app has none"))

    public suspend fun verifyInBrowser(sourceId: String, url: String) {}

    public fun log(line: LogLine) {}
}

// How a runtime is set up, with the defaults the format describes.
public data class EngineOptions(
    val transport: Transport,
    val host: EngineHost = object : EngineHost {},
    val rules: HttpRules = HttpRules(),
    val listener: ExchangeListener? = null,
    val giveAtob: Boolean = true,
    val memoryLimitBytes: Long = 256L * 1024 * 1024,
    val callTimeoutMillis: Long = 60_000,
    // A real browser for executeInWebView, bot checks and requests made inside a site. Null means none.
    val browser: PageBrowser? = null,
)
