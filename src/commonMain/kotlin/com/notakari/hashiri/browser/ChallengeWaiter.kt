package com.notakari.hashiri.browser

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

// How long a bot check is given to pass on its own.
public val ChallengeSettleBudget: Duration = 15.seconds

// A bot check is still showing after the browser was given time to pass it.
public class ChallengeStillShowing(public val url: String) : Exception("A bot check is still showing at $url")

// Opens the site in a window a person can see, so a check the hidden browser could not pass can be passed by hand.
public fun interface ChallengeSolver {
    public suspend fun solve(url: String)
}

// Tells a bot check page, such as Cloudflare, from the page that was asked for.
public object ChallengeCheck {
    // Found on a challenge page only, whatever its status.
    private val interstitial = listOf("_cf_chl_opt", "<title>just a moment", "challenge-platform/h/", "cf-browser-verification")

    // Wording of older challenge and block pages, only trusted on an error status.
    private val blockPage = listOf(
        "attention required! | cloudflare",
        "enable javascript and cookies to continue",
        "checking your browser before accessing",
    )

    public fun reason(status: Int, headers: Map<String, String>, body: String): String? {
        headers.entries.firstOrNull { it.key.equals("cf-mitigated", true) && it.value.lowercase().contains("challenge") }
            ?.let { return "cf-mitigated: ${it.value}" }
        val lower = body.take(20_000).lowercase()
        interstitial.firstOrNull { lower.contains(it) }?.let { return "status $status, \"$it\"" }
        if (status == 403 || status == 503) blockPage.firstOrNull { lower.contains(it) }?.let { return "status $status, \"$it\"" }
        return null
    }
}

internal class ChallengeState(val challenged: Boolean, val complete: Boolean, val url: String) {
    val cleared: Boolean get() = !challenged && complete

    companion object {
        // A page in the middle of moving cannot answer, which means a check is moving on.
        val Navigating = ChallengeState(challenged = true, complete = false, url = "")
    }
}

internal object ChallengeWaiter {
    private val PollInterval = 250.milliseconds

    // Waits while the page shows a bot check, up to the budget.
    suspend fun settle(page: RenderPage, budget: Duration = ChallengeSettleBudget) {
        val clock = TimeSource.Monotonic.markNow()
        var seen = false
        while (true) {
            val state = read(page)
            if (state.challenged && !seen) {
                seen = true
                BrowserLog.say("a bot check is showing at ${siteOf(state.url)}, waiting for it to clear")
            }
            if (state.cleared) {
                if (seen) BrowserLog.say("the bot check cleared after ${clock.elapsedNow().inWholeMilliseconds} ms")
                return
            }
            if (clock.elapsedNow() >= budget) {
                BrowserLog.say("gave up on the bot check after ${budget.inWholeSeconds} s")
                if (state.challenged) throw ChallengeStillShowing(state.url)
                return
            }
            delay(PollInterval)
        }
    }

    private suspend fun read(page: RenderPage): ChallengeState = try {
        val json = decodePageAnswer(page.eval(STATE_SCRIPT))
        ChallengeState(json.flag("challenged"), json.flag("complete"), json.text("url").orEmpty())
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        ChallengeState.Navigating
    }

    private const val STATE_SCRIPT = """
        (function () {
          var challenged = false;
          try {
            challenged = /^just a moment/i.test(document.title || '')
              || location.href.indexOf('__cf_chl_') !== -1
              || !!document.querySelector('script[src*="challenge-platform/h/"]');
          } catch (e) {}
          var payload = JSON.stringify({ challenged: challenged, complete: document.readyState === 'complete', url: location.href });
          return btoa(unescape(encodeURIComponent(payload)));
        })()
    """
}
