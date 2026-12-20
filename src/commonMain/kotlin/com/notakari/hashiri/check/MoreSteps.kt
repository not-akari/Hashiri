package com.notakari.hashiri.check

import com.notakari.hashiri.net.HttpRequest
import com.notakari.hashiri.net.resolveUrl
import com.notakari.hashiri.nowMillis
import com.notakari.hashiri.runtime.CallResult
import com.notakari.hashiri.runtime.EngineHost
import com.notakari.hashiri.runtime.SourceRuntime
import com.notakari.hashiri.shape.ShapeCheck
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.update

// The host a check gives a source: it can set settings for a try and notes every key the source reads.
@OptIn(ExperimentalAtomicApi::class)
internal class TryHost(private val inner: EngineHost) : EngineHost by inner {
    private val overrides = AtomicReference<Map<String, String>>(emptyMap())
    private val keys = AtomicReference<Set<String>>(emptySet())

    val read: Set<String> get() = keys.load()

    fun set(key: String, value: String?) = overrides.update { if (value == null) it - key else it + (key to value) }

    override fun setting(sourceId: String, key: String): String? {
        keys.update { it + key }
        return overrides.load()[key] ?: inner.setting(sourceId, key)
    }
}

private const val MaxSettingTries = 12
private const val MaxDateRounds = 3

// A source of both kinds is browsed once as comics and once as novels.
internal suspend fun SourceCheck.halves(js: SourceRuntime) {
    if (entryOf.medium != "both") return
    for (medium in listOf("comics", "novel")) {
        val got = call(js, "browse as $medium", "getSearchResults", listOf(request(medium = medium)), ShapeCheck::searchResults)
        if (got != null && results(got).isEmpty()) change("browse as $medium", Outcome.Warn, "returned no titles")
    }
}

// Every select and toggle setting is tried with its other values on the first page of Browse.
internal suspend fun SourceCheck.settingValues(js: SourceRuntime, feed: String) {
    val tries = entryOf.settingsSchema.flatMap { field ->
        val key = field.key ?: return@flatMap emptyList()
        val now = (field.default as? JsonPrimitive)?.content
        when (field.type) {
            "select" -> field.options.map { it.value }.filter { it != (now ?: field.options.firstOrNull()?.value) }.take(3)
            "toggle" -> listOf(if (now == "true") "false" else "true")
            else -> emptyList()
        }.map { Triple(key, field.label.ifBlank { key }, it) }
    }.take(MaxSettingTries)
    for ((key, label, value) in tries) {
        tryHost.set(key, value)
        val name = "setting $label = $value"
        val got = call(js, name, "getSearchResults", listOf(request(feed = feed)), ShapeCheck::searchResults)
        if (got != null && results(got).isEmpty()) change(name, Outcome.Warn, "Browse shows no titles with this value")
        tryHost.set(key, null)
    }
}

// Keys the source reads that versioning.json gives no way to set.
internal fun SourceCheck.settingsRead() {
    val listed = entryOf.settingsSchema.mapNotNull { it.key }.toSet()
    val unknown = tryHost.read - listed
    if (unknown.isNotEmpty()) add("settings", Outcome.Warn, "reads ${unknown.joinToString()} but settingsSchema does not list it")
}

// The repository icon must load as a picture.
internal suspend fun SourceCheck.icon() {
    var url = entryOf.iconUrl ?: return add("icon", Outcome.Warn, "versioning.json has no iconUrl")
    val started = nowMillis()
    val answer = runCatching {
        var response = options.transport.send(HttpRequest(url))
        var hops = 0
        while (response.status in 300..399 && hops++ < 5) {
            url = resolveUrl(url, response.headers["location"] ?: break)
            response = options.transport.send(HttpRequest(url))
        }
        response
    }
    val millis = nowMillis() - started
    val response = answer.getOrElse { return add("icon", Outcome.Warn, "could not load: ${it.message}", millis) }
    val type = response.headers["content-type"].orEmpty()
    when {
        response.status !in 200..299 -> add("icon", Outcome.Warn, "answered ${response.status}", millis)
        !type.startsWith("image/") && type.isNotEmpty() -> add("icon", Outcome.Warn, "is $type, not a picture", millis)
        else -> add("icon", Outcome.Pass, "${response.body.size / 1024} KB", millis)
    }
}

