package com.notakari.hashiri.browser

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

// A hidden page in the browser helper. Its eval waits for a promise, as the helper answers once the script settles.
public class HelperRenderPage internal constructor(private val helper: WebHelper, private val page: Long) : RenderPage {
    override val waits: Boolean get() = true

    override suspend fun load(url: String): Unit = checked(
        helper.ask(
            "load",
            mapOf(
                "page" to JsonPrimitive(page),
                "url" to JsonPrimitive(url),
            ),
        ),
        url,
    )

    override suspend fun loadMarkup(html: String, baseUrl: String): Unit = checked(
        helper.ask(
            "load",
            mapOf(
                "page" to JsonPrimitive(page),
                "url" to JsonPrimitive(baseUrl),
                "html" to JsonPrimitive(html),
            ),
        ),
        baseUrl,
    )

    // A page that answered at all loaded, a bot check included, which is waited out after. Only a page the browser could not reach failed.
    private fun checked(reply: JsonObject, url: String) {
        val status = (reply["status"] as? JsonPrimitive)?.intOrNull ?: 0
        if (status > 0 || reply["ok"] == JsonPrimitive(true)) return
        if (reply.text("url").orEmpty().contains("__cf_chl_")) return
        val web = (reply["web"] as? JsonPrimitive)?.intOrNull
        throw PageLoadException(
            "The page could not be loaded (error $web) at ${url.substringAfter("://").substringBefore('/')}",
        )
    }

    override suspend fun eval(script: String): String {
        val value = helper.ask("eval", mapOf("page" to JsonPrimitive(page), "script" to JsonPrimitive(script)))["value"]
        return if (value == null ||
            value is JsonNull
        ) {
            "null"
        } else {
            (value as? JsonPrimitive)?.content ?: value.toString()
        }
    }

    override suspend fun runFirst(script: String) {
        helper.ask("first", mapOf("page" to JsonPrimitive(page), "script" to JsonPrimitive(script)))
    }

    override suspend fun close() {
        try {
            withContext(NonCancellable) { runCatching { helper.ask("close", mapOf("page" to JsonPrimitive(page))) } }
        } finally {
            helper.pageClosed()
        }
    }
}

// Hidden pages in the browser helper, and in the app's own browser when the helper cannot run here.
public class HelperRenderPageFactory(private val helper: WebHelper, private val fallback: RenderPageFactory? = null) :
    RenderPageFactory {
    override suspend fun open(userAgent: String?): RenderPage {
        if (helper.usable) {
            helper.pageOpened()
            try {
                val page =
                    (helper.ask("open")["page"] as? JsonPrimitive)?.longOrNull
                        ?: throw PageLoadException("The browser gave no page")
                return HelperRenderPage(helper, page)
            } catch (error: WebHelper.Unavailable) {
                helper.pageClosed()
                BrowserLog.say("using the app's own browser, ${error.message}")
            } catch (error: Throwable) {
                helper.pageClosed()
                throw error
            }
        }
        return fallback?.open(userAgent) ?: throw BrowserUnavailableException("The browser helper cannot run here")
    }
}

// The window a person passes a check in, from the browser helper, so what they pass counts for its hidden pages.
public class HelperChallengeSolver(private val helper: WebHelper, private val fallback: ChallengeSolver? = null) : ChallengeSolver {
    override suspend fun solve(url: String) {
        if (!helper.usable) return fallback?.solve(url) ?: throw BrowserUnavailableException("The browser helper cannot run here")
        helper.pageOpened()
        val page = try {
            (helper.ask("show", mapOf("url" to JsonPrimitive(url)))["page"] as? JsonPrimitive)?.longOrNull
        } catch (error: WebHelper.Unavailable) {
            helper.pageClosed()
            return fallback?.solve(url) ?: throw BrowserUnavailableException("The browser helper cannot run here")
        } catch (error: Throwable) {
            helper.pageClosed()
            throw error
        }
        if (page == null) {
            helper.pageClosed()
            return
        }
        BrowserLog.say("a window is open for a person to pass the bot check at ${url.substringAfter("://").substringBefore('/')}",
        )
        var done = false
        try {
            helper.awaitClosed(page)
            done = true
        } finally {
            // A wait that was called off closes the window too, so no empty window is left behind.
            if (!done) {
                withContext(
                    NonCancellable,
                ) { runCatching { helper.ask("close", mapOf("page" to JsonPrimitive(page))) } }
            }
            helper.pageClosed()
        }
    }
}
