package com.rensa.tracker

import android.app.Activity
import android.os.Bundle
import android.widget.Toast

/** Receives "Share -> Rensa" from Chrome, Brave or Firefox. Reliable path. */
class ShareActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val shared = intent.getStringExtra(android.content.Intent.EXTRA_TEXT)
        val detected = Detector.fromShareUrl(shared)
        if (detected == null) {
            Toast.makeText(this, "Rensa: not a Miruro episode link", Toast.LENGTH_SHORT).show()
        } else {
            LibraryDb(this).use { db ->
                db.recordEpisode(detected.identifier, detected.title, detected.episode, "share")
            }
            Toast.makeText(this,
                "Rensa: saved ${detected.title} ep ${detected.episode}", Toast.LENGTH_SHORT).show()
        }
        finish()
    }
}
