package com.rensa.tracker

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONObject

data class Entry(val animeId: String, val title: String, var status: String,
                 var progress: Int, var total: Int, var cover: String = "",
                 var airingAt: Long = 0, var nextEpisode: Int = 0)

/** Minimal SQLite store. Only encrypted blobs are stored. */
class LibraryDb(context: Context) : SQLiteOpenHelper(context, "rensa.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE entries (key TEXT PRIMARY KEY, blob BLOB NOT NULL)")
        db.execSQL("CREATE TABLE events (key TEXT PRIMARY KEY, blob BLOB NOT NULL)")
    }
    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {}

    fun put(e: Entry) {
        if (e.title.isBlank()) throw IllegalArgumentException("title required")
        val json = JSONObject().put("animeId", e.animeId).put("title", e.title)
            .put("status", e.status).put("progress", e.progress).put("total", e.total)
            .put("cover", e.cover).put("airingAt", e.airingAt)
            .put("nextEpisode", e.nextEpisode).toString()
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
                    o.optInt("nextEpisode", 0)))
            } catch (e: Exception) { /* skip corrupt/hostile records */ }
        }
        out.sortedByDescending { it.progress }
    }

    /** Plain (unencrypted) snapshot for building an encrypted sync/backup payload. */
    fun snapshot(): JSONObject {
        val entries = org.json.JSONArray()
        all().forEach { entries.put(JSONObject().put("anime_id", it.animeId)
            .put("title", it.title).put("status", it.status)
            .put("progress", it.progress).put("total", it.total)
            .put("device_id", "local").put("lamport", 0)
            .put("airingAt", it.airingAt).put("nextEpisode", it.nextEpisode)) }
        val events = org.json.JSONArray()
        readableDatabase.rawQuery("SELECT blob FROM events", null).use { c ->
            while (c.moveToNext()) {
                try { events.put(JSONObject(String(Vault.decrypt(c.getBlob(0)), Charsets.UTF_8))) }
                catch (e: Exception) { /* skip */ }
            }
        }
        return JSONObject().put("entries", entries).put("events", events)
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
                    o.optLong("airingAt", 0), o.optInt("nextEpisode", 0)))
                applied++
            } catch (e: Exception) { /* skip hostile record */ }
        }
        val events = snapshot.optJSONArray("events") ?: return applied
        for (i in 0 until events.length()) {
            try {
                val o = events.getJSONObject(i)
                val key = o.getString("anime_id") + "|" + o.getInt("episode") + "|" + o.optString("method", "share")
                writableDatabase.insertWithOnConflict("events", null, ContentValues().apply {
                    put("key", key); put("blob", Vault.encrypt(o.toString().toByteArray(Charsets.UTF_8)))
                }, SQLiteDatabase.CONFLICT_IGNORE)
            } catch (e: Exception) { /* skip */ }
        }
        return applied
    }

    fun delete(animeId: String) {
        writableDatabase.delete("entries", "key=?", arrayOf(animeId))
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
        val existing = all().firstOrNull { it.animeId == animeId }
        val entry = existing ?: Entry(animeId, title, "watching", 0, 0)
        if (episode > entry.progress) entry.progress = episode
        if (entry.status == "watch_later" || entry.status == "upcoming") entry.status = "watching"
        put(entry)
    }
}
