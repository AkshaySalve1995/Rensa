package com.rensa.tracker

import android.content.Intent
import android.os.Bundle
import android.view.View
import java.net.URLEncoder
import android.view.LayoutInflater
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.bumptech.glide.Glide

/** Full anime detail page with artwork, synopsis and related titles. */
class DetailActivity : AppCompatActivity() {
    private val id: Int by lazy { intent.getIntExtra("id", 0) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_detail)
        title = "Anime details"
        Thread {
            val detail = AniList.detail(id)
            runOnUiThread { detail?.let { bind(it) }
                ?: Toast.makeText(this, "Could not load details", Toast.LENGTH_LONG).show() }
        }.start()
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
        findViewById<TextView>(R.id.description).text = m.description.ifBlank { "No synopsis available." }

        if (m.banner.isNotBlank()) Glide.with(this).load(m.banner)
            .into(findViewById<ImageView>(R.id.banner))
        if (m.cover.isNotBlank()) Glide.with(this).load(m.cover)
            .into(findViewById<ImageView>(R.id.cover))

        findViewById<Button>(R.id.btnWatching).setOnClickListener { add(m, "watching") }
        findViewById<Button>(R.id.btnLater).setOnClickListener { add(m, "watch_later") }
        findViewById<Button>(R.id.btnUpcoming).setOnClickListener { add(m, "upcoming") }
        findViewById<Button>(R.id.btnWatched).setOnClickListener { add(m, "watched") }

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

        findViewById<TextView>(R.id.episodeList).text = if (d.episodeTitles.isEmpty())
            "Episode titles are not provided by AniList."
        else d.episodeTitles.mapIndexed { i, t -> "${i + 1}. $t" }.joinToString("\n")
        val songBox = findViewById<LinearLayout>(R.id.songs)
        songBox.removeAllViews()
        fun songRow(label: String, text: String) {
            songBox.addView(TextView(this).apply {
                this.text = "$label: $text"
                setTextColor(0xFFE8EDF7.toInt()); textSize = 13f
            })
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val query = URLEncoder.encode(text, "UTF-8")
            listOf("YouTube" to "https://www.youtube.com/results?search_query=$query",
                   "Spotify" to "https://open.spotify.com/search/$query").forEach { (name, url) ->
                row.addView(TextView(this).apply {
                    this.text = "▶ $name  "; setTextColor(0xFF7C5CFF.toInt()); textSize = 12f
                    setPadding(0, 4, 24, 12)
                    setOnClickListener { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))) }
                })
            }
            songBox.addView(row)
        }
        d.openings.forEach { songRow("OP", it) }
        d.endings.forEach { songRow("ED", it) }
        if (d.openings.isEmpty() && d.endings.isEmpty())
            songBox.addView(TextView(this).apply {
                text = "No OP/ED data available for this title."; setTextColor(0xFF93A2BF.toInt())
            })

        val castRow = findViewById<LinearLayout>(R.id.cast)
        castRow.removeAllViews()
        if (d.cast.isEmpty()) castRow.addView(TextView(this).apply {
            text = "No cast data available."; setTextColor(0xFF93A2BF.toInt())
        })
        for (va in d.cast) {
            val card = layoutInflater.inflate(R.layout.item_cast, castRow, false)
            val photo = card.findViewById<ImageView>(R.id.photo)
            if (va.image.isNotBlank()) Glide.with(this).load(va.image).into(photo)
            else photo.setImageResource(R.drawable.ic_launcher_foreground)
            val name = card.findViewById<TextView>(R.id.name).apply {
                text = va.actor.ifBlank { va.character }
            }
            val staffUrl = va.staffUrl.ifBlank {
                "https://anilist.co/search/staff?q=" + URLEncoder.encode(va.actor, "UTF-8")
            }
            name.setOnClickListener {
                if (va.staffId > 0) startActivity(Intent(this, VoiceActorActivity::class.java)
                    .putExtra("id", va.staffId))
                else startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(staffUrl)))
            }
            card.setOnClickListener {
                if (va.bio.isNotBlank()) android.app.AlertDialog.Builder(this)
                    .setTitle("${va.actor} — ${va.character}").setMessage(va.bio)
                    .setPositiveButton("View roles") { _, _ ->
                        startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(staffUrl)))
                    }
                    .setNegativeButton("Close", null).show()
                else name.performClick()
            }
            castRow.addView(card)
        }

        val seasonRow = findViewById<LinearLayout>(R.id.seasons)
        seasonRow.removeAllViews()
        if (d.seasons.isEmpty()) seasonRow.addView(TextView(this).apply {
            text = "No related seasons listed"; setTextColor(0xFF93A2BF.toInt())
        })
        for (s in d.seasons) {
            val card = layoutInflater.inflate(R.layout.item_poster, seasonRow, false)
            card.findViewById<TextView>(R.id.label).apply {
                text = s.title; setTextColor(0xFFE8EDF7.toInt())
            }
            if (s.cover.isNotBlank()) Glide.with(this).load(s.cover)
                .into(card.findViewById<ImageView>(R.id.cover))
            card.setOnClickListener {
                startActivity(Intent(this, DetailActivity::class.java).putExtra("id", s.id))
            }
            seasonRow.addView(card)
        }

        val row = findViewById<LinearLayout>(R.id.related)
        row.removeAllViews()
        if (d.related.isEmpty())
            row.addView(TextView(this).apply { text = "No related titles found"; setTextColor(0xFF93A2BF.toInt()) })
        for (r in d.related) {
            val card = LayoutInflater.from(this).inflate(R.layout.item_poster, row, false)
            card.findViewById<TextView>(R.id.label).apply {
                text = r.title; setTextColor(0xFFE8EDF7.toInt())
            }
            if (r.cover.isNotBlank()) Glide.with(this).load(r.cover)
                .into(card.findViewById<ImageView>(R.id.cover))
            card.setOnClickListener {
                startActivity(Intent(this, DetailActivity::class.java).putExtra("id", r.id))
            }
            row.addView(card)
        }
    }

    private fun add(m: AniResult, status: String) {
        LibraryDb(this).use { db ->
            db.put(Entry(m.id.toString(), m.title, status, 0, m.episodes, m.cover,
                if (status == "upcoming") m.airingAt else 0,
                if (status == "upcoming") m.nextEpisode else 0))
        }
        Toast.makeText(this, "Added ${m.title} to $status", Toast.LENGTH_SHORT).show()
    }
}
