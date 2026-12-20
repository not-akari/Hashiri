package com.notakari.hashiri.browser

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

// How long the helper stays with no page open before it ends, which frees all of its memory.
private const val IdleMs = 60_000L

// The longest one answer may take, a slow page included.
private val LongestAnswer = 120.seconds

// The browser of the system (WebView2 on Windows, WebKit on Mac and Linux), run as a helper program. It starts when a page is wanted and ends when none was for a while, so the browser holds no memory the rest of the time, and none of it ever runs inside the app.
public class WebHelper(private val program: File, private val profile: File, private val proxy: () -> String? = { null }) {
    // The helper cannot run here, such as on a computer without a web view, so the app keeps its own browser.
    public class Unavailable(message: String) : Exception(message)

    private class Run(val process: Process, val writer: BufferedWriter, val proxy: String?)

    private val lock = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val waiting = ConcurrentHashMap<Long, CompletableDeferred<JsonObject>>()
    private val closed = ConcurrentHashMap<Long, CompletableDeferred<Unit>>()
    private val next = AtomicLong()
    private val pages = AtomicInteger()
    private var run: Run? = null
    private var idle: Job? = null

    // Set once the helper said it cannot work here, so it is not started again and again.
    @Volatile
    private var broken: String? = null

    public val usable: Boolean get() = broken == null && program.isFile

    // Asks the helper and returns its answer, starting it first when it is not running.
    public suspend fun ask(op: String, fields: Map<String, JsonElement> = emptyMap()): JsonObject {
        val running = running()
        val id = next.incrementAndGet()
        val answer = CompletableDeferred<JsonObject>()
        waiting[id] = answer
        try {
            val line = JsonObject(fields + mapOf("id" to JsonPrimitive(id), "op" to JsonPrimitive(op))).toString()
            withContext(Dispatchers.IO) {
                synchronized(running) {
                    running.writer.write(line)
                    running.writer.newLine()
                    running.writer.flush()
                }
            }
            val reply =
                withTimeoutOrNull(LongestAnswer) { answer.await() }
                    ?: throw PageLoadException("The browser did not answer")
            reply.text("error")?.let { throw PageLoadException(it) }
            return reply
        } finally {
            waiting.remove(id)
        }
    }

    // A page was opened or closed. With none left open the helper ends after a while.
    public fun pageOpened() {
        pages.incrementAndGet()
        idle?.cancel()
    }

    public fun pageClosed() {
        if (pages.decrementAndGet() > 0) return
        idle?.cancel()
        idle = scope.launch {
            delay(IdleMs.milliseconds)
            lock.withLock { if (pages.get() <= 0) run?.let { stop(it) }.also { run = null } }
        }
    }

    // Waits until the person closes the window of this page.
    public suspend fun awaitClosed(page: Long): Unit = closed.getOrPut(page) { CompletableDeferred() }.await()

    private suspend fun running(): Run = lock.withLock {
        broken?.let { throw Unavailable(it) }
        val proxy = proxy()
        run?.takeIf { it.process.isAlive && it.proxy == proxy }?.let { return it }
        // A new route for the network needs the engine started again with it.
        run?.let { stop(it) }
        start(proxy).also { run = it }
    }

    private suspend fun start(proxy: String?): Run = withContext(Dispatchers.IO) {
        if (!program.isFile) throw Unavailable("The browser helper is not there").also { broken = it.message }
        // A helper copied in by a build or an unpacked folder can lose the mark that lets it run.
        if (!program.canExecute()) program.setExecutable(true)
        val command = listOf(program.path, "--profile", profile.path) + listOfNotNull(proxy?.let { "--proxy" }, proxy)
        val process = ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        val hello = CompletableDeferred<JsonObject?>()
        val reader = process.inputStream.bufferedReader()
        thread(isDaemon = true, name = "browser-helper") { listen(reader, hello) }
        val said = withTimeoutOrNull(20.seconds) { hello.await() }
        if (said?.get("ready") != JsonPrimitive(true)) {
            process.destroy()
            val why = said?.text("error")
            // A missing web view is not passing, so the app's own browser is used from now on.
            if (why != null) broken = why
            BrowserLog.say("the browser helper did not start, ${why ?: "it gave no answer"}")
            throw Unavailable(why ?: "The browser helper did not start")
        }
        BrowserLog.say("the browser helper started on ${said.text("engine").orEmpty()}")
        Run(process, process.outputStream.bufferedWriter(), proxy)
    }

    private fun listen(reader: BufferedReader, hello: CompletableDeferred<JsonObject?>) {
        try {
            while (true) {
                val line = reader.readLine() ?: break
                val said = runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull() ?: continue
                val id = (said["id"] as? JsonPrimitive)?.longOrNull
                when {
                    id != null -> waiting[id]?.complete(said)

                    said.text("event") == "closed" -> (said["page"] as? JsonPrimitive)?.longOrNull?.let { page ->
                        closed.getOrPut(page) { CompletableDeferred() }.complete(Unit)
                    }

                    else -> hello.complete(said)
                }
            }
        } catch (_: Exception) {
        }
        // The helper ended, so nothing it was asked will be answered.
        hello.complete(null)
        val gone = PageLoadException("The browser helper ended")
        waiting.values.forEach { it.completeExceptionally(gone) }
        closed.values.forEach { it.complete(Unit) }
    }

    private suspend fun stop(old: Run) = withContext(Dispatchers.IO) {
        try {
            synchronized(old) {
                old.writer.write("{\"op\":\"quit\"}")
                old.writer.newLine()
                old.writer.flush()
            }
        } catch (_: Exception) {
        }
        if (!old.process.waitFor(3, TimeUnit.SECONDS)) old.process.destroy()
        BrowserLog.say("the browser helper ended, no page was open")
    }
}

// The helper for this computer, with its own browser profile in the folder given. Windows, Mac and Linux each have one.
public fun webHelperFor(program: File, profile: File, proxy: () -> String? = { null }): WebHelper? {
    if (webHelperName == null) return null
    return WebHelper(program, profile, proxy)
}

// The file name of the helper on this system, or null where there is none.
public val webHelperName: String? = System.getProperty("os.name").orEmpty().lowercase().let { os ->
    when {
        "win" in os -> "hashiri-web.exe"
        "mac" in os || "linux" in os -> "hashiri-web"
        else -> null
    }
}
