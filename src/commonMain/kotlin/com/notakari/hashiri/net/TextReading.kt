package com.notakari.hashiri.net

// Reads text in a named charset, which only the platform knows how to do.
internal expect fun decodeCharset(bytes: ByteArray, charset: String): String?

// Reads an answer the way the format says: its charset, else UTF-8 for text and one character per byte for the rest.
internal fun readBody(bytes: ByteArray, contentType: String?): String {
    val type = contentType?.lowercase().orEmpty()
    val charset = Regex("charset=\"?([^\";\\s]+)").find(type)?.groupValues?.get(1)
    if (charset != null) decodeCharset(bytes, charset)?.let { return it }
    val textual = type.isEmpty() || type.startsWith("text/") || "json" in type || "xml" in type ||
        "javascript" in type || "x-www-form-urlencoded" in type
    return if (textual) bytes.decodeToString() else latin1(bytes)
}

internal fun latin1(bytes: ByteArray): String {
    val chars = CharArray(bytes.size) { (bytes[it].toInt() and 0xFF).toChar() }
    return chars.concatToString()
}
