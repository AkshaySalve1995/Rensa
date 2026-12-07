package com.rensa.tracker

import java.net.URI
import java.util.Locale

/** Mirrors android_detector.py. No network, no video access, tiny footprint. */
object Detector {
    private val domains = setOf(
        "miruro.to", "miruro.tv", "miruro.bz", "miruro.cx", "miruro.pw",
        "miruro.ws", "miruro.ru", "miruro.com", "miruro.moe",
        "hianime.to", "hianime.tv", "hianimez.to", "hanime.tv", "hanime.me",
        "hanime.com", "hanime.app", "hanime.io", "9anime.to", "9anime.id",
        "gogoanime.gg", "gogoanime.ai", "animepahe.ru", "animepahe.com",
        "zoro.to", "aniwatch.to", "kickassanime.ro", "animetime.gg"
    )
    private val browsers = setOf(
        "com.android.chrome", "com.brave.browser", "org.mozilla.firefox",
        "com.microsoft.emmx", "com.kiwibrowser.browser"
    )
    private val idRegex = Regex("^[A-Za-z0-9_-]{10,128}$")
    private val rejected = setOf(
        "home / x", "chrome", "brave", "firefox", "usb debugging connected",
        "no title", "unknown", "playing", "media", "notification"
    )
    private val episodePatterns = listOf(
        Regex("""\bS(?<season>\d{1,2})\s?E(?<ep>\d{1,4})\b""", RegexOption.IGNORE_CASE),
        Regex("""\bE(?:p(?:isode)?\.?)?\s*[-#:]?\s*(?<ep>\d{1,4})\b""", RegexOption.IGNORE_CASE),
        Regex("""第\s*(?<ep>\d{1,4})\s*話"""),
        Regex("""\s[-–—|:]\s*(?<ep>\d{1,4})\s*$"""),
        Regex("""\b(?<ep>\d{1,4})\s*(?:of|/)\s*\d{1,4}\s*$""", RegexOption.IGNORE_CASE)
    )

    data class Detected(val title: String, val episode: Int, val method: String,
                        val identifier: String = "")

    /** Deterministic: a supported streaming URL shared from any browser. */
    fun fromShareUrl(raw: String?): Detected? {
        if (raw == null || raw.length > 2048) return null
        val uri = try { URI.create(raw) } catch (e: Exception) { return null }
        if ((uri.scheme ?: "").lowercase(Locale.ROOT) != "https") return null
        val host = (uri.host ?: "").lowercase(Locale.ROOT).removePrefix("www.")
        if (host !in domains) return null
        val parts = (uri.path ?: "").split("/").filter { it.isNotEmpty() }
        if (parts.isEmpty() || parts.contains("info")) return null

        // Episode from ?ep= / ?episode=, or from path forms like /episode-5
        val queryEp = (uri.query ?: "").split("&").firstNotNullOfOrNull { pair ->
            listOf("ep=", "episode=").firstNotNullOfOrNull { prefix ->
                if (pair.startsWith(prefix)) pair.removePrefix(prefix).toIntOrNull() else null
            }
        }
        val pathEp = parts.firstNotNullOfOrNull { part ->
            Regex("(?i)^(?:episode|ep)[-_/]?(\\d+)").find(part)?.groupValues?.get(1)?.toIntOrNull()
        }
        val ep = queryEp ?: pathEp ?: if (host.startsWith("miruro.")) return null else 1
        if (ep !in 1..100_000) return null

        val slugPart = parts.lastOrNull { !it.matches(Regex("(?i)^ep(?:isode)?[-_]?\\d+$")) && !idRegex.matches(it) }
            ?: parts.last()
        val title = slugPart.replace(Regex("[-_]"), " ").trim().take(120)
            .ifBlank { host }
        val identifier = parts.firstOrNull { idRegex.matches(it) } ?: "$host-$slugPart"
        return Detected(title.replaceFirstChar { it.uppercase() }, ep, "share", identifier)
    }

    /** Opportunistic: a browser media notification title. Conservative. */
    fun fromNotification(title: String?, text: String?, packageName: String): Detected? {
        if (packageName !in browsers) return null
        for (field in listOf(title ?: "", text ?: "")) {
            if (field.length > 300) continue
            val clean = field.replace(Regex("[\u0000-\u001f\u007f]"), " ").trim()
            if (clean.lowercase(Locale.ROOT) in rejected) continue
            for (pattern in episodePatterns) {
                val match = pattern.find(clean) ?: continue
                val ep = match.groups["ep"]?.value?.toIntOrNull() ?: continue
                if (ep !in 1..100_000) continue
                val name = clean.substring(0, match.range.first)
                    .trim(' ', '-', '–', '—', '|', ':', '\t', '·')
                    .replace(Regex("\\s+"), " ").take(120)
                if (name.length < 2 || name.lowercase(Locale.ROOT) in rejected) continue
                return Detected(name, ep, "notification")
            }
        }
        return null
    }
}
