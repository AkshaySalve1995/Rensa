package com.rensa.tracker

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONObject

data class Entry(val animeId: String, val title: String, var status: String,
                 var progress: Int, var total: Int, var cover: String = "",
                 var airingAt: Long = 0, var nextEpisode: Int = 0,
                 var collection: String = "")

data class EpisodeState(val animeId: String, val ep: Int, var state: String = "watched",
                        var rating: Int = 0, var note: String = "", var at: Long = 0)

/** Minimal SQLite store. Only encrypted blobs are stored. */
class LibraryDb(context: Context) : SQLiteOpenHelper(context, "rensa.db", null, 2) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE entries (key TEXT PRIMARY KEY, blob BLOB NOT NULL)")
        db.execSQL("CREATE TABLE events (key TEXT PRIMARY KEY, blob BLOB NOT NULL)")
        db.execSQL("CREATE TABLE episodes (key TEXT PRIMARY KEY, blob BLOB NOT NULL)")
    }
    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {
        if (old < 2) db.execSQL("CREATE TABLE IF NOT EXISTS episodes (key TEXT PRIMARY KEY, blob BLOB NOT NULL)")
    }

    fun put(e: Entry) {
        if (e.title.isBlank()) throw IllegalArgumentException("title required")
        val json = JSONObject().put("animeId", e.animeId).put("title", e.title)
            .put("status", e.status).put("progress", e.progress).put("total", e.total)
            .put("cover", e.cover).put("airingAt", e.airingAt)
            .put("nextEpisode", e.nextEpisode).put("collection", e.collection).toString()
        writableDatabase.insertWithOnConflict("entries", null,
            ContentValues().apply {
                put("key", e.animeId)
                put("blob", Vault.encrypt(json.toByteArray(Charsets.UTF_8)))
            }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun all(): List<Entry> = readableDatabase.rawQuery("SELECT blob FROM entries", null).use { c ->
        val out = mutableListOf<Entry>()
        while (c.moveToNext()) {
            try {
                val o = JSONObject(String(Vault.decrypt(c.getBlob(0)), Charsets.UTF_8))
                out.add(Entry(o.getString("animeId"), o.getString("title"),
                    o.getString("status"), o.getInt("progress"), o.getInt("total"),
                    o.optString("cover", ""), o.optLong("airingAt", 0),
                    o.optInt("nextEpisode", 0), o.optString("collection", "")))
            } catch (e: Exception) { /* skip corrupt/hostile records */ }
        }
        out.sortedByDescending { it.progress }
    }

    fun entry(animeId: String): Entry? = all().firstOrNull { it.animeId == animeId }

    /** Plain (unencrypted) snapshot for building an encrypted sync/backup payload. */
    fun snapshot(): JSONObject {
        val entries = org.json.JSONArray()
        all().forEach { entries.put(JSONObject().put("anime_id", it.animeId)
            .put("title", it.title).put("status", it.status)
            .put("progress", it.progress).put("total", it.total)
            .put("device_id", "local").put("lamport", 0)
            .put("airingAt", it.airingAt).put("nextEpisode", it.nextEpisode)
            .put("collection", it.collection)) }
        val events = org.json.JSONArray()
        readableDatabase.rawQuery("SELECT blob FROM events", null).use { c ->
            while (c.moveToNext()) {
                try { events.put(JSONObject(String(Vault.decrypt(c.getBlob(0)), Charsets.UTF_8))) }
                catch (e: Exception) { /* skip */ }
            }
        }
        val eps = org.json.JSONArray()
        readableDatabase.rawQuery("SELECT blob FROM episodes", null).use { c ->
            while (c.moveToNext()) {
                try { eps.put(JSONObject(String(Vault.decrypt(c.getBlob(0)), Charsets.UTF_8))) }
                catch (e: Exception) { /* skip */ }
            }
        }
        return JSONObject().put("entries", entries).put("events", events).put("episodes", eps)
    }

    /** Merge a verified remote payload. Returns number of entries applied. */
    fun merge(snapshot: JSONObject): Int {
        var applied = 0
        val entries = snapshot.optJSONArray("entries") ?: return 0
        for (i in 0 until entries.length()) {
            try {
                val o = entries.getJSONObject(i)
                val id = o.getString("anime_id")
                if (id.isEmpty() || id.length > 128) continue
                put(Entry(id, o.getString("title"), o.optString("status", "watch_later"),
                    o.optInt("progress", 0), o.optInt("total", 0), o.optString("cover", ""),
                    o.optLong("airingAt", 0), o.optInt("nextEpisode", 0),
                    o.optString("collection", "")))
                applied++
            } catch (e: Exception) { /* skip hostile record */ }
        }
        val events = snapshot.optJSONArray("events")
        if (events != null) for (i in 0 until events.length()) {
            try {
                val o = events.getJSONObject(i)
                val key = o.getString("anime_id") + "|" + o.getInt("episode") + "|" + o.optString("method", "share")
                writableDatabase.insertWithOnConflict("events", null, ContentValues().apply {
                    put("key", key); put("blob", Vault.encrypt(o.toString().toByteArray(Charsets.UTF_8)))
                }, SQLiteDatabase.CONFLICT_IGNORE)
            } catch (e: Exception) { /* skip */ }
        }
        val eps = snapshot.optJSONArray("episodes")
        if (eps != null) for (i in 0 until eps.length()) {
            try {
                val o = eps.getJSONObject(i)
                val id = o.optString("animeId", "")
                val ep = o.optInt("ep", 0)
                if (id.isBlank() || ep <= 0) continue
                writableDatabase.insertWithOnConflict("episodes", null, ContentValues().apply {
                    put("key", "$id|$ep")
                    put("blob", Vault.encrypt(o.toString().toByteArray(Charsets.UTF_8)))
                }, SQLiteDatabase.CONFLICT_REPLACE)
            } catch (e: Exception) { /* skip */ }
        }
        return applied
    }

    fun delete(animeId: String) {
        writableDatabase.delete("entries", "key=?", arrayOf(animeId))
        readableDatabase.rawQuery("SELECT key FROM episodes", null).use { c ->
            val keys = mutableListOf<String>()
            while (c.moveToNext()) {
                val k = c.getString(0)
                if (k.startsWith("$animeId|")) keys.add(k)
            }
            keys.forEach { writableDatabase.delete("episodes", "key=?", arrayOf(it)) }
        }
    }

    private fun episodeJson(s: EpisodeState) = JSONObject()
        .put("animeId", s.animeId).put("ep", s.ep).put("state", s.state)
        .put("rating", s.rating).put("note", s.note).put("at", s.at).toString()

    fun episodesFor(animeId: String): List<EpisodeState> =
        readableDatabase.rawQuery("SELECT blob FROM episodes", null).use { c ->
            val out = mutableListOf<EpisodeState>()
            while (c.moveToNext()) {
                try {
                    val o = JSONObject(String(Vault.decrypt(c.getBlob(0)), Charsets.UTF_8))
                    if (o.optString("animeId", "") == animeId)
                        out.add(EpisodeState(animeId, o.optInt("ep", 0),
                            o.optString("state", "watched"), o.optInt("rating", 0),
                            o.optString("note", ""), o.optLong("at", 0)))
                } catch (e: Exception) { /* skip */ }
            }
            out.sortedBy { it.ep }
        }

    private fun saveEpisode(s: EpisodeState) {
        writableDatabase.insertWithOnConflict("episodes", null, ContentValues().apply {
            put("key", "${s.animeId}|${s.ep}")
            put("blob", Vault.encrypt(episodeJson(s).toByteArray(Charsets.UTF_8)))
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun removeEpisode(animeId: String, ep: Int) {
        writableDatabase.delete("episodes", "key=?", arrayOf("$animeId|$ep"))
    }

    /** Legacy entries have progress but no episode rows — seed them once. */
    private fun seed(e: Entry) {
        if (e.progress <= 0 || episodesFor(e.animeId).isNotEmpty()) return
        val cap = if (e.total > 0) minOf(e.progress, e.total) else minOf(e.progress, 500)
        for (i in 1..cap) saveEpisode(EpisodeState(e.animeId, i, "watched",
            at = System.currentTimeMillis()))
    }

    private fun syncProgress(animeId: String) {
        val e = entry(animeId) ?: return
        e.progress = episodesFor(animeId).count { it.state == "watched" }
        put(e)
    }

    /** Set an episode to watched / on_hold / unwatched. */
    fun setEpisode(animeId: String, title: String, ep: Int, state: String) {
        if (ep <= 0) return
        val e = entry(animeId) ?: Entry(animeId, title, "watching", 0, 0)
        put(e)
        seed(e)
        if (state == "unwatched") removeEpisode(animeId, ep)
        else saveEpisode(EpisodeState(animeId, ep, state, at = System.currentTimeMillis()))
        syncProgress(animeId)
    }

    fun setEpisodeRating(animeId: String, ep: Int, rating: Int, note: String) {
        val s = episodesFor(animeId).firstOrNull { it.ep == ep } ?: EpisodeState(animeId, ep)
        s.rating = rating.coerceIn(0, 10)
        s.note = note.take(600)
        saveEpisode(s)
    }

    /** Revert the most recent +1: unmark the highest watched episode. */
    fun decrement(animeId: String): Int {
        val e = entry(animeId) ?: return 0
        seed(e)
        val last = episodesFor(animeId).filter { it.state == "watched" }.maxByOrNull { it.ep }?.ep ?: return 0
        removeEpisode(animeId, last)
        syncProgress(animeId)
        return last
    }

    fun markAll(animeId: String, title: String, total: Int, state: String) {
        if (total <= 0) return
        val e = entry(animeId) ?: Entry(animeId, title, "watching", 0, total)
        put(e)
        for (i in 1..minOf(total, 1000)) saveEpisode(EpisodeState(animeId, i, state,
            at = System.currentTimeMillis()))
        syncProgress(animeId)
    }

    fun setCollection(animeId: String, collection: String) {
        val e = entry(animeId) ?: return
        e.collection = collection
        put(e)
    }

    fun recordEpisode(animeId: String, title: String, episode: Int, method: String) {
        val key = "$animeId|$episode|$method"
        val json = JSONObject().put("animeId", animeId).put("episode", episode)
            .put("method", method).put("at", System.currentTimeMillis()).toString()
        writableDatabase.insertWithOnConflict("events", null,
            ContentValues().apply {
                put("key", key)
                put("blob", Vault.encrypt(json.toByteArray(Charsets.UTF_8)))
            }, SQLiteDatabase.CONFLICT_IGNORE)
        val existing = entry(animeId)
        val e = existing ?: Entry(animeId, title, "watching", 0, 0)
        put(e)
        seed(e)
        if (episode > 0) saveEpisode(EpisodeState(animeId, episode, "watched",
            at = System.currentTimeMillis()))
        if (e.status == "watch_later" || e.status == "upcoming") e.status = "watching"
        put(e)
        syncProgress(animeId)
    }
}
