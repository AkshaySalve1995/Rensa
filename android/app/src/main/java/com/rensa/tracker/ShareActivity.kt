package com.rensa.tracker

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import java.net.URLDecoder

/** Receives shared links: Rensa anime links, or Miruro episode pages from a browser. */
class ShareActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val shared = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()

        val anime = Regex("rensa://anime\\?id=(\\d+)(?:&t=([^\\s]+))?").find(shared)
            ?: Regex("akshaysalve1995\\.github\\.io/Rensa/a/\\?id=(\\d+)").find(shared)
        if (anime != null) {
            val id = anime.groupValues[1].toIntOrNull()
            if (id != null && id > 0) {
                val title = try {
                    URLDecoder.decode(anime.groupValues.getOrNull(2).orEmpty(), "UTF-8")
                } catch (e: Exception) { "Shared anime" }
                LibraryDb(this).use { db ->
                    if (db.entry(id.toString()) == null)
                        db.put(Entry(id.toString(), title, "watch_later", 0, 0, ""))
                }
                Toast.makeText(this, "Rensa: added $title to Watch Later", Toast.LENGTH_LONG).show()
                finish()
                return
            }
        }

        val detected = Detector.fromShareUrl(shared)
        if (detected == null) {
            Toast.makeText(this, "Rensa: not a supported link", Toast.LENGTH_LONG).show()
        } else {
            LibraryDb(this).use { db ->
                db.recordEpisode(detected.identifier, detected.title, detected.episode, "share")
            }
            Toast.makeText(this,
                "Rensa: saved ${detected.title} ep ${detected.episode}", Toast.LENGTH_LONG).show()
        }
        finish()
    }
}
