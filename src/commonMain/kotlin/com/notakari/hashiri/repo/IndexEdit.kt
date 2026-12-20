package com.notakari.hashiri.repo

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Changes to versioning.json that leave the rest of its text exactly as it was.
public object IndexEdit {
    // The text without the source of this id, or null when no source has it.
    public fun remove(text: String, id: String): String? {
        val list = text.indexOf('[', text.indexOf("\"sources\"").takeIf { it >= 0 } ?: return null)
        if (list < 0) return null
        val objects = objectsIn(text, list)
        val at = objects.indexOfFirst { (start, end) -> idOf(text.substring(start, end + 1)) == id }
        if (at < 0) return null
        val (start, end) = objects[at]
        return when {
            at > 0 -> text.removeRange(objects[at - 1].second + 1, end + 1)
            objects.size > 1 -> text.removeRange(start, objects[1].first)
            else -> text.removeRange(start, end + 1)
        }
    }

    // The entry of this id as a JSON object, with every key it has, in its order.
    public fun read(text: String, id: String): JsonObject? {
        val (start, end) = find(text, id) ?: return null
        return Json.parseToJsonElement(text.substring(start, end + 1)) as? JsonObject
    }

    // The line the entry of this id starts on, counted from 1.
    public fun lineOf(text: String, id: String): Int? {
        val (start, _) = find(text, id) ?: return null
        return text.substring(0, start).count { it == '\n' } + 1
    }

    // The text with the entry of this id written again from a new object, in the indent of the file.
    public fun replace(text: String, id: String, entry: JsonObject): String? {
        val (start, end) = find(text, id) ?: return null
        return text.substring(0, start) + write(entry, indentAt(text, start)) + text.substring(end + 1)
    }

    // The text with one more entry at the end of the sources list.
    public fun append(text: String, entry: JsonObject): String? {
        val list = sourcesList(text) ?: return null
        val objects = objectsIn(text, list)
        val last = objects.lastOrNull()
        if (last == null) {
            val close = text.indexOf(']', list)
            val inner = indentAt(text, list) + "  "
            return text.substring(0, list + 1) + "\n" + inner + write(entry, inner) + "\n" + indentAt(text, list) + text.substring(close)
        }
        val indent = indentAt(text, last.first)
        return text.substring(0, last.second + 1) + ",\n" + indent + write(entry, indent) + text.substring(last.second + 1)
    }

    private fun find(text: String, id: String): Pair<Int, Int>? {
        val list = sourcesList(text) ?: return null
        return objectsIn(text, list).firstOrNull { (start, end) -> idOf(text.substring(start, end + 1)) == id }
    }

    private fun sourcesList(text: String): Int? {
        val key = text.indexOf("\"sources\"").takeIf { it >= 0 } ?: return null
        return text.indexOf('[', key).takeIf { it >= 0 }
    }

    // The spaces before the first character of the line this place is on.
    private fun indentAt(text: String, at: Int): String {
        var start = at
        while (start > 0 && text[start - 1] != '\n') start--
        return text.substring(start, at).takeWhile { it == ' ' || it == '\t' }
    }

    private fun write(entry: JsonObject, indent: String): String =
        pretty.encodeToString(JsonObject.serializer(), entry).lines().mapIndexed { i, line -> if (i == 0) line else indent + line }.joinToString("\n")

    private val pretty = Json { prettyPrint = true; prettyPrintIndent = "  " }

    // The start and end of every object directly inside the list that opens at this place.
    private fun objectsIn(text: String, open: Int): List<Pair<Int, Int>> {
        val found = mutableListOf<Pair<Int, Int>>()
        var depth = 0
        var start = -1
        var quoted = false
        var i = open
        while (i < text.length) {
            val c = text[i]
            if (quoted) {
                if (c == '\\') i++ else if (c == '"') quoted = false
            } else when (c) {
                '"' -> quoted = true
                '[', '{' -> {
                    if (depth == 1 && c == '{') start = i
                    depth++
                }
                ']', '}' -> {
                    depth--
                    if (depth == 1 && c == '}') found += start to i
                    if (depth == 0) return found
                }
            }
            i++
        }
        return found
    }

    private fun idOf(objectText: String): String? = runCatching {
        ((Json.parseToJsonElement(objectText) as JsonObject)["id"] as? JsonPrimitive)?.content
    }.getOrNull()
}
