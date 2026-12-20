package com.notakari.hashiri.check

import com.notakari.hashiri.net.Exchange
import com.notakari.hashiri.net.ExchangeKind

// Spots answers that are a bot check page instead of the real page.
public object BotCheck {
    public fun kindOf(exchange: Exchange): String? {
        if (exchange.kind != ExchangeKind.Network) return null
        val status = exchange.status ?: return null
        val head = exchange.responseBody?.take(4096)?.lowercase().orEmpty()
        if (exchange.responseHeaders["cf-mitigated"] == "challenge") return "Cloudflare"
        val cloudflare = listOf("just a moment", "cf-turnstile", "challenges.cloudflare.com").any { it in head }
        if ((status == 403 || status == 503) && cloudflare) return "Cloudflare"
        if ("browser verification" in head && ("challenge-assets" in head || "powblock" in head)) return "browser verification page"
        if (status == 403 && "bot challenge not passed" in head) return "bot check refusal"
        if ("ddos-guard" in head && status in 400..599) return "DDoS-Guard"
        return null
    }
}
