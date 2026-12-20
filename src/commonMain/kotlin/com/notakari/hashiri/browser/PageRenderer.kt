package com.notakari.hashiri.browser

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

internal object PageRenderer {
    private val PollInterval = 250.milliseconds

    // Loads the page, waits out a bot check, waits for what the request asks for, then reads the page.
    suspend fun render(
        page: RenderPage,
        request: RenderRequest,
        challengeBudget: Duration = ChallengeSettleBudget,
    ): RenderResult {
        val clock = TimeSource.Monotonic.markNow()
        request.early?.let { page.runFirst(earlyWrapper(it)) }
        try {
            withTimeout(request.timeout) {
                val html = request.html
                if (html == null) loadWithRetry(page, request.url) else page.loadMarkup(html, request.url)
            }
        } catch (error: TimeoutCancellationException) {
            throw PageLoadException("The page did not finish loading, waited ${request.timeout.inWholeSeconds} seconds")
        }
        ChallengeWaiter.settle(page, challengeBudget)
        val waitPattern = request.waitForResource?.let { Regex(it) }
        var timedOut = false
        while (true) {
            val state = probe(page, request.waitFor, withResources = waitPattern != null)
            val selectorReady = request.waitFor == null || state.hasSelector
            val resourceReady = waitPattern == null || state.resources.any { waitPattern.containsMatchIn(it) }
            if (state.complete && selectorReady && resourceReady) break
            if (clock.elapsedNow() >= request.timeout) {
                timedOut = true
                break
            }
            delay(PollInterval)
        }
        if (!timedOut) delay(request.settle)
        return read(page, request, timedOut)
    }

    private class State(val complete: Boolean, val hasSelector: Boolean, val resources: List<String>)

    // The page's list of what it loaded can run to hundreds of addresses on a site full of ads, so it is only read when the request waits for one of them.
    private suspend fun probe(page: RenderPage, selector: String?, withResources: Boolean): State {
        val lookup = if (selector == null) "true" else "!!document.querySelector(${quoteForScript(selector)})"
        val json = decodePageAnswer(
            page.eval(
                """
                (function () {
                  var found = false;
                  try { found = $lookup; } catch (e) { found = false; }
                  var payload = JSON.stringify({
                    complete: document.readyState === 'complete',
                    hasSelector: found,
                    resources: $withResources ? performance.getEntriesByType('resource').map(function (e) { return e.name; }) : []
                  });
                  return btoa(unescape(encodeURIComponent(payload)));
                })()
                """.trimIndent(),
            ),
        )
        return State(json.flag("complete"), json.flag("hasSelector"), json.strings("resources"))
    }

    private suspend fun read(page: RenderPage, request: RenderRequest, timedOut: Boolean): RenderResult {
        // An early script is already running since the page started, so only its answer is waited for.
        val scriptResult = if (request.early !=
            null
        ) {
            awaitScript(page, request.timeout)
        } else {
            request.script?.let { runUserScript(page, it, request.timeout) }
        }
        val json = decodePageAnswer(
            page.eval(
                """
                (function () {
                  var payload = JSON.stringify({
                    html: document.documentElement.outerHTML,
                    url: location.href,
                    resources: performance.getEntriesByType('resource').map(function (e) { return e.name; })
                  });
                  return btoa(unescape(encodeURIComponent(payload)));
                })()
                """.trimIndent(),
            ),
        )
        val capture = request.capture?.let { Regex(it) }
        val seen = mutableSetOf<String>()
        return RenderResult(
            html = json.text("html").orEmpty(),
            url = json.text("url") ?: request.url,
            resources = if (capture ==
                null
            ) {
                emptyList()
            } else {
                json.strings("resources").filter { capture.containsMatchIn(it) && seen.add(it) }
            },
            result = scriptResult,
            timedOut = timedOut,
        )
    }

