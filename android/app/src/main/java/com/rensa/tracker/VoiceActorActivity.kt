package com.rensa.tracker

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.bumptech.glide.Glide

/** Voice-actor specific page with their roles, opened inside the app. */
class VoiceActorActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ThemeUtils.apply(this)
        setContentView(R.layout.activity_actor)
        title = "Voice actor"
        val id = intent.getIntExtra("id", 0)
        Thread {
            val detail = AniList.actor(id)
            runOnUiThread { if (detail != null) bind(detail)
                else Toast.makeText(this, "Could not load actor", Toast.LENGTH_LONG).show() }
        }.apply { isDaemon = true }.start()
    }

    private fun bind(d: ActorDetail) {
        findViewById<TextView>(R.id.name).text = d.name
        findViewById<TextView>(R.id.bio).text = d.bio.ifBlank { "No biography available." }
        val photo = findViewById<ImageView>(R.id.photo)
        if (d.image.isNotBlank()) Glide.with(this).load(d.image)
            .placeholder(R.drawable.ic_launcher_foreground).into(photo)
        else photo.visibility = View.GONE
        val box = findViewById<LinearLayout>(R.id.works)
        box.removeAllViews()
        if (d.works.isEmpty()) box.addView(TextView(this).apply {
            text = "No roles listed."; setTextColor(ThemeUtils.muted(this@VoiceActorActivity))
        })
        for (w in d.works) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, 6, 0, 6)
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            val img = ImageView(this).apply { layoutParams = LinearLayout.LayoutParams(56, 78) }
            if (w.cover.isNotBlank()) Glide.with(this).load(w.cover).into(img)
            else img.visibility = View.GONE
            row.addView(img)
            row.addView(TextView(this).apply {
                text = w.title + if (w.year > 0) " (${w.year})" else ""
                setTextColor(ThemeUtils.text(this@VoiceActorActivity)); textSize = 14f
                setPadding(12, 0, 0, 0)
            })
            row.setOnClickListener { startActivity(Intent(this, DetailActivity::class.java)
                .putExtra("id", w.id)) }
            box.addView(row)
        }
    }
}
