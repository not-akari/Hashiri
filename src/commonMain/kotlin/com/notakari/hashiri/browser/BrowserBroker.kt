package com.notakari.hashiri.browser

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private val UnreachableQuiet = 15.seconds
private val PageOpenLimit = 40.seconds
private val PageCloseLimit = 10.seconds

// The words of a page that could not be loaded because the site could not be found or there was no connection.
private val UnreachableWords = listOf(
    "ERR_NAME_NOT_RESOLVED",
    "ERR_INTERNET_DISCONNECTED",
    "ERR_ADDRESS_UNREACHABLE",
    "ERR_NETWORK_CHANGED",
    "Unable to resolve host",
)

// Runs hidden browser pages: one off renders, and requests made inside a kept page of the site.
public class BrowserBroker(
    private val factory: RenderPageFactory,
    private val solver: ChallengeSolver? = null,
    maxPages: Int = 3,
    private val sessionIdle: Duration = 90.seconds,
) : PageBrowser {
    private class Session(val page: RenderPage) {
        var idle: Job? = null
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // Work for one site runs in order, and different sites run side by side a few at a time.
    private val slots = Semaphore(maxPages)
    private val stateLock = Mutex()
    private val lanes = HashMap<String, Mutex>()
    private val sessions = HashMap<String, Session>()
    private val unreachable = HashMap<String, Pair<TimeSource.Monotonic.ValueTimeMark, String>>()

    public suspend fun openPages(): Int = stateLock.withLock { sessions.size }

    private suspend fun <T> inLane(site: String, work: suspend () -> T): T {
        val lane = stateLock.withLock { lanes.getOrPut(site) { Mutex() } }
        return lane.withLock { slots.withPermit { work() } }
    }

    override suspend fun render(request: RenderRequest): RenderResult = inLane(siteOf(request.url)) {
        try {
            open(request.userAgent, request.timeout) { PageRenderer.render(it, request) }
        } catch (error: ChallengeStillShowing) {
            // A made up user agent contradicts the browser's own hints, and a bot check never passes it.
            if (request.userAgent == null) throw error
            open(null, request.timeout) { PageRenderer.render(it, request) }
        }
    }

    override suspend fun fetch(request: BrowserFetchRequest): BrowserFetchResult {
        val site = siteOf(request.pageUrl)
        return inLane(site) {
            var attempt = 0
            while (true) {
                val session = session(site, request)
                val result = try {
                    withTimeout(request.timeout + 5.seconds) { PageFetcher.fetch(session.page, request) }
                } catch (error: Throwable) {
                    BrowserLog.say("request in the page of $site failed: ${error.message}")
                    closeSession(site)
                    if (error is TimeoutCancellationException) throw PageAnswerException("The page did not answer the request")
                    throw error
                }
                val challenge = ChallengeCheck.reason(result.statusCode, result.headers, if (request.binary) "" else result.body)
                if (challenge == null) {
                    keep(site, session)
                    return@inLane result
                }
                // The clearance ran out or the kept page lost it, so a new page is warmed once.
                closeSession(site)
                BrowserLog.say("the page of $site still shows a bot check, attempt ${attempt + 1} of 2")
                if (attempt++ >= 1) throw ChallengeStillShowing(request.url)
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }
    }

    override suspend fun solve(url: String) {
        val person = solver ?: throw BrowserUnavailableException("This browser has no window for a person")
        person.solve(url)
        // What the person passed counts for new pages, so the kept page of that site starts over.
        inLane(siteOf(url)) { closeSession(siteOf(url)) }
    }

    // Closes the kept pages so the next request opens a fresh one.
    public suspend fun resetSessions() {
        val sites = stateLock.withLock { sessions.keys + lanes.keys }
        sites.forEach { site -> inLane(site) { closeSession(site) } }
    }

    public suspend fun close() {
        resetSessions()
        scope.cancel()
    }

    private suspend fun session(site: String, request: BrowserFetchRequest): Session {
        stateLock.withLock { sessions[site] }?.let { kept ->
            kept.idle?.cancel()
            return kept
        }
        // A site that could not be reached a moment ago fails at once, since opening a page is heavy.
        stateLock.withLock { unreachable[site] }?.let { (since, message) ->
            if (since.elapsedNow() < UnreachableQuiet) throw PageLoadException(message)
        }
        BrowserLog.say("opening a hidden page for $site")
        val started = TimeSource.Monotonic.markNow()
        val page = newPage(null)
        try {
            try {
                withTimeout(request.timeout) { loadWithRetry(page, request.pageUrl) }
            } catch (_: TimeoutCancellationException) {
                throw PageLoadException("The site did not finish loading, waited ${request.timeout.inWholeSeconds} seconds")
            }
            // A page that stopped answering would never tell whether its check is over.
            withTimeoutOrNull(ChallengeSettleBudget + 10.seconds) {
                ChallengeWaiter.settle(page)
                true
            } ?: throw PageLoadException("The page stopped answering")
            BrowserLog.say("the page for $site is ready after ${started.elapsedNow().inWholeMilliseconds} ms")
        } catch (error: Throwable) {
            closeQuietly(page)
            val message = error.message.orEmpty()
            if (UnreachableWords.any { message.contains(it) }) {
                stateLock.withLock { unreachable[site] = TimeSource.Monotonic.markNow() to message }
            }
            throw error
        }
        return Session(page).also { created ->
            stateLock.withLock {
                unreachable.remove(site)
                sessions[site] = created
            }
        }
    }

    private fun keep(site: String, session: Session) {
        session.idle?.cancel()
        session.idle = scope.launch {
            delay(sessionIdle)
            inLane(site) { if (stateLock.withLock { sessions[site] } === session) closeSession(site) }
        }
    }

    private suspend fun closeSession(site: String) {
        val session = stateLock.withLock { sessions.remove(site) } ?: return
        // The idle job must not cancel itself half way through.
        if (currentCoroutineContext()[Job] != session.idle) session.idle?.cancel()
        closeQuietly(session.page)
    }

    private suspend fun closeQuietly(page: RenderPage) {
        withContext(NonCancellable) {
            try {
                withTimeoutOrNull(PageCloseLimit) { page.close() }
            } catch (_: Exception) {
            }
        }
    }

    // A browser that never opens its page would keep the place of every other site.
    private suspend fun newPage(userAgent: String?): RenderPage =
        withTimeoutOrNull(PageOpenLimit) { factory.open(userAgent) }
            ?: throw PageLoadException("The hidden browser did not open a page in time")

    // Opens a page, runs the body on it under a timeout, and always closes it.
    private suspend fun <T> open(userAgent: String?, timeout: Duration, body: suspend (RenderPage) -> T): T {
        val page = newPage(userAgent)
        try {
            return withTimeout(timeout + ChallengeSettleBudget + 15.seconds) { body(page) }
        } catch (_: TimeoutCancellationException) {
            throw PageLoadException("The page timed out, waited ${timeout.inWholeSeconds} seconds")
        } finally {
            closeQuietly(page)
        }
    }
}