    // Runs the request's own script in the page and waits for its answer, or for an error.
    private suspend fun runUserScript(page: RenderPage, script: String, limit: Duration): String? {
        page.eval(
            """
            (function () {
              window.__hashiriDone = false;
              window.__hashiriResult = null;
              window.__hashiriError = null;
              try {
                var val = (0, eval)(${quoteForScript(script)});
                if (val && typeof val.then === 'function') {
                  val.then(function (res) {
                    window.__hashiriResult = res === undefined || res === null ? null : String(res);
                    window.__hashiriDone = true;
                  }).catch(function (err) {
                    window.__hashiriError = 'ERROR: ' + (err && err.message ? err.message : String(err));
                    window.__hashiriDone = true;
                  });
                } else {
                  window.__hashiriResult = val === undefined || val === null ? null : String(val);
                  window.__hashiriDone = true;
                }
              } catch (e) {
                window.__hashiriError = 'ERROR: ' + (e && e.message ? e.message : String(e));
                window.__hashiriDone = true;
              }
            })()
            """.trimIndent(),
        )
        return awaitScript(page, limit)
    }

    // The early script with the two calls it answers through. It runs once in every new document of the page.
    private fun earlyWrapper(script: String): String =
        """
        (function () {
          if (window.top !== window || window.__hashiriEarly) return;
          window.__hashiriEarly = true;
          window.__hashiriDone = false;
          window.__hashiriResult = null;
          window.__hashiriError = null;
          window.__reportResult = function (value) {
            if (window.__hashiriDone) return;
            window.__hashiriResult = JSON.stringify(value === undefined ? null : value);
            window.__hashiriDone = true;
          };
          window.__reportError = function (message) {
            if (window.__hashiriDone) return;
            window.__hashiriError = 'ERROR: ' + String(message);
            window.__hashiriDone = true;
          };
          try {
            (0, eval)(${quoteForScript(script)});
          } catch (e) {
            window.__reportError(e && e.message ? e.message : e);
          }
        })();
        """.trimIndent()

    // Waits for the script in the page to answer, or for an error. A page whose eval waits is asked once, and the page itself checks for the answer.
    private suspend fun awaitScript(page: RenderPage, limit: Duration): String? {
        if (page.waits) {
            val answer = decodePageAnswer(page.eval(waitingScript(limit)))
            if (answer.flag("done")) return answer.text("error") ?: answer.text("result")
            return "ERROR: script timed out"
        }
        val clock = TimeSource.Monotonic.markNow()
        while (true) {
            val poll = decodePageAnswer(
                page.eval(
                    """
                    (function () {
                      var payload = JSON.stringify({
                        done: window.__hashiriDone === true,
                        result: window.__hashiriResult,
                        error: window.__hashiriError
                      });
                      return btoa(unescape(encodeURIComponent(payload)));
                    })()
                    """.trimIndent(),
                ),
            )
            if (poll.flag("done")) return poll.text("error") ?: poll.text("result")
            if (clock.elapsedNow() >= limit) return "ERROR: script timed out"
            delay(100.milliseconds)
        }
    }

    // A promise of the answer of the script, packed as the poll packs it. It settles the moment the script marks itself done, since timers run slow in a page nobody sees, and the timer only ends a wait that ran out of time.
    private fun waitingScript(limit: Duration): String =
        """
        new Promise(function (resolve) {
          var settled = false;
          var settle = function () {
            if (settled) return;
            settled = true;
            var payload = JSON.stringify({
              done: window.__hashiriDone === true,
              result: window.__hashiriResult,
              error: window.__hashiriError
            });
            resolve(btoa(unescape(encodeURIComponent(payload))));
          };
          if (window.__hashiriDone === true) return settle();
          var done = false;
          Object.defineProperty(window, "__hashiriDone", {
            configurable: true,
            get: function () { return done; },
            set: function (value) { done = value; if (value === true) settle(); }
          });
          setTimeout(settle, ${limit.inWholeMilliseconds});
        })
        """.trimIndent()
}
