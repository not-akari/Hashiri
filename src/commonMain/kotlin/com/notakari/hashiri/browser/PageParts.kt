package com.notakari.hashiri.browser

import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.time.Duration.Companion.milliseconds

// One hidden browser page. Each platform gives its own, and the rest works through eval.
public interface RenderPage {
    // Opens the address and returns when the page finished loading, or throws a load exception.
    public suspend fun load(url: String)

    // Shows markup as if it came from the address, so it runs there with the cookies of the site.
    public suspend fun loadMarkup(html: String, baseUrl: String)

    // Runs a script in the page and returns what it gave back, as text.
    public suspend fun eval(script: String): String

    // True when eval waits for a promise the script gives, so work in the page is waited for with one call.
    public val waits: Boolean get() = false

    // Sets a script that runs in every new document before the page's own scripts.
    public suspend fun runFirst(script: String) {}

    public suspend fun close()
}

public fun interface RenderPageFactory {
    // Opens a new page. A null user agent keeps the browser's own.
    public suspend fun open(userAgent: String?): RenderPage
}

// Where the browser parts write what they do. Set by the app, quiet by default.
public object BrowserLog {
    public var sink: ((String) -> Unit)? = null

    internal fun say(text: String) {
        sink?.invoke(text)
    }
}

// The browser could not be started here.
public class BrowserUnavailableException(message: String) : Exception(message)

// The page could not be loaded. A first failure is tried once more.
public class PageLoadException(message: String) : Exception(message)

// The page did not give a usable answer.
public class PageAnswerException(message: String) : Exception(message)

// Opens the address, and tries once more if the page failed to load.
internal suspend fun loadWithRetry(page: RenderPage, url: String) {
    try {
        page.load(url)
    } catch (_: PageLoadException) {
        delay(700.milliseconds)
        page.load(url)
    }
}

// An object of text values, such as headers, with the values that are not text left out.
internal fun JsonObject.stringMap(key: String): Map<String, String> = (this[key] as? JsonObject)
    ?.mapNotNull { (name, value) -> (value as? JsonPrimitive)?.takeIf { it.isString }?.let { name to it.content } }
    .orEmpty()
    .toMap()

internal fun JsonObject.flag(key: String): Boolean = (this[key] as? JsonPrimitive)?.content == "true"

internal fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun JsonObject.strings(key: String): List<String> =
    (this[key] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }

// Text as a quoted string that is safe to place inside a script.
internal fun quoteForScript(text: String): String = JsonPrimitive(text).toString()

// A page answers a script with base64 of JSON, which the platform may wrap in quotes.
@OptIn(ExperimentalEncodingApi::class)
internal fun decodePageAnswer(raw: String): JsonObject {
    val clean = raw.replace("\"", "").replace("\\", "").filterNot { it.isWhitespace() }
    if (clean.isEmpty() || clean == "null") throw PageAnswerException("The page gave no answer, it may have been closed")
    return try {
        val padded = clean.padEnd((clean.length + 3) / 4 * 4, '=')
        Json.parseToJsonElement(Base64.Default.decode(padded).decodeToString()).jsonObject
    } catch (error: IllegalArgumentException) {
        throw PageAnswerException("The page gave an answer that could not be read: ${error.message}")
    }
}

internal fun siteOf(url: String): String {
    val scheme = url.substringBefore("://", "")
    if (scheme.isEmpty()) return url
    return "$scheme://" + url.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
}
