package com.rensa.tracker

import android.content.Intent
import android.os.Bundle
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
