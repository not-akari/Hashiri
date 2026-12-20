package com.notakari.hashiri.browser

import com.notakari.hashiri.runtime.PageJob
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Duration.Companion.milliseconds

// How executeInWebView runs: the page helpers the format gives every script, and how the answer comes back.
public object PageScripts {
    // __fetchJSON asks the site from inside the page with its cookies. __watchFetch collects request addresses that hold a piece of text.
    private val helpers = """
        |window.__fetchJSON = window.__fetchJSON || function (url, init) {
        |  init = init || {};
        |  if (!init.credentials) init.credentials = "include";
        |  return fetch(url, init).then(function (response) {
        |    if (!response.ok) throw new Error("HTTP " + response.status);
        |    return response.json();
        |  });
        |};
        |window.__watchFetch = window.__watchFetch || function (part, settleMs, timeoutMs) {
        |  return new Promise(function (resolve, reject) {
        |    var seen = [];
        |    var quiet = null;
        |    function note(url) {
        |      url = String(url || "");
        |      if (!url || url.indexOf(part) < 0) return;
        |      try { url = new URL(url, location.href).href; } catch (e) {}
        |      if (seen.indexOf(url) < 0) seen.push(url);
        |      clearTimeout(quiet);
        |      quiet = setTimeout(function () { resolve(seen.slice()); }, settleMs || 1000);
        |    }
        |    try { performance.getEntriesByType("resource").forEach(function (entry) { note(entry.name); }); } catch (e) {}
        |    try { new PerformanceObserver(function (list) { list.getEntries().forEach(function (entry) { note(entry.name); }); }).observe({ entryTypes: ["resource"] }); } catch (e) {}
        |    var realFetch = window.fetch;
        |    window.fetch = function (input) { note(typeof input === "string" ? input : input && input.url); return realFetch.apply(this, arguments); };
        |    var realOpen = XMLHttpRequest.prototype.open;
        |    XMLHttpRequest.prototype.open = function (method, url) { note(url); return realOpen.apply(this, arguments); };
        |    setTimeout(function () { if (!seen.length) reject(new Error("no request with " + part + " was seen")); }, timeoutMs || 15000);
        |  });
        |};
        |
    """.trimMargin()

    // Each finished text XMLHttpRequest is also passed through fetch, so a script that wraps fetch sees it too.
    private val mirror = """
        |if (!window.__hashiriMirror) {
        |  window.__hashiriMirror = true;
        |  var mirrorMark = "__hashiriXhr";
        |  var networkFetch = window.fetch;
        |  window.fetch = function (input, init) {
        |    if (init && init[mirrorMark]) return Promise.resolve(init[mirrorMark]());
        |    return networkFetch.apply(this, arguments);
        |  };
        |  var xhrOpen = XMLHttpRequest.prototype.open;
        |  var xhrSend = XMLHttpRequest.prototype.send;
        |  XMLHttpRequest.prototype.open = function (method, url) { this.__hashiriUrl = url; this.__hashiriMethod = method; return xhrOpen.apply(this, arguments); };
        |  XMLHttpRequest.prototype.send = function () {
        |    var xhr = this;
        |    xhr.addEventListener("loadend", function () {
        |      var type = xhr.responseType;
        |      if (type !== "" && type !== "text" && type !== "json") return;
        |      try {
        |        var init = { method: xhr.__hashiriMethod || "GET" };
        |        init[mirrorMark] = function () {
        |          var body = type === "" || type === "text" ? xhr.responseText : type === "json" ? JSON.stringify(xhr.response) : "";
        |          var status = xhr.status >= 200 && xhr.status <= 599 && [204, 205, 304].indexOf(xhr.status) < 0 ? xhr.status : 200;
        |          return new Response(body, { status: status });
        |        };
        |        window.fetch(new URL(xhr.__hashiriUrl, location.href).href, init);
        |      } catch (e) {}
        |    });
        |    return xhrSend.apply(this, arguments);
        |  };
        |}
        |
    """.trimMargin()

    // The render request for one executeInWebView call.
    public fun request(job: PageJob): RenderRequest {
        val markup = job.html?.takeIf { it.isNotEmpty() }
        val address = (if (markup != null) job.baseUrl ?: job.url else job.url ?: job.baseUrl)
            ?: throw IllegalArgumentException(if (markup != null) "executeInWebView needs a baseUrl with html" else "executeInWebView needs a url or a baseUrl")
        val script = helpers + "\n" + job.script
        val atParsed = "(function () { var run = function () { (0, eval)(" + quoteForScript(mirror + "\n" + script) + "); };" +
            " if (document.readyState === \"loading\") document.addEventListener(\"DOMContentLoaded\", run, { once: true }); else run(); })();"
        return RenderRequest(
            url = address,
            early = if (job.beforePageScripts) script else atParsed,
            html = markup,
            timeout = job.timeoutMillis.milliseconds.coerceAtMost(MaxRenderTimeout),
        )
    }

    // The value a script reported, read as JSON when it is JSON. An ERROR: answer becomes a failure.
    public fun answer(result: RenderResult): Result<JsonElement> {
        val text = result.result ?: return Result.success(JsonNull)
        if (text.startsWith("ERROR: ")) return Result.failure(IllegalStateException(text.removePrefix("ERROR: ")))
        return Result.success(runCatching { Json.parseToJsonElement(text) }.getOrElse { JsonPrimitive(text) })
    }
}
