package com.notakari.hashiri.check

import com.notakari.hashiri.net.Exchange
import com.notakari.hashiri.net.ExchangeKind
import com.notakari.hashiri.net.ExchangeListener
import com.notakari.hashiri.nowMillis
import com.notakari.hashiri.repo.SourceEntry
import com.notakari.hashiri.runtime.CallResult
import com.notakari.hashiri.runtime.EngineOptions
import com.notakari.hashiri.runtime.SourceLoadException
import com.notakari.hashiri.runtime.SourceRuntime
import com.notakari.hashiri.shape.Issue
import com.notakari.hashiri.shape.Severity
import com.notakari.hashiri.shape.ShapeCheck
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.update

// Runs one source through its methods the way an app would and reports every step.
@OptIn(ExperimentalAtomicApi::class)
public class SourceCheck(
    private val entry: SourceEntry,
    private val code: String?,
    private val base: EngineOptions,
    private val depth: CheckDepth = CheckDepth.Full,
    private val hashMatches: Boolean? = null,
    private val onStep: (CheckStep) -> Unit = {},
) {
    private val steps = mutableListOf<CheckStep>()
    private val seen = AtomicReference<List<Exchange>>(emptyList())
    internal val tryHost = TryHost(base.host)
    internal val entryOf: SourceEntry get() = entry
    internal val options: EngineOptions get() = base

    public suspend fun run(): SourceReport {
        val started = nowMillis()
        val runtime = load()
        if (runtime != null) {
            try {
                walk(runtime)
            } finally {
                runtime.close()
            }
        }
        if (depth == CheckDepth.Full) {
            settingsRead()
            icon()
        }
        network()
        val requests = synchronizedSeen().count { it.kind == ExchangeKind.Network || it.kind == ExchangeKind.Browser }
        return SourceReport(entry.id, entry.name, entry.version, steps.toList(), nowMillis() - started, started, requests = requests)
    }

    private suspend fun load(): SourceRuntime? {
        val text = code ?: return null.also { add("load", Outcome.Fail, "index.js is missing for ${entry.id}") }
        if (hashMatches == false) add("file hash", Outcome.Warn, "index.js does not match the sha256 in versioning.json, run the build step")
        val started = nowMillis()
        val listener = ExchangeListener { exchange ->
            seen.update { it + exchange }
            base.listener?.onExchange(exchange)
        }
        val runtime = try {
            SourceRuntime.load(entry.id, text, entry.hosts, base.copy(listener = listener, host = tryHost))
        } catch (error: SourceLoadException) {
            add("load", Outcome.Fail, error.message ?: "the file did not load", nowMillis() - started)
            return null
        }
        val missing = Required.filter { it !in runtime.methods }
        val declared = buildList {
            if ("genres" in entry.capabilities && "getSearchTags" !in runtime.methods) add("declares genres but has no getSearchTags")
            if (entry.isVideo && "getVideos" !in runtime.methods) add("is a video source but has no getVideos")
        }
        when {
            missing.isNotEmpty() -> add("load", Outcome.Fail, "missing ${missing.joinToString()}", nowMillis() - started)
            declared.isNotEmpty() -> add("load", Outcome.Fail, declared.joinToString(", "), nowMillis() - started)
            else -> add("load", Outcome.Pass, "${runtime.methods.size} methods", nowMillis() - started)
        }
        return runtime.takeIf { missing.isEmpty() }
    }

    private suspend fun walk(js: SourceRuntime) {
        val feeds = feeds(js)
        val browseFeed = feeds.firstOrNull() ?: "recent"
        val browse = call(js, "browse", "getSearchResults", listOf(request(feed = browseFeed)), ShapeCheck::searchResults)
        val titles = results(browse)
        if (browse != null && titles.isEmpty()) change("browse", Outcome.Fail, "no titles on the first page")
        if (depth == CheckDepth.Full) {
            pageTwo(js, "browse page 2", request(feed = browseFeed), browse)
            feeds.drop(1).take(MaxFeeds).forEach { feed ->
                val got = call(js, "feed $feed", "getSearchResults", listOf(request(feed = feed)), ShapeCheck::searchResults)
                if (got != null && results(got).isEmpty()) change("feed $feed", Outcome.Warn, "returned no titles")
            }
            genres(js)
        }
        val first = titles.firstOrNull { text(it, "mangaId") != null }
        val query = first?.let { pickQuery(text(it, "title").orEmpty()) }
        if (!query.isNullOrBlank()) {
            val found = call(js, "search \"$query\"", "getSearchResults", listOf(request(title = query)), ShapeCheck::searchResults)
            if (found != null && results(found).isEmpty()) change("search \"$query\"", Outcome.Warn, "found nothing for a word from a listed title")
            if (depth == CheckDepth.Full) pageTwo(js, "search page 2", request(title = query), found)
        }
        if (depth == CheckDepth.Full) {
            val none = call(js, "search for nothing", "getSearchResults", listOf(request(title = "zzqxkvjwpl")), ShapeCheck::searchResults)
            if (none == null) change("search for nothing", Outcome.Fail, "threw instead of returning an empty list")
            halves(js)
            settingValues(js, browseFeed)
        }
        val mangaId = first?.let { text(it, "mangaId") } ?: return
        val details = call(js, "details", "getMangaDetails", listOf(JsonPrimitive(mangaId)), ShapeCheck::details)
        val info = (details as? JsonObject)?.get("mangaInfo") as? JsonObject
        val prose = entry.isProse || (entry.medium == "both" && text(info, "medium") == "novel")
        val chapters = call(js, "chapters", "getChapters", listOf(JsonPrimitive(mangaId)), ShapeCheck::chapters) as? JsonArray
        if (chapters != null) open(js, mangaId, chapters, prose)
        if (depth == CheckDepth.Full) {
            if (chapters != null) chapterDates(js, mangaId)
            volumes(js, info, prose)
            related(js, info)
            cast(js, info)
        }
    }

    private suspend fun feeds(js: SourceRuntime): List<String> {
        if ("getSourceFeeds" !in js.methods) return emptyList()
        val result = js.call("getSourceFeeds")
        return when (result) {
            is CallResult.Value -> {
                record("feeds", ShapeCheck.feeds(result.value, result.promised), result.millis, "${(result.value as? JsonArray)?.size ?: 0} feeds")
                (result.value as? JsonArray).orEmpty().mapNotNull { text(it as? JsonObject, "id") }
            }
            is CallResult.Failure -> emptyList<String>().also { add("feeds", Outcome.Fail, result.message, result.millis) }
            is CallResult.Missing -> emptyList()
        }
    }

    private suspend fun pageTwo(js: SourceRuntime, name: String, request: JsonObject, first: JsonElement?) {
        val metadata = (first as? JsonObject)?.get("metadata") as? JsonObject ?: return
        val next = call(js, name, "getSearchResults", listOf(request, metadata), ShapeCheck::searchResults)
        val second = results(next)
        if (second.isNotEmpty() && text(second.first(), "mangaId") == text(results(first).firstOrNull(), "mangaId")) {
            change(name, Outcome.Fail, "page 2 starts with the same title as page 1, so the pager does not move")
        }
    }

    private suspend fun genres(js: SourceRuntime) {
        if ("getSearchTags" !in js.methods) return
        val tags = call(js, "genres", "getSearchTags", emptyList(), ShapeCheck::tags) as? JsonArray ?: return
        val first = tags.firstOrNull { text(it as? JsonObject, "id") != null } as? JsonObject ?: return
        val usable = text(first, "id") ?: return
        val shown = text(first, "label") ?: usable
        if ("genres" !in entry.capabilities) change("genres", Outcome.Warn, "has genres but versioning.json does not declare \"genres\"")
        val tag = buildJsonObject { put("id", usable); put("label", usable) }
        call(js, "genre filter", "getSearchResults", listOf(request(feed = "recent", tag = tag)), ShapeCheck::searchResults)
    }

    internal suspend fun open(js: SourceRuntime, mangaId: String, chapters: JsonArray, prose: Boolean, stepName: String = "") {
        val list = chapters.mapNotNull { it as? JsonObject }.filter { text(it, "id") != null }
        val numbered = list.all { (it["number"] as? JsonPrimitive)?.content?.toDoubleOrNull() != null }
        val newestFirst = if (numbered) list.sortedByDescending { (it["number"] as JsonPrimitive).content.toDouble() } else list
        val open = newestFirst.filterNot { gated.containsMatchIn(text(it, "name").orEmpty()) }
        val video = entry.isVideo
        val method = if (video) "getVideos" else "getChapterDetails"
        val tries = open.take(3) + if (depth == CheckDepth.Full && open.size > 3) listOf(open.last()) else emptyList()
        var opened = false
        val notes = mutableListOf<String>()
        for ((index, chapter) in tries.withIndex()) {
            val id = text(chapter, "id") ?: continue
            val label = text(chapter, "name") ?: "chapter $id"
            val name = stepName.ifEmpty { if (index == tries.lastIndex && index >= 3) "open oldest" else "open newest" }
            if (opened && name != "open oldest") continue
            val result = js.call(method, listOf(JsonPrimitive(mangaId), JsonPrimitive(id)))
            when (result) {
                is CallResult.Value -> {
                    val issues = if (video) ShapeCheck.videos(result.value) else ShapeCheck.chapterDetails(result.value, prose)
                    val count = (result.value as? JsonArray)?.size ?: ((result.value as? JsonObject)?.get("pages") as? JsonArray)?.size ?: 0
                    val what = if (video) "$count videos" else if (prose) "text" else "$count pages"
                    record(name, issues, result.millis, "$label, $what")
                    if (name != "open oldest") opened = issues.none { it.severity == Severity.Fail }
                }
                is CallResult.Failure -> notes += "$label: ${result.message}"
                is CallResult.Missing -> return add(name, Outcome.Fail, "$method is missing")
            }
        }
        if (!opened && notes.isNotEmpty()) add(stepName.ifEmpty { "open newest" }, Outcome.Fail, "none of ${notes.size} newest opened. ${notes.first()}")
        if (stepName.isEmpty() && list.size > open.size) add("locked", Outcome.Warn, "${list.size - open.size} locked or paid chapters skipped")
    }

    private fun network() {
        val all = synchronizedSeen()
        if (all.isEmpty()) return
        val blocked = all.filter { it.kind == ExchangeKind.Blocked }.mapNotNull { it.note }.distinct()
        // A bot check the browser got past is a note, one it did not is a failure.
        val viaBrowser = all.filter { it.kind == ExchangeKind.Browser }
        val passedHosts = viaBrowser.filter { (it.status ?: 0) in 200..399 }.map { it.request.url.substringAfter("://").substringBefore('/') }.toSet()
        val checks = all.mapNotNull { exchange -> BotCheck.kindOf(exchange)?.let { it to exchange.request.url.substringAfter("://").substringBefore('/') } }.distinct()
        val bots = checks.filter { it.second !in passedHosts }.map { "${it.first} at ${it.second}" }
        val passed = checks.filter { it.second in passedHosts }.map { it.second }.distinct()
        val throttled = all.count { it.status == 429 }
        val failed = all.count { it.kind == ExchangeKind.Failed }
        val detail = buildList {
            add("${all.count { it.kind == ExchangeKind.Network }} requests")
            if (blocked.isNotEmpty()) add("blocked: ${blocked.joinToString()}")
            if (viaBrowser.isNotEmpty()) add("${viaBrowser.size} through the browser")
            if (passed.isNotEmpty()) add("browser got past the bot check at ${passed.joinToString()}")
            if (bots.isNotEmpty()) add("bot check: ${bots.joinToString()}")
            if (throttled > 0) add("$throttled answered 429, add a rateLimit")
            if (failed > 0) add("$failed failed")
            if (entry.hosts == null) add("no hosts list")
        }.joinToString(", ")
        val outcome = when {
            blocked.isNotEmpty() || bots.isNotEmpty() -> Outcome.Fail
            throttled > 0 || failed > 0 || entry.hosts == null -> Outcome.Warn
            else -> Outcome.Pass
        }
        add("network", outcome, detail)
    }

    internal suspend fun call(js: SourceRuntime, name: String, method: String, args: List<JsonElement>, shape: (JsonElement) -> List<Issue>): JsonElement? {
        if (depth == CheckDepth.Full && steps.size > 2) delay(StepGapMillis)
        return when (val result = js.call(method, args)) {
            is CallResult.Value -> result.value.also { record(name, shape(it), result.millis, describe(it)) }
            is CallResult.Failure -> null.also { add(name, Outcome.Fail, result.message, result.millis) }
            is CallResult.Missing -> null.also { add(name, Outcome.Fail, "$method is missing") }
        }
    }

    internal fun record(name: String, issues: List<Issue>, millis: Long, detail: String) {
        val outcome = when {
            issues.any { it.severity == Severity.Fail } -> Outcome.Fail
            issues.any { it.severity == Severity.Warn } -> Outcome.Warn
            else -> Outcome.Pass
        }
        val worst = issues.firstOrNull { it.severity == Severity.Fail } ?: issues.firstOrNull { it.severity == Severity.Warn }
        val shown = worst?.let { "${it.path.ifEmpty { "result" }} ${it.message}" } ?: detail
        add(name, outcome, shown, millis, issues.map(IssueLine::of))
    }

    internal fun add(name: String, outcome: Outcome, detail: String, millis: Long = 0, issues: List<IssueLine> = emptyList()) {
        val step = CheckStep(name, outcome, detail, millis, issues)
        steps += step
        onStep(step)
    }

    internal fun change(name: String, outcome: Outcome, detail: String) {
        val at = steps.indexOfLast { it.name == name }
        if (at < 0) return add(name, outcome, detail)
        val old = steps[at]
        if (old.outcome.ordinal <= outcome.ordinal) return
        steps[at] = old.copy(outcome = outcome, detail = detail)
        onStep(steps[at])
    }

    private fun synchronizedSeen(): List<Exchange> = seen.load()

    internal fun describe(value: JsonElement): String = when {
        value is JsonArray -> "${value.size} items"
        value is JsonObject && value["results"] is JsonArray -> "${(value["results"] as JsonArray).size} titles"
        value is JsonObject && value["mangaInfo"] is JsonObject -> text(value["mangaInfo"] as JsonObject, "title") ?: "details"
        else -> "done"
    }

    internal fun request(title: String? = null, feed: String = "recent", tag: JsonObject? = null, medium: String? = null): JsonObject =
        buildJsonObject {
            if (title != null) put("title", title)
            put("feed", if (title != null) "recent" else feed)
            if (tag != null) put("includedTags", buildJsonArray { add(tag) })
            if (medium != null) put("medium", medium)
        }

    internal fun results(value: JsonElement?): List<JsonObject> =
        ((value as? JsonObject)?.get("results") as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }

    internal fun text(o: JsonObject?, key: String): String? = (o?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    public companion object {
        private const val MaxFeeds = 12
        private const val StepGapMillis = 400L
        public val Required: List<String> = listOf("getSearchResults", "getMangaDetails", "getChapters", "getChapterDetails")
        private val gated = Regex("\\b(locked|paid|premium|join to read|early access|coins?)\\b", RegexOption.IGNORE_CASE)
        private val cjk = Regex("[\\u3040-\\u30ff\\u3400-\\u9fff\\uac00-\\ud7af]")

        // A short word from a title that a search should find again.
        public fun pickQuery(title: String): String {
            val words = title.split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 3 }
            val first = words.firstOrNull() ?: title.trim()
            return if (cjk.containsMatchIn(first)) first.take(4) else first
        }
    }
}
