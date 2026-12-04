package com.rensa.tracker

import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class AniResult(
    val id: Int, val title: String, val episodes: Int, val season: String,
    val year: Int, val status: String, val nextEpisode: Int,
    val cover: String, val banner: String, val description: String,
    val genres: String, val score: Int, val source: String = "anilist",
    val airingAt: Long = 0
)

data class AniDetail(val media: AniResult, val related: List<AniResult>,
                     val studio: String, val format: String)

/** Public AniList GraphQL client. No account, no key, no video data. */
object AniList {
    private val FIELDS = """
        id title{romaji english native} episodes season seasonYear status
        coverImage{large} bannerImage description genres averageScore format
        nextAiringEpisode{episode airingAt}
        studios(isMain:true){nodes{name}}
    """

    private fun post(query: String, variables: JSONObject): JSONObject? {
        val payload = JSONObject().put("query", query).put("variables", variables).toString()
        val conn = URL("https://graphql.anilist.co").openConnection() as HttpURLConnection
        conn.requestMethod = "POST"; conn.connectTimeout = 8_000; conn.readTimeout = 15_000
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("Accept", "application/json")
        try {
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            return JSONObject(conn.inputStream.bufferedReader().use(BufferedReader::readText))
        } catch (e: Exception) { return null } finally { conn.disconnect() }
    }

    private fun clean(t: JSONObject, field: String) = t.optString(field, "")
        .takeIf { it.isNotBlank() && it != "null" } ?: ""

    private fun parse(o: JSONObject): AniResult {
        val t = o.getJSONObject("title")
        val title = clean(t, "english").ifBlank { clean(t, "romaji") }
            .ifBlank { clean(t, "native") }.ifBlank { "Untitled #${o.optInt("id")}" }
        val cover = o.optJSONObject("coverImage")?.let { clean(it, "large") } ?: ""
        val desc = clean(o, "description")
            .replace(Regex("<[^>]+>"), " ").replace(Regex("\\s+"), " ").take(600)
        return AniResult(
            o.getInt("id"), title, o.optInt("episodes", 0),
            clean(o, "season"), o.optInt("seasonYear", 0), clean(o, "status"),
            o.optJSONObject("nextAiringEpisode")?.optInt("episode", 0) ?: 0,
            cover, clean(o, "bannerImage"), desc,
            o.optJSONArray("genres")?.let { arr ->
                (0 until arr.length()).map { arr.optString(it) }.joinToString(", ")
            } ?: "",
            o.optInt("averageScore", 0), "anilist",
            o.optJSONObject("nextAiringEpisode")?.optLong("airingAt", 0) ?: 0
        )
    }

    /** Auto falls back to Kitsu when AniList returns nothing or is unreachable. */
    fun search(text: String, provider: String = "auto"): List<AniResult> = when (provider) {
        "kitsu" -> searchKitsu(text)
        "anilist" -> searchAniList(text)
        else -> searchAniList(text).ifEmpty { searchKitsu(text) }
    }

    fun searchAniList(text: String): List<AniResult> {
        if (text.isBlank() || text.length > 100) return emptyList()
        val root = post("query(${'$'}s:String){Page(page:1,perPage:12){media(search:${'$'}s,type:ANIME,sort:SEARCH_MATCH){$FIELDS}}}",
            JSONObject().put("s", text.trim())) ?: return emptyList()
        return try {
            val arr = root.getJSONObject("data").getJSONObject("Page").getJSONArray("media")
            (0 until arr.length()).map { parse(arr.getJSONObject(it)) }
        } catch (e: Exception) { emptyList() }
    }

