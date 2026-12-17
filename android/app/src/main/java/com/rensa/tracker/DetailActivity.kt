package com.rensa.tracker

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RatingBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.bumptech.glide.Glide
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Full anime detail page with cached load, per-episode tracking and share. */
class DetailActivity : AppCompatActivity() {
    private val id: Int by lazy { intent.getIntExtra("id", 0) }
    private lateinit var db: LibraryDb
    private var detail: AniDetail? = null
    private var providerData: Map<Int, EpisodeProvider.Meta> = emptyMap()
    private var providerLoadedFor = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ThemeUtils.apply(this)
        setContentView(R.layout.activity_detail)
        title = "Anime details"
        db = LibraryDb(this)

        val cache = File(cacheDir, "rensa_detail_$id.json")
        val cached = try {
            if (cache.exists() && System.currentTimeMillis() - cache.lastModified() < 3_600_000)
                cache.readText() else null
        } catch (e: Exception) { null }
        var hadCache = false
        if (cached != null) {
            val d = AniList.parseDetail(cached)
            if (d != null) { detail = d; hadCache = true; bind(d); autoAdd(d.media); loadProviderData(d) }
        }

        Thread {
            val raw = AniList.fetchDetailRaw(id)
            if (raw == null) {
                if (!hadCache) runOnUiThread {
                    Toast.makeText(this, "Could not load details", Toast.LENGTH_LONG).show()
                }
                return@Thread
            }
            try { cache.writeText(raw) } catch (e: Exception) { /* cache optional */ }
            val d = AniList.parseDetail(raw)
            runOnUiThread {
                if (d != null) {
                    detail = d
                    bind(d)
                    autoAdd(d.media)
                    loadProviderData(d)
                    val ch = findViewById<TextView>(R.id.description)
                    if (ch.text.toString() == "Loading details…") ch.text =
                        d.media.description.ifBlank { "No synopsis available." }
                } else if (!hadCache) {
                    Toast.makeText(this, "Could not load details", Toast.LENGTH_LONG).show()
                }
            }
            if (d != null) loadSongs(d.media.malId)
        }.apply { isDaemon = true }.start()
    }

    private fun removedIds(): MutableSet<String> {
        val p = getSharedPreferences("rensa_settings", MODE_PRIVATE)
        return (p.getStringSet("removed_ids", emptySet()) ?: emptySet()).toMutableSet()
    }

    private fun markRemoved(id: Int) {
        val p = getSharedPreferences("rensa_settings", MODE_PRIVATE)
        val set = removedIds(); set.add(id.toString())
        p.edit().putStringSet("removed_ids", set).apply()
    }

    /** Enabled by default; never overwrites an existing or deliberately removed entry. */
    private fun autoAdd(m: AniResult) {
        if (!getSharedPreferences("rensa_settings", MODE_PRIVATE)
                .getBoolean("auto_add", false)) return
        if (m.id <= 0 || db.entry(m.id.toString()) != null) return
        if (removedIds().contains(m.id.toString())) return
        // Legacy entries may use a non-numeric key — avoid a visible duplicate.
        if (db.all().any { it.title.equals(m.title, ignoreCase = true) }) return
        db.put(Entry(m.id.toString(), m.title, "watching", 0, m.episodes, m.cover,
            if (m.nextEpisode > 0) m.airingAt else 0,
            if (m.nextEpisode > 0) m.nextEpisode else 0))
        runOnUiThread {
            refreshStatus(m)
            Toast.makeText(this, "Auto-added ${m.title} to Watching", Toast.LENGTH_SHORT).show()
        }
    }

    private fun bind(d: AniDetail) {
        val m = d.media
        findViewById<TextView>(R.id.title).text = m.title
        findViewById<TextView>(R.id.meta).text = buildString {
            append(m.year).append(" · ").append(m.status.replace("_", " "))
            if (m.episodes > 0) append(" · ").append(m.episodes).append(" eps")
            if (m.score > 0) append(" · ★ ").append(m.score / 10f)
            if (d.studio.isNotBlank()) append(" · ").append(d.studio)
            if (m.nextEpisode > 0) append(" · next ep ").append(m.nextEpisode)
        }
        findViewById<TextView>(R.id.genres).text = m.genres
        findViewById<TextView>(R.id.description).text =
            m.description.ifBlank { "No synopsis available." }

        if (m.banner.isNotBlank()) Glide.with(this).load(m.banner)
            .into(findViewById<ImageView>(R.id.banner))
        if (m.cover.isNotBlank()) Glide.with(this).load(m.cover)
            .into(findViewById<ImageView>(R.id.cover))

        findViewById<Button>(R.id.btnWatching).setOnClickListener { toggleList(m, "watching") }
        findViewById<Button>(R.id.btnLater).setOnClickListener { toggleList(m, "watch_later") }
        findViewById<Button>(R.id.btnUpcoming).setOnClickListener { toggleList(m, "upcoming") }
        findViewById<Button>(R.id.btnWatched).setOnClickListener { toggleList(m, "watched") }
        findViewById<Button>(R.id.btnRemove).setOnClickListener {
            db.delete(m.id.toString())
            markRemoved(m.id)
            refreshStatus(m)
            Toast.makeText(this, "Removed ${m.title} from your list", Toast.LENGTH_SHORT).show()
        }
        refreshStatus(m)

        findViewById<TextView>(R.id.releaseDate).text = buildString {
            if (d.releaseDate.isNotBlank()) append("Released: ").append(d.releaseDate)
            if (d.endDate.isNotBlank()) {
                if (isNotBlank()) append("  ·  ")
                append("Ended: ").append(d.endDate)
            }
            if (m.nextEpisode > 0) {
                if (isNotBlank()) append("  ·  ")
                append("Next episode: ").append(m.nextEpisode)
            }
        }
        val trailer = findViewById<Button>(R.id.btnTrailer)
        if (d.trailerUrl.isNotBlank()) trailer.setOnClickListener {
            startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(d.trailerUrl)))
        } else trailer.visibility = View.GONE

        findViewById<Button>(R.id.btnShare).setOnClickListener {
            val link = "https://akshaysalve1995.github.io/Rensa/a/?id=${m.id}"
            val text = "${m.title} — watch this on Rensa\n$link"
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"; putExtra(Intent.EXTRA_TEXT, text)
            }, "Share anime"))
        }

        bindEpisodes(d)
        bindCast(d)
        bindPosters(R.id.seasons, d.seasons, "No related seasons listed")
        bindPosters(R.id.related, d.related, "No related titles found")
    }

    /** Green when in a list, red when not; tapping toggles membership. */
    private fun refreshStatus(m: AniResult) {
        val e = db.entry(m.id.toString())
        val banner = findViewById<TextView>(R.id.statusBanner)
        val remove = findViewById<Button>(R.id.btnRemove)
        if (e != null) {
            val where = e.status.replace('_', ' ').uppercase(Locale.ROOT)
            banner.text = "✓ IN YOUR LIST · $where" +
                (if (e.collection.isNotBlank()) " · ${e.collection.replace('_', ' ')}" else "")
            banner.setBackgroundColor(ThemeUtils.added())
            remove.visibility = View.VISIBLE
        } else {
            banner.text = "✕ NOT IN YOUR LIST — tap a list below to add"
            banner.setBackgroundColor(ThemeUtils.removed())
            remove.visibility = View.GONE
        }
        listOf(R.id.btnWatching to "watching", R.id.btnLater to "watch_later",
            R.id.btnUpcoming to "upcoming", R.id.btnWatched to "watched").forEach { (rid, key) ->
            val b = findViewById<Button>(rid)
            val active = e?.status == key
            b.text = if (active) "✓ ${b.text.toString().removePrefix("✓ ")}" else b.text.toString().removePrefix("✓ ")
            b.setBackgroundColor(if (active) ThemeUtils.added() else ThemeUtils.card(this))
        }
    }

    private fun toggleList(m: AniResult, status: String) {
        if (m.id <= 0) return
        val e = db.entry(m.id.toString())
        if (e != null && e.status == status) {
            db.delete(m.id.toString())
            markRemoved(m.id)
            Toast.makeText(this, "Removed ${m.title} · $status", Toast.LENGTH_SHORT).show()
        } else {
            val rm = removedIds(); rm.remove(m.id.toString())
            getSharedPreferences("rensa_settings", MODE_PRIVATE)
                .edit().putStringSet("removed_ids", rm).apply()
            val progress = if (status == "watched") m.episodes else (e?.progress ?: 0)
            db.put(Entry(m.id.toString(), m.title, status, progress, m.episodes, m.cover,
                if (status == "upcoming") m.airingAt else 0,
                if (status == "upcoming") m.nextEpisode else 0))
            if (status == "watched") db.markAll(m.id.toString(), m.title, m.episodes, "watched")
            Toast.makeText(this, "Added ${m.title} · $status", Toast.LENGTH_SHORT).show()
        }
        refreshStatus(m)
    }

    private fun bindEpisodes(d: AniDetail) {
        val box = findViewById<LinearLayout>(R.id.episodeBox)
        box.removeAllViews()
        if (d.episodes.isEmpty()) {
            box.addView(TextView(this).apply {
                text = "Episode data is not available for this title."
                setTextColor(ThemeUtils.muted(this@DetailActivity)); textSize = 13f
            })
            return
        }
        val states = db.episodesFor(id.toString()).associateBy { it.ep }
        val fmt = SimpleDateFormat("MMM d, yyyy · h:mm a", Locale.getDefault())
        for (ep in d.episodes) {
            val card = layoutInflater.inflate(R.layout.item_episode, box, false)
            val thumb = card.findViewById<ImageView>(R.id.thumb)
            val pm = providerData[ep.number]
            val art = ep.thumbnail.ifBlank { pm?.image ?: "" }.ifBlank { d.media.cover }
            if (art.isNotBlank()) Glide.with(this).load(art).into(thumb)
            else thumb.visibility = View.GONE
            card.findViewById<TextView>(R.id.title).text =
                if (ep.title.startsWith("Episode ", true)) ep.title else "${ep.number}. ${ep.title}"
            val airText = if (ep.airingAt > 0) fmt.format(Date(ep.airingAt * 1000)) else "Air date TBA"
            card.findViewById<TextView>(R.id.air).text = airText +
                (if ((pm?.rating ?: 0.0) > 0.0) "  ·  Community ★${"%.1f".format(pm!!.rating)}" else "")
            card.findViewById<TextView>(R.id.site).text = ep.site
            card.findViewById<TextView>(R.id.synopsisSource).text = "Episode synopsis from TVMaze"
            card.findViewById<TextView>(R.id.synopsis).text =
                pm?.synopsis?.takeIf { it.isNotBlank() }
                    ?: "No synopsis available from provider."
            val s = states[ep.number]
            val rating = card.findViewById<RatingBar>(R.id.rating)
            rating.rating = (s?.rating ?: 0).toFloat()
            rating.setOnRatingBarChangeListener { _, v, fromUser ->
                if (fromUser) {
                    db.setEpisodeRating(id.toString(), ep.number, v.toInt(),
                        db.episodesFor(id.toString()).firstOrNull { it.ep == ep.number }?.note ?: "")
                    Toast.makeText(this, "Rated episode ${ep.number}: ${v.toInt()}/10", Toast.LENGTH_SHORT).show()
                }
            }
            val note = card.findViewById<TextView>(R.id.note).apply {
                text = if (s?.note.isNullOrBlank()) "✎ Tap to add a note / synopsis"
                       else s!!.note
            }
            note.setOnClickListener {
                val input = EditText(this).apply {
                    setText(db.episodesFor(id.toString()).firstOrNull { it.ep == ep.number }?.note ?: "")
                    hint = "Your note or synopsis for this episode"
                }
                android.app.AlertDialog.Builder(this).setTitle("Episode ${ep.number} note")
                    .setView(input)
                    .setPositiveButton("Save") { _, _ ->
                        db.setEpisodeRating(id.toString(), ep.number, rating.rating.toInt(),
                            input.text.toString())
                        note.text = input.text.toString().ifBlank { "✎ Tap to add a note / synopsis" }
                    }.setNegativeButton("Cancel", null).show()
            }
            fun mark(state: String) {
                db.setEpisode(id.toString(), d.media.title, ep.number, state)
                Toast.makeText(this, "Episode ${ep.number}: $state", Toast.LENGTH_SHORT).show()
                bindEpisodes(d)
                val e = db.entry(id.toString())
                if (e != null) findViewById<TextView>(R.id.statusBanner).text =
                    "✓ IN YOUR LIST · ${e.status.replace('_', ' ').uppercase(Locale.ROOT)} · ${e.progress}/${e.total} eps"
            }
            card.findViewById<Button>(R.id.watched).setOnClickListener { mark("watched") }
            card.findViewById<Button>(R.id.hold).setOnClickListener { mark("on_hold") }
            card.findViewById<Button>(R.id.unmark).setOnClickListener { mark("unwatched") }
            when (s?.state) {
                "watched" -> card.findViewById<Button>(R.id.watched).setBackgroundColor(ThemeUtils.added())
                "on_hold" -> card.findViewById<Button>(R.id.hold).setBackgroundColor(0xFFFFB020.toInt())
            }
            box.addView(card)
        }
        val total = if (d.media.episodes > 0) d.media.episodes else d.episodes.size
        findViewById<Button>(R.id.markAll).setOnClickListener {
            db.markAll(id.toString(), d.media.title, total, "watched")
            bindEpisodes(d); refreshStatus(d.media)
            Toast.makeText(this, "All $total episodes marked watched", Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.holdAll).setOnClickListener {
            db.markAll(id.toString(), d.media.title, total, "on_hold")
            bindEpisodes(d); refreshStatus(d.media)
            Toast.makeText(this, "All $total episodes on hold", Toast.LENGTH_SHORT).show()
        }
    }

    private fun bindCast(d: AniDetail) {
        val row = findViewById<LinearLayout>(R.id.cast)
        row.removeAllViews()
        if (d.cast.isEmpty()) {
            row.addView(TextView(this).apply {
                text = "No cast data available."; setTextColor(ThemeUtils.muted(this@DetailActivity))
            })
            return
        }
        for (va in d.cast) {
            val card = layoutInflater.inflate(R.layout.item_cast, row, false)
            val charPhoto = card.findViewById<ImageView>(R.id.charPhoto)
            if (va.characterImage.isNotBlank()) Glide.with(this).load(va.characterImage).into(charPhoto)
            else charPhoto.visibility = View.GONE
            card.findViewById<TextView>(R.id.charName).text = va.character
            card.findViewById<TextView>(R.id.role).text =
                va.role.ifBlank { "Character" }
            val photo = card.findViewById<ImageView>(R.id.photo)
            if (va.image.isNotBlank()) Glide.with(this).load(va.image).into(photo)
            else photo.visibility = View.GONE
            card.findViewById<TextView>(R.id.name).text =
                (va.actor.ifBlank { "VA not listed" }) + "\nJapanese"
            val staffUrl = va.staffUrl.ifBlank {
                "https://anilist.co/search/staff?q=" + URLEncoder.encode(va.actor, "UTF-8")
            }
            val openActor = View.OnClickListener {
                if (va.staffId > 0) startActivity(Intent(this, VoiceActorActivity::class.java)
                    .putExtra("id", va.staffId))
                else startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(staffUrl)))
            }
            card.findViewById<TextView>(R.id.name).setOnClickListener(openActor)
            photo.setOnClickListener(openActor)
            card.setOnClickListener {
                if (va.bio.isNotBlank()) android.app.AlertDialog.Builder(this)
                    .setTitle("${va.actor} — ${va.character}").setMessage(va.bio)
                    .setPositiveButton("View roles") { _, _ -> openActor.onClick(it) }
                    .setNegativeButton("Close", null).show()
                else openActor.onClick(it)
            }
            row.addView(card)
        }
    }

    private fun bindPosters(id: Int, items: List<AniResult>, emptyText: String) {
        val row = findViewById<LinearLayout>(id)
        row.removeAllViews()
        if (items.isEmpty()) {
            row.addView(TextView(this).apply {
                text = emptyText; setTextColor(ThemeUtils.muted(this@DetailActivity))
            })
            return
        }
        for (r in items) {
            if (r.id <= 0 || r.title.startsWith("Untitled #")) continue
            val card = layoutInflater.inflate(R.layout.item_poster, row, false)
            card.findViewById<TextView>(R.id.label).apply { text = r.title }
            if (r.cover.isNotBlank()) Glide.with(this).load(r.cover)
                .into(card.findViewById<ImageView>(R.id.cover))
            card.setOnClickListener {
                startActivity(Intent(this, DetailActivity::class.java).putExtra("id", r.id))
            }
            row.addView(card)
        }
    }

    /** Best-effort episode summaries from TVMaze; cached and off the UI thread. */
    private fun loadProviderData(d: AniDetail) {
        if (providerLoadedFor == id || d.episodes.isEmpty()) return
        providerLoadedFor = id
        val cache = File(cacheDir, "rensa_provider_$id.json")
        fun parse(raw: String): Map<Int, EpisodeProvider.Meta> {
            val o = try { JSONObject(raw) } catch (e: Exception) { return emptyMap() }
            val out = mutableMapOf<Int, EpisodeProvider.Meta>()
            for (k in o.keys()) {
                val v = o.optJSONObject(k) ?: continue
                k.toIntOrNull()?.let {
                    out[it] = EpisodeProvider.Meta(v.optString("synopsis", ""),
                        v.optDouble("rating", 0.0), v.optString("image", ""))
                }
            }
            return out
        }
        val cached = try {
            if (cache.exists() && System.currentTimeMillis() - cache.lastModified() < 604800_000)
                parse(cache.readText()) else emptyMap()
        } catch (e: Exception) { emptyMap() }
        if (cached.isNotEmpty()) {
            providerData = cached
            runOnUiThread { bindEpisodes(d) }
            return
        }
        Thread {
            val fresh = EpisodeProvider.fetch(d.media.title, d.media.year,
                d.episodes.map { it.number })
            if (fresh.isNotEmpty()) {
                providerData = fresh
                val o = JSONObject()
                fresh.forEach { (ep, meta) ->
                    o.put(ep.toString(), JSONObject().put("synopsis", meta.synopsis)
                        .put("rating", meta.rating).put("image", meta.image))
                }
                try { cache.writeText(o.toString()) } catch (e: Exception) { /* optional */ }
                runOnUiThread { bindEpisodes(d) }
            }
        }.apply { isDaemon = true }.start()
    }

    private fun loadSongs(malId: Int) {
        if (malId <= 0) return
        Thread {
            val songs = AniList.themes(malId)
            runOnUiThread { bindSongs(songs) }
        }.apply { isDaemon = true }.start()
    }

    private fun bindSongs(songs: Pair<List<String>, List<String>>) {
        val box = findViewById<LinearLayout>(R.id.songs)
        box.removeAllViews()
        fun songRow(label: String, text: String) {
            box.addView(TextView(this).apply {
                this.text = "$label: $text"
                setTextColor(ThemeUtils.text(this@DetailActivity)); textSize = 13f
            })
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val query = URLEncoder.encode(text, "UTF-8")
            listOf("YouTube" to "https://www.youtube.com/results?search_query=$query",
                "Spotify" to "https://open.spotify.com/search/$query").forEach { (name, url) ->
                row.addView(TextView(this).apply {
                    this.text = "▶ $name  "; setTextColor(ThemeUtils.accent(this@DetailActivity)); textSize = 12f
                    setPadding(0, 4, 24, 12)
                    setOnClickListener { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))) }
                })
            }
            box.addView(row)
        }
        songs.first.forEach { songRow("OP", it) }
        songs.second.forEach { songRow("ED", it) }
        if (songs.first.isEmpty() && songs.second.isEmpty())
            box.addView(TextView(this).apply {
                text = "No OP/ED data available for this title."
                setTextColor(ThemeUtils.muted(this@DetailActivity))
            })
    }
}
