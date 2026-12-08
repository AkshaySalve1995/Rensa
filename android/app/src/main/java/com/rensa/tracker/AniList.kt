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
    val airingAt: Long = 0, val malId: Int = 0
)

data class VoiceActor(val character: String, val actor: String,
                      val image: String, val bio: String, val staffUrl: String = "")

data class AniDetail(val media: AniResult, val related: List<AniResult>,
                     val studio: String, val format: String,
                     val trailerUrl: String = "", val releaseDate: String = "",
                     val endDate: String = "", val episodeTitles: List<String> = emptyList(),
                     val seasons: List<AniResult> = emptyList(),
                     val openings: List<String> = emptyList(),
                     val endings: List<String> = emptyList(),
                     val cast: List<VoiceActor> = emptyList())

/** Public AniList GraphQL client. No account, no key, no video data. */
object AniList {
    private val FIELDS = """
        id idMal title{romaji english native} episodes season seasonYear status
        coverImage{large} bannerImage description genres averageScore format
        nextAiringEpisode{episode airingAt}
        startDate{year month day} endDate{year month day}
        trailer{id site} streamingEpisodes{title}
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
            o.optJSONObject("nextAiringEpisode")?.optLong("airingAt", 0) ?: 0,
            o.optInt("idMal", 0)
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

    /** Tenrai (Jikan-compatible, free) provides real OP/ED song names. */
    fun themes(malId: Int): Pair<List<String>, List<String>> {
        if (malId <= 0) return Pair(emptyList(), emptyList())
        return try {
            val conn = URL("https://api.tenrai.org/v1/anime/$malId/themes").openConnection() as HttpURLConnection
            conn.connectTimeout = 8_000; conn.readTimeout = 12_000
            val raw = conn.inputStream.bufferedReader().use(BufferedReader::readText)
            conn.disconnect()
            val d = JSONObject(raw).getJSONObject("data")
            fun strings(key: String) = d.optJSONArray(key)?.let { arr ->
                (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }
            } ?: emptyList()
            Pair(strings("openings"), strings("endings"))
        } catch (e: Exception) { Pair(emptyList(), emptyList()) }
    }

    fun detail(id: Int): AniDetail? {
        val query = """
            query(${'$'}id:Int){Media(id:${'$'}id,type:ANIME){$FIELDS
              relations{edges{relationType node{id title{romaji english} coverImage{large} episodes seasonYear status format}}}
              characters(perPage:8){edges{role node{name{full} description image{large}} voiceActors(language:JAPANESE){id name{full} description image{large} siteUrl}}}
            }}
        """.trimIndent()
        val root = post(query, JSONObject().put("id", id)) ?: return null
        return try {
            val m = root.getJSONObject("data").getJSONObject("Media")
            val related = mutableListOf<AniResult>()
            val seasons = mutableListOf<AniResult>()
            val edges = m.optJSONObject("relations")?.optJSONArray("edges")
            if (edges != null) for (i in 0 until edges.length()) {
                val edge = edges.getJSONObject(i)
                val node = edge.optJSONObject("node") ?: continue
                val item = parse(node)
                related.add(item)
                val relation = edge.optString("relationType", "")
                if (relation in setOf("PREQUEL", "SEQUEL") ||
                    clean(node, "format") in setOf("TV", "TV_SHORT")) seasons.add(item)
            }
            val studio = m.optJSONObject("studios")?.optJSONArray("nodes")
                ?.optJSONObject(0)?.optString("name", "") ?: ""
            val trailer = m.optJSONObject("trailer")
            val trailerUrl = if (trailer != null && clean(trailer, "site") == "youtube")
                "https://www.youtube.com/watch?v=${clean(trailer, "id")}" else ""
            fun date(field: String): String {
                val o = m.optJSONObject(field) ?: return ""
                val y = o.optInt("year", 0); val mo = o.optInt("month", 0); val d = o.optInt("day", 0)
                return if (y > 0) "$y" + (if (mo > 0) "-${"%02d".format(mo)}" else "") +
                    (if (d > 0) "-${"%02d".format(d)}" else "") else ""
            }
            val epTitles = mutableListOf<String>()
            m.optJSONArray("streamingEpisodes")?.let { arr ->
                for (i in 0 until arr.length())
                    clean(arr.getJSONObject(i), "title").let { if (it.isNotBlank()) epTitles.add(it) }
            }
            val media = parse(m)
            val songs = themes(media.malId)
            val cast = mutableListOf<VoiceActor>()
            m.optJSONObject("characters")?.optJSONArray("edges")?.let { arr ->
                for (i in 0 until minOf(arr.length(), 8)) {
                    val edge = arr.getJSONObject(i)
                    val node = edge.optJSONObject("node") ?: continue
                    val va = node.optJSONArray("voiceActors")?.optJSONObject(0)
                    val name = node.optJSONObject("name")?.let { clean(it, "full") } ?: continue
                    val actor = va?.optJSONObject("name")?.let { clean(it, "full") } ?: ""
                    val image = va?.optJSONObject("image")?.let { clean(it, "large") } ?: ""
                    val bio = clean(va ?: JSONObject(), "description")
                        .replace(Regex("<[^>]+>"), " ").replace(Regex("\\s+"), " ").take(400)
                    val staffUrl = clean(va ?: JSONObject(), "siteUrl")
                    cast.add(VoiceActor(name, actor, image, bio, staffUrl))
                }
            }
            AniDetail(media, related, studio, clean(m, "format"), trailerUrl,
                date("startDate"), date("endDate"), epTitles, seasons, songs.first, songs.second, cast)
        } catch (e: Exception) { null }
    }
}
