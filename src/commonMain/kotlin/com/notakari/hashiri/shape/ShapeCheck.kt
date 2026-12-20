package com.notakari.hashiri.shape

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull

// Checks what a source returned against the fields the apps read, so a wrong type shows here and not as a blank screen.
public object ShapeCheck {
    private val statuses = setOf("ONGOING", "COMPLETED", "HIATUS", "CANCELLED", "UNKNOWN")
    private val textFields = listOf("title", "image", "author", "status", "desc", "summary", "referer", "volumesId", "medium")
    private val numberFields = listOf("ageRating", "rating", "chapters")

    public fun searchResults(value: JsonElement): List<Issue> = IssueList().apply {
        val root = value as? JsonObject ?: return@apply fail("", "must be an object like { results, metadata }")
        val results = root["results"] as? JsonArray ?: return@apply fail("results", "must be a list of titles")
        val metadata = root["metadata"]
        if (metadata != null && metadata !is JsonNull && metadata !is JsonObject) {
            fail("metadata", "must be an object or nothing, a number or text makes the whole page unreadable")
        }
        results.forEachIndexed { i, item -> title(this, "results[$i]", item) }
    }.items

    public fun details(value: JsonElement): List<Issue> = IssueList().apply {
        val info = (value as? JsonObject)?.get("mangaInfo") as? JsonObject
            ?: return@apply fail("mangaInfo", "must be an object, the app reads details only from { mangaInfo }")
        title(this, "mangaInfo", info, needsId = false)
        val desc = info["desc"] ?: info["summary"]
        if (desc == null || desc is JsonNull) warn("mangaInfo.desc", "is missing, so the description stays empty")
        if (info["description"] != null && info["desc"] == null) warn("mangaInfo.description", "is not read, use desc")
        val status = (info["status"] as? JsonPrimitive)?.contentOrNull
        if (status != null && status !in statuses) warn("mangaInfo.status", "\"$status\" is not one of ${statuses.joinToString()}, so it shows as Unknown")
    }.items

    public fun chapters(value: JsonElement): List<Issue> = IssueList().apply {
        val list = value as? JsonArray ?: return@apply fail("", "must be a list of chapters")
        if (list.isEmpty()) warn("", "the list is empty")
        val seen = HashSet<String>()
        list.forEachIndexed { i, item ->
            val at = "[$i]"
            val chapter = item as? JsonObject ?: return@forEachIndexed fail(at, "must be an object")
            val id = text(chapter["id"])
            when {
                id == null && chapter["chapterId"] != null -> fail("$at.id", "is missing, the app reads id and not chapterId")
                id == null -> fail("$at.id", "is missing or not text")
                !seen.add(id) -> fail("$at.id", "\"$id\" is used twice")
            }
            if (chapter["title"] != null && chapter["name"] == null) warn("$at.name", "is missing, the app reads name and not title")
            listOf("name", "group", "volume").forEach { field -> mustBeText(this, chapter, field, "$at.$field") }
            listOf("number", "time").forEach { field -> mustBeNumber(this, chapter, field, "$at.$field") }
            val time = (chapter["time"] as? JsonPrimitive)?.doubleOrNull
            if (time != null && time in 1.0..99_999_999_999.0) warn("$at.time", "looks like seconds, the app wants milliseconds")
        }
    }.items

    public fun chapterDetails(value: JsonElement, prose: Boolean): List<Issue> = IssueList().apply {
        val root = value as? JsonObject ?: return@apply fail("", "must be an object like { id, mangaId, pages }")
        val pages = root["pages"] as? JsonArray ?: return@apply fail("pages", "must be a list")
        val text = root["text"]
        if (prose) {
            if (text !is JsonPrimitive || !text.isString) fail("text", "must be one string for a prose chapter")
            else if (text.content.isBlank()) warn("text", "is empty")
        } else if (pages.isEmpty() && root["book"] == null) {
            fail("pages", "is empty, so the reader has nothing to show")
        }
        pages.forEachIndexed { i, page ->
            val address = text(page) ?: text((page as? JsonObject)?.get("url"))
            if (address == null) fail("pages[$i]", "must be an address")
            else if (!absolute(address) && !address.startsWith("data:")) fail("pages[$i]", "\"$address\" must be a full address")
        }
        mustBeText(this, root, "referer", "referer")
    }.items

