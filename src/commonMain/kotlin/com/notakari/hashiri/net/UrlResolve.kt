package com.notakari.hashiri.net

// Turns the address in a Location header into a full address, read against the page it came from.
public fun resolveUrl(base: String, location: String): String {
    val target = location.trim()
    if (Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:").containsMatchIn(target)) return target
    val scheme = base.substringBefore("://")
    val rest = base.substringAfter("://")
    val authority = rest.substringBefore('/').substringBefore('?').substringBefore('#')
    val origin = "$scheme://$authority"
    if (target.startsWith("//")) return "$scheme:$target"
    if (target.startsWith("/")) return origin + target
    val path = rest.removePrefix(authority).substringBefore('?').substringBefore('#')
    if (target.startsWith("?")) return origin + path.ifEmpty { "/" } + target
    val folder = path.substringBeforeLast('/', "")
    return "$origin$folder/$target"
}
