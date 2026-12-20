package com.notakari.hashiri.net

// The hosts list of a source: a plain name, or a star name that matches only below it.
public class HostRules(entries: List<String>?) {
    private val names = entries?.map { it.trim().lowercase() }?.filter { it.isNotEmpty() }

    public val limited: Boolean get() = names != null

    public fun allows(url: String): Boolean {
        val list = names ?: return true
        val host = hostOf(url) ?: return false
        return list.any { rule ->
            if (rule.startsWith("*.")) host.endsWith(rule.substring(1)) else host == rule
        }
    }

    public companion object {
        public fun hostOf(url: String): String? {
            val rest = url.substringAfter("://", "").ifEmpty { return null }
            val authority = rest.substringBefore('/').substringBefore('?').substringBefore('#')
            val host = authority.substringAfterLast('@').let {
                if (it.startsWith("[")) it.substringBefore(']') + "]" else it.substringBefore(':')
            }
            return host.lowercase().ifEmpty { null }
        }
    }
}
