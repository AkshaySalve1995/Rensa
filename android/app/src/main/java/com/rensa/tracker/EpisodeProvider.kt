package com.rensa.tracker

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URLEncoder

/** Optional third-party episode summaries. Best-effort; never blocks the page. */
object EpisodeProvider {
    data class Meta(val synopsis: String, val rating: Double, val image: String)

    private fun get(url: String): Any? {
        return try {
            val c = java.net.URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = 5_000; c.readTimeout = 8_000
            c.setRequestProperty("Accept", "application/json")
            c.setRequestProperty("User-Agent", "Rensa-App/1.0")
            val raw = c.inputStream.bufferedReader().use(BufferedReader::readText)
            c.disconnect()
            JSONTokener(raw).nextValue()
        } catch (e: Exception) { null }
    }

    private fun norm(s: String) = s.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()

    private fun matches(a: String, b: String): Boolean {
        val x = norm(a); val y = norm(b)
        if (x.isEmpty() || y.isEmpty()) return false
        if (x == y || x.contains(y) || y.contains(x)) return true
        val xs = x.split(" ").toSet(); val ys = y.split(" ").toSet()
        val overlap = xs.intersect(ys).size.toDouble() / maxOf(1, minOf(xs.size, ys.size))
        return overlap >= 0.6
    }

    private fun plain(html: String): String = html
        .replace(Regex("<[^>]+>"), " ")
        .replace("&amp;", "&").replace("&quot;", "\"")
        .replace("&#39;", "'").replace("&nbsp;", " ")
        .replace(Regex("\\s+"), " ").trim().take(600)

    /**
     * Looks up the show by title on TVMaze, then returns per-episode data.
     * Empty result is normal — the UI shows a graceful message instead of blank space.
     */
    fun fetch(title: String, year: Int, numbers: List<Int>): Map<Int, Meta> {
        if (title.isBlank() || numbers.isEmpty()) return emptyMap()
        val show = try {
            val url = "https://api.tvmaze.com/singlesearch/shows?q=" +
                URLEncoder.encode(title, "UTF-8")
            get(url) as? JSONObject
        } catch (e: Exception) { null } ?: return emptyMap()
        val name = show.optString("name", "")
        val premiered = show.optString("premiered", "").take(4).toIntOrNull() ?: 0
        if (!matches(title, name)) return emptyMap()
        if (year > 0 && premiered > 0 && kotlin.math.abs(year - premiered) > 1) return emptyMap()
        val showId = show.optInt("id", 0)
        if (showId <= 0) return emptyMap()

        val arr = try {
            get("https://api.tvmaze.com/shows/$showId/episodes") as? JSONArray
        } catch (e: Exception) { null } ?: return emptyMap()
        val wanted = numbers.toSet()
        val out = mutableMapOf<Int, Meta>()
        for (i in 0 until arr.length()) {
            try {
                val o = arr.getJSONObject(i)
                val num = o.optInt("number", 0)
                if (num <= 0 || num !in wanted || out.containsKey(num)) continue
                val summary = plain(o.optString("summary", ""))
                val rating = o.optJSONObject("rating")?.optDouble("average", 0.0) ?: 0.0
                val image = o.optJSONObject("image")?.optString("medium", "") ?: ""
                if (summary.isNotBlank() || rating > 0.0 || image.isNotBlank())
                    out[num] = Meta(summary, rating, image)
            } catch (e: Exception) { /* skip one bad episode */ }
        }
        return out
    }
}
