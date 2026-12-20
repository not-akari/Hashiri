package com.notakari.hashiri.net

// How one request ended, for anyone watching the traffic of a source.
public enum class ExchangeKind { Network, Cache, Blocked, Failed, Browser }

// One request and what came of it, kept for a network log.
public data class Exchange(
    val id: Long,
    val sourceId: String,
    val request: HttpRequest,
    val kind: ExchangeKind,
    val status: Int? = null,
    val responseHeaders: Map<String, String> = emptyMap(),
    val responseBody: String? = null,
    val responseBytes: Int = 0,
    val startedAt: Long,
    val millis: Long,
    val attempt: Int = 1,
    val redirectedTo: String? = null,
    val note: String? = null,
)

// Gets every exchange as it happens.
public fun interface ExchangeListener {
    public fun onExchange(exchange: Exchange)
}
