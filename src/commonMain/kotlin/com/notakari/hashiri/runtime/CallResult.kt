package com.notakari.hashiri.runtime

import kotlinx.serialization.json.JsonElement

// How one call to a source method ended.
public sealed interface CallResult {
    public val method: String

    // The method returned; promised says whether it returned a promise, which getSourceFeeds must not.
    public data class Value(
        override val method: String,
        val value: JsonElement,
        val promised: Boolean,
        val undefined: Boolean,
        val millis: Long,
    ) : CallResult

    // The method threw, rejected or ran out of time.
    public data class Failure(
        override val method: String,
        val message: String,
        val stack: String?,
        val millis: Long,
        val timedOut: Boolean = false,
    ) : CallResult

    // The source has no method of that name.
    public data class Missing(override val method: String) : CallResult
}
