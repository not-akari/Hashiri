package com.notakari.hashiri.net

// A request as a source asks for it, before the engine applies its rules.
public data class HttpRequest(
    val url: String,
    val method: String = "GET",
    val headers: Map<String, String> = emptyMap(),
    val body: String? = null,
)

// One answer from the network, with header names in lower case.
public class RawResponse(
    public val status: Int,
    public val headers: Map<String, String>,
    public val body: ByteArray,
)

// The answer handed back to a source, with the body already read as text.
public data class HttpResponse(
    val status: Int,
    val headers: Map<String, String>,
    val data: String,
    val url: String,
)

// The pace a request manager asked for, the stricter of the two wins.
public data class RateLimit(val perSecond: Double? = null, val perMinute: Double? = null) {
    public val gapMillis: Long
        get() {
            val bySecond = perSecond?.takeIf { it > 0 }?.let { 1000.0 / it } ?: 0.0
            val byMinute = perMinute?.takeIf { it > 0 }?.let { 60_000.0 / it } ?: 0.0
            return maxOf(bySecond, byMinute).toLong()
        }
}

// Sends one request and returns one answer, never following a redirect itself.
public fun interface Transport {
    public suspend fun send(request: HttpRequest): RawResponse
}

// A request that the engine refused to send or that the network could not finish.
public class SourceNetworkException(message: String) : Exception(message)