    public fun feeds(value: JsonElement, promised: Boolean): List<Issue> = IssueList().apply {
        if (promised) fail("", "getSourceFeeds must return right away, not a promise: no async and no network")
        val list = value as? JsonArray ?: return@apply fail("", "must be a list of { id, name }")
        list.forEachIndexed { i, feed ->
            val o = feed as? JsonObject
            if (text(o?.get("id")) == null) fail("[$i].id", "is missing")
            if (text(o?.get("name")) == null) fail("[$i].name", "is missing")
        }
    }.items

    public fun tags(value: JsonElement): List<Issue> = IssueList().apply {
        val list = value as? JsonArray ?: return@apply fail("", "must be a list")
        if (list.isEmpty()) warn("", "the list is empty, so leave genres out of versioning.json")
        list.forEachIndexed { i, tag ->
            val o = tag as? JsonObject ?: return@forEachIndexed fail("[$i]", "must be an object")
            val inner = o["tags"] as? JsonArray
            if (inner != null) {
                inner.forEachIndexed { j, t -> if (text((t as? JsonObject)?.get("id")) == null) fail("[$i].tags[$j].id", "is missing") }
            } else {
                if (text(o["id"]) == null) fail("[$i].id", "is missing")
                if (text(o["label"]) == null) warn("[$i].label", "is missing")
            }
        }
    }.items

    public fun videos(value: JsonElement): List<Issue> = IssueList().apply {
        val list = value as? JsonArray ?: return@apply fail("", "must be a list of videos, not an object")
        if (list.isEmpty()) fail("", "is empty, throw an Error with a reason instead")
        list.forEachIndexed { i, video ->
            val url = text((video as? JsonObject)?.get("url"))
            if (url == null || !absolute(url)) fail("[$i].url", "must be a full address, or the entry is dropped")
        }
    }.items

    private fun title(list: IssueList, at: String, item: JsonElement, needsId: Boolean = true) {
        val o = item as? JsonObject ?: return list.fail(at, "must be an object")
        if (needsId) {
            if (o["mangaId"] == null && o["id"] != null) list.fail("$at.mangaId", "is missing, the app reads mangaId and not id")
            else if (text(o["mangaId"]) == null) list.fail("$at.mangaId", "is missing or not text")
            if (text(o["title"]).isNullOrBlank()) list.warn("$at.title", "is empty")
        }
        if (o["coverURL"] != null && o["image"] == null) list.warn("$at.image", "is missing, the app reads image and not coverURL")
        val image = text(o["image"])
        if (needsId && image == null && o["coverURL"] == null) list.warn("$at.image", "is missing, so the cover is blank")
        if (image != null && !absolute(image)) list.fail("$at.image", "\"$image\" must be a full address")
        textFields.forEach { mustBeText(list, o, it, "$at.$it") }
        numberFields.forEach { mustBeNumber(list, o, it, "$at.$it") }
        val tags = o["tags"]
        if (tags != null && tags !is JsonNull && tags !is JsonArray) list.fail("$at.tags", "must be a list")
        if (o["contentRating"] != null) list.warn("$at.contentRating", "is ignored on a title, use ageRating as a number")
    }

    private fun mustBeText(list: IssueList, o: JsonObject, field: String, at: String) {
        val v = o[field] ?: return
        if (v is JsonNull) return
        if (v !is JsonPrimitive || !v.isString) list.fail(at, "must be text, the app drops it otherwise")
    }

    private fun mustBeNumber(list: IssueList, o: JsonObject, field: String, at: String) {
        val v = o[field] ?: return
        if (v is JsonNull) return
        if (v !is JsonPrimitive || v.isString || v.doubleOrNull == null) list.fail(at, "must be a number, the app drops it otherwise")
    }

    private fun text(v: JsonElement?): String? = (v as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun absolute(url: String): Boolean = url.startsWith("https://") || url.startsWith("http://")
}
