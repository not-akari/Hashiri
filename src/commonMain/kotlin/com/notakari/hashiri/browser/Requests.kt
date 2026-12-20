package com.notakari.hashiri.browser

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

public val DefaultRenderTimeout: Duration = 20.seconds

public val MaxRenderTimeout: Duration = 85.seconds

// A page to load and read, with what to wait for and a script to run in it.
public data class RenderRequest(
    val url: String,
    val waitFor: String? = null,
    val waitForResource: String? = null,
    val capture: String? = null,
    val script: String? = null,
    // Runs before the page's own scripts and answers through the same result as script.
    val early: String? = null,
    val userAgent: String? = null,
    // Markup shown at the address instead of what the site would send.
    val html: String? = null,
    val timeout: Duration = DefaultRenderTimeout,
    val settle: Duration = 300.milliseconds,
)

public data class RenderResult(
    val html: String,
    val url: String,
    val resources: List<String> = emptyList(),
    val result: String? = null,
    // True when what was waited for never showed up. The page is still returned so the reason can be seen.
    val timedOut: Boolean = false,
)

// A request made from inside a page of the site, so the browser's cookies and clearance go with it.
public data class BrowserFetchRequest(
    val url: String,
    val method: String = "GET",
    val headers: Map<String, String> = emptyMap(),
    val body: String? = null,
    // Asks for the bytes of the answer, which come back as base64 text.
    val binary: Boolean = false,
    // A page of the site to make the request from. A bare page loads much faster than a busy front page.
    val page: String? = null,
    val timeout: Duration = DefaultRenderTimeout,
) {
    // The page the request is made from, the one named or the site's front page.
    val pageUrl: String
        get() {
            val named = page?.trim().orEmpty()
            return if (named.startsWith("http://") || named.startsWith("https://")) named else siteOf(url) + "/"
        }
}

public data class BrowserFetchResult(
    val statusCode: Int,
    val url: String,
    val body: String,
    val headers: Map<String, String>,
    val binary: Boolean = false,
)

// What an app gives the engine as its browser: one off pages, requests made inside a site, and a window for a person.
public interface PageBrowser {
    public suspend fun render(request: RenderRequest): RenderResult

    public suspend fun fetch(request: BrowserFetchRequest): BrowserFetchResult

    // Opens the site in a window a person can see and returns when it is closed.
    public suspend fun solve(url: String) {}
}