    /** Public Kitsu JSON:API - no key, no account. Failsafe search source. */
    fun searchKitsu(text: String): List<AniResult> {
        if (text.isBlank() || text.length > 100) return emptyList()
        val url = "https://kitsu.io/api/edge/anime?filter[text]=" +
            URLEncoder.encode(text.trim(), "UTF-8") + "&page[limit]=12"
        try {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 8_000; conn.readTimeout = 15_000
            conn.setRequestProperty("Accept", "application/vnd.api+json")
            val raw = conn.inputStream.bufferedReader().use(BufferedReader::readText)
            conn.disconnect()
            val arr = JSONObject(raw).getJSONArray("data")
            val out = mutableListOf<AniResult>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val a = o.getJSONObject("attributes")
                val titles = a.optJSONObject("titles")
                val title = clean(a, "canonicalTitle").ifBlank { clean(titles ?: JSONObject(), "en") }
                    .ifBlank { clean(titles ?: JSONObject(), "ja_jp") }.ifBlank { "Untitled" }
                val cover = a.optJSONObject("posterImage")?.let { clean(it, "large") } ?: ""
                out.add(AniResult(
                    o.optString("id", "0").toIntOrNull() ?: 0, title,
                    a.optInt("episodeCount", 0), "",
                    a.optString("startDate", "").take(4).toIntOrNull() ?: 0,
                    clean(a, "status"), 0, cover, "",
                    clean(a, "synopsis").replace(Regex("<[^>]+>"), " ")
                        .replace(Regex("\\s+"), " ").take(600),
                    "", (a.optString("averageRating", "0").toFloatOrNull() ?: 0f).toInt(),
                    "kitsu"
                ))
            }
            return out
        } catch (e: Exception) { return emptyList() }
    }

    fun kitsuById(id: Int): AniResult? = searchKitsuById(id)

    private fun searchKitsuById(id: Int): AniResult? {
        try {
            val conn = URL("https://kitsu.io/api/edge/anime/$id").openConnection() as HttpURLConnection
            conn.connectTimeout = 8_000; conn.readTimeout = 12_000
            conn.setRequestProperty("Accept", "application/vnd.api+json")
            val raw = conn.inputStream.bufferedReader().use(BufferedReader::readText)
            conn.disconnect()
            val a = JSONObject(raw).getJSONObject("data").getJSONObject("attributes")
            val title = clean(a, "canonicalTitle").ifBlank { "Kitsu #$id" }
            val cover = a.optJSONObject("posterImage")?.let { clean(it, "large") } ?: ""
            return AniResult(id, title, a.optInt("episodeCount", 0), "", 0,
                clean(a, "status"), 0, cover, "", "", "", 0, "kitsu", 0)
        } catch (e: Exception) { return null }
    }

    fun discover(): List<AniResult> {
        val root = post("query{Page(page:1,perPage:20){media(sort:TRENDING_DESC,type:ANIME){$FIELDS}}}",
            JSONObject()) ?: return emptyList()
        return try {
            val arr = root.getJSONObject("data").getJSONObject("Page").getJSONArray("media")
            (0 until arr.length()).map { parse(arr.getJSONObject(it)) }
        } catch (e: Exception) { emptyList() }
    }

    fun detail(id: Int): AniDetail? {
        val root = post("query(${'$'}id:Int){Media(id:${'$'}id,type:ANIME){$FIELDS relations{edges{relationType node{id title{romaji english} coverImage{large} episodes seasonYear status}}}}}",
            JSONObject().put("id", id)) ?: return null
        return try {
            val m = root.getJSONObject("data").getJSONObject("Media")
            val related = mutableListOf<AniResult>()
            val edges = m.optJSONObject("relations")?.optJSONArray("edges")
            if (edges != null) for (i in 0 until edges.length()) {
                val node = edges.getJSONObject(i).optJSONObject("node") ?: continue
                related.add(parse(node))
            }
            val studio = m.optJSONObject("studios")?.optJSONArray("nodes")
                ?.optJSONObject(0)?.optString("name", "") ?: ""
            AniDetail(parse(m), related, studio, clean(m, "format"))
        } catch (e: Exception) { null }
    }
}
