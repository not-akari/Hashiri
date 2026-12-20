package com.notakari.hashiri.runtime

import com.notakari.hashiri.browser.PageScripts
import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.binding.asyncFunction
import com.dokar.quickjs.binding.function
import com.notakari.hashiri.net.HostRules
import com.notakari.hashiri.net.HttpRequest
import com.notakari.hashiri.net.Pacer
import com.notakari.hashiri.net.RateLimit
import com.notakari.hashiri.net.SourceHttp
import com.notakari.hashiri.nowMillis
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64

// One source loaded into its own QuickJS, ready to have its methods called.
public class SourceRuntime private constructor(
    public val sourceId: String,
    private val quickJs: QuickJs,
    private val options: EngineOptions,
    public val methods: List<String>,
) : AutoCloseable {
    private val calls = Mutex()

    public val closed: Boolean get() = quickJs.isClosed

    // Calls one method of the source with JSON arguments and reports what came back.
    public suspend fun call(method: String, args: List<JsonElement> = emptyList(), timeoutMillis: Long = options.callTimeoutMillis): CallResult {
        val started = nowMillis()
        val code = "await __hs_call(${quote(method)}, ${quote(JsonArray(args).toString())})"
        return calls.withLock {
            try {
                val text = withTimeout(timeoutMillis) { quickJs.evaluate<String>(code, "call.js") }
                readCall(method, text, nowMillis() - started)
            } catch (timeout: TimeoutCancellationException) {
                CallResult.Failure(method, "$method gave no answer in ${timeoutMillis / 1000} s", null, nowMillis() - started, timedOut = true)
            } catch (error: QuickJsException) {
                CallResult.Failure(method, error.message ?: "the call failed", error.stack, nowMillis() - started)
            }
        }
    }

    // Runs a line of JS inside the source, for a console; let and const become globals so they last.
    public suspend fun evaluate(line: String, timeoutMillis: Long = options.callTimeoutMillis): EvalResult {
        val body = line.trim().replace(Regex("^(const|let|var)\\s+([A-Za-z_$][\\w$]*)\\s*="), "globalThis.$2 =")
        val wrapped = if ("await" in body) "(async () => { return ($body\n) })()" else body
        val code = "await __hs_eval(${quote(wrapped)})"
        return calls.withLock {
            try {
                val text = withTimeout(timeoutMillis) { quickJs.evaluate<String>(code, "console.js") }
                val json = Json.parseToJsonElement(text).jsonObject
                json["error"]?.let { EvalResult(false, it.jsonPrimitive.content, json["stack"]?.jsonPrimitive?.contentOrNull) }
                    ?: EvalResult(true, json["shown"]?.jsonPrimitive?.contentOrNull ?: "undefined", null)
            } catch (timeout: TimeoutCancellationException) {
                EvalResult(false, "no answer in ${timeoutMillis / 1000} s", null)
            } catch (error: QuickJsException) {
                EvalResult(false, error.message ?: "the line failed", error.stack)
            }
        }
    }

    override fun close() {
        if (!quickJs.isClosed) quickJs.close()
    }

    private fun readCall(method: String, text: String, millis: Long): CallResult {
        val json = Json.parseToJsonElement(text).jsonObject
        if (json["missing"] != null) return CallResult.Missing(method)
        json["error"]?.let {
            return CallResult.Failure(method, it.jsonPrimitive.content, json["stack"]?.jsonPrimitive?.contentOrNull, millis)
        }
        return CallResult.Value(
            method = method,
            value = json["value"] ?: JsonPrimitive(null as String?),
            promised = json["promised"]?.jsonPrimitive?.boolean ?: false,
            undefined = json["undef"]?.jsonPrimitive?.boolean ?: false,
            millis = millis,
        )
    }

    public companion object {
        // Loads a source file and finds its Source class, or fails with the reason.
        public suspend fun load(sourceId: String, code: String, hosts: List<String>?, options: EngineOptions, fileName: String = "index.js"): SourceRuntime {
            val files = EngineFiles.get()
            val quickJs = QuickJs.create(Dispatchers.Default)
            try {
                quickJs.memoryLimit = options.memoryLimitBytes
                quickJs.evaluationTimeoutMillis = options.callTimeoutMillis
                bind(quickJs, sourceId, hosts, options)
                quickJs.evaluate<Any?>("globalThis.Buffer = { isBuffer: function () { return false; } };", "before.js")
                quickJs.evaluate<Any?>(files.prelude)
                // Cheerio decodes its tables with atob while it loads, so it gets one even when sources do not.
                if (!options.giveAtob) quickJs.evaluate<Any?>("globalThis.atob = globalThis.__hs_atob;", "atob.js")
                quickJs.evaluate<Any?>(files.cheerio)
                quickJs.evaluate<Any?>(files.cryptoJs)
                quickJs.evaluate<Any?>("delete globalThis.Buffer; if (!__hs_gives_atob()) delete globalThis.atob;", "after.js")
                val wrapped = "globalThis.__hs_module = { exports: {} }; (function (module, exports) {$code\n})(globalThis.__hs_module, globalThis.__hs_module.exports);"
                quickJs.evaluate<Any?>(wrapped, fileName)
                val names = quickJs.evaluate<String>("__hs_install(${quote(sourceId)})", "install.js")
                val methods = Json.parseToJsonElement(names).jsonArray.map { it.jsonPrimitive.content }
                return SourceRuntime(sourceId, quickJs, options, methods)
            } catch (error: Throwable) {
                quickJs.close()
                if (error is QuickJsException) throw SourceLoadException(error.message ?: "the file did not load", error.stack)
                throw error
            }
        }

        private fun bind(quickJs: QuickJs, sourceId: String, hosts: List<String>?, options: EngineOptions) {
            val http = SourceHttp(sourceId, options.transport, HostRules(hosts), options.rules, options.listener, options.browser)
            val managers = HashMap<Int, Pacer?>()
            val host = options.host
            quickJs.function("__hs_gives_atob") { options.giveAtob }
            quickJs.function("__hs_log") { args ->
                val level = when (args.getOrNull(0) as? String) {
                    "warn" -> LogLevel.Warn
                    "error" -> LogLevel.Error
                    "info" -> LogLevel.Info
                    "debug" -> LogLevel.Debug
                    else -> LogLevel.Log
                }
                host.log(LogLine(sourceId, level, args.getOrNull(1)?.toString().orEmpty(), nowMillis()))
                null
            }
            quickJs.asyncFunction("__hs_sleep") { args ->
                delay(((args.getOrNull(0) as? Number)?.toLong() ?: 0L).coerceIn(0, 600_000))
                null
            }
            quickJs.function("__hs_manager") { args ->
                val limit = RateLimit((args.getOrNull(0) as? Number)?.toDouble(), (args.getOrNull(1) as? Number)?.toDouble())
                synchronizedId(managers, limit.gapMillis.takeIf { it > 0 }?.let { Pacer(it) })
            }
            quickJs.asyncFunction("__hs_fetch") { args ->
                val pacer = managers[(args.getOrNull(0) as? Number)?.toInt() ?: -1]
                val request = readRequest(args.getOrNull(1) as? String ?: "{}")
                val answer = http.send(request, pacer)
                buildJsonObject {
                    put("status", answer.status)
                    put("headers", JsonObject(answer.headers.mapValues { JsonPrimitive(it.value) }))
                    put("data", answer.data)
                }.toString()
            }
            quickJs.function("__hs_setting") { args -> host.setting(sourceId, args.getOrNull(0)?.toString().orEmpty()) }
            quickJs.asyncFunction("__hs_store") { args ->
                host.store(sourceId, args.getOrNull(0)?.toString().orEmpty(), args.getOrNull(1)?.toString() ?: "null")
                null
            }
            quickJs.asyncFunction("__hs_retrieve") { args -> host.retrieve(sourceId, args.getOrNull(0)?.toString().orEmpty()) }
            quickJs.function("__hs_b64_encode") { args -> Base64.encode(args.getOrNull(0)?.toString().orEmpty().encodeToByteArray()) }
            quickJs.function("__hs_b64_decode") { args ->
                val bytes = Base64.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL).decode(args.getOrNull(0)?.toString().orEmpty().trim())
                bytes.decodeToString(throwOnInvalidSequence = true)
            }
            quickJs.asyncFunction("__hs_verify") { args ->
                val url = args.getOrNull(0)?.toString().orEmpty()
                if (!HostRules(hosts).allows(url)) throw IllegalArgumentException("$url is not in the hosts list of this source")
                options.browser?.solve(url) ?: host.verifyInBrowser(sourceId, url)
                null
            }
            quickJs.asyncFunction("__hs_page") { args -> runPage(sourceId, hosts, options, args.getOrNull(0) as? String ?: "{}") }
        }

        private suspend fun runPage(sourceId: String, hosts: List<String>?, options: EngineOptions, text: String): String {
            val o = Json.parseToJsonElement(text).jsonObject
            val job = PageJob(
                url = o["url"]?.jsonPrimitive?.contentOrNull,
                html = o["html"]?.jsonPrimitive?.contentOrNull,
                baseUrl = o["baseUrl"]?.jsonPrimitive?.contentOrNull,
                script = o["script"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                timeoutMillis = o["timeoutMs"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 30_000,
                beforePageScripts = o["runBeforePageScripts"]?.jsonPrimitive?.contentOrNull == "true",
            )
            val target = job.url ?: job.baseUrl
            if (target != null && !HostRules(hosts).allows(target)) {
                return buildJsonObject { put("error", "$target is not in the hosts list of this source") }.toString()
            }
            val browser = options.browser
            val answer: Result<JsonElement> = if (browser != null) {
                runCatching { PageScripts.answer(browser.render(PageScripts.request(job))).getOrThrow() }
            } else {
                options.host.runPage(sourceId, job).map { text -> runCatching { Json.parseToJsonElement(text) }.getOrElse { JsonPrimitive(text) } }
            }
            return answer.fold(
                onSuccess = { value -> buildJsonObject { put("value", value) }.toString() },
                onFailure = { error -> buildJsonObject { put("error", error.message ?: "the page did not run") }.toString() },
            )
        }

        private fun readRequest(text: String): HttpRequest {
            val o = Json.parseToJsonElement(text).jsonObject
            return HttpRequest(
                url = o["url"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                method = o["method"]?.jsonPrimitive?.contentOrNull ?: "GET",
                headers = (o["headers"] as? JsonObject)?.mapValues { it.value.jsonPrimitive.content } ?: emptyMap(),
                body = o["body"]?.jsonPrimitive?.contentOrNull,
            )
        }

        private fun synchronizedId(managers: HashMap<Int, Pacer?>, pacer: Pacer?): Int {
            val id = managers.size + 1
            managers[id] = pacer
            return id
        }

        internal fun quote(text: String): String = JsonPrimitive(text).toString()
    }
}

// A source file that could not be loaded, with the JS stack when there is one.
public class SourceLoadException(message: String, public val stack: String?) : Exception(message)

// What a line in the console gave back.
public data class EvalResult(val ok: Boolean, val text: String, val stack: String?)