// getChapterDates is called a few rounds the way the app merges dates in.
internal suspend fun SourceCheck.chapterDates(js: SourceRuntime, mangaId: String) {
    if ("getChapterDates" !in js.methods) return
    var found = 0
    var millis = 0L
    repeat(MaxDateRounds) { round ->
        val result = js.call("getChapterDates", listOf(JsonPrimitive(mangaId)))
        if (result is CallResult.Failure) return add("chapter dates", Outcome.Fail, "round ${round + 1}: ${result.message}", millis + result.millis)
        val value = (result as? CallResult.Value) ?: return
        millis += value.millis
        val root = value.value as? JsonObject ?: return add("chapter dates", Outcome.Fail, "must return { dates, remaining }", millis)
        val dates = root["dates"] as? JsonObject ?: return add("chapter dates", Outcome.Fail, "dates must be an object of chapter id to time", millis)
        val bad = dates.entries.firstOrNull { (it.value as? JsonPrimitive)?.doubleOrNull == null }
        if (bad != null) return add("chapter dates", Outcome.Warn, "dates.${bad.key} is not a number, the app leaves it out", millis)
        val seconds = dates.values.firstOrNull { ((it as JsonPrimitive).doubleOrNull ?: 0.0) in 1.0..99_999_999_999.0 }
        if (seconds != null) return add("chapter dates", Outcome.Warn, "times look like seconds, the app wants milliseconds", millis)
        found += dates.size
        val remaining = (root["remaining"] as? JsonPrimitive)?.doubleOrNull
            ?: return add("chapter dates", Outcome.Fail, "remaining must be a number", millis)
        if (remaining <= 0) return add("chapter dates", Outcome.Pass, "$found dates in ${round + 1} rounds", millis)
    }
    add("chapter dates", Outcome.Pass, "$found dates in $MaxDateRounds rounds, more left", millis)
}

// A title with volumesId lists its volumes like a second series, and one volume is opened.
internal suspend fun SourceCheck.volumes(js: SourceRuntime, info: JsonObject?, prose: Boolean) {
    val id = info?.get("volumesId") ?: return
    val volumesId = (id as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?: return add("volumes", Outcome.Fail, "volumesId must be a string")
    val list = call(js, "volumes", "getChapters", listOf(JsonPrimitive(volumesId)), ShapeCheck::chapters) as? JsonArray ?: return
    if (list.isEmpty()) return change("volumes", Outcome.Warn, "volumesId is set but the list is empty")
    open(js, volumesId, list, prose, "open volume")
}

// The first More Like This title must open.
internal suspend fun SourceCheck.related(js: SourceRuntime, info: JsonObject?) {
    val list = info?.get("related") as? JsonArray ?: return
    val id = list.firstNotNullOfOrNull { text(it as? JsonObject, "mangaId") }
        ?: return add("related", Outcome.Fail, "related titles need a mangaId")
    call(js, "related title", "getMangaDetails", listOf(JsonPrimitive(id)), ShapeCheck::details)
}

// The first person with a feed must list their titles.
internal suspend fun SourceCheck.cast(js: SourceRuntime, info: JsonObject?) {
    val list = info?.get("cast") as? JsonArray ?: return
    val person = list.mapNotNull { it as? JsonObject }.firstOrNull { text(it, "feed") != null } ?: return
    val feed = text(person, "feed") ?: return
    val request = buildJsonObject { put("title", ""); put("feed", feed) }
    val name = "cast ${text(person, "name") ?: feed}"
    val got = call(js, name, "getSearchResults", listOf(request), ShapeCheck::searchResults)
    if (got != null && results(got).isEmpty()) change(name, Outcome.Warn, "this person has no titles")
}
