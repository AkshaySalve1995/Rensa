package com.rensa.tracker

import android.os.Bundle
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/** App information + live update progress. */
class AboutActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_about)
        title = "About Rensa"
        val identity = Identity.load(this)
        val entries = LibraryDb(this).use { it.all().size }
        val peers = PeerSync(this, identity).peers().size
        findViewById<TextView>(R.id.version).text = "Version ${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE})"
        findViewById<TextView>(R.id.info).text =
            "Local-first anime tracker\nDevice: ${identity.deviceId}\nLibrary: $entries entries\nPaired devices: $peers\nSync: LAN + encrypted cross-network relay"

        val progress = findViewById<ProgressBar>(R.id.progress)
        val status = findViewById<TextView>(R.id.status)
        val notes = findViewById<TextView>(R.id.notes)
        progress.visibility = android.view.View.GONE

        findViewById<Button>(R.id.check).setOnClickListener {
            status.text = "Checking for updates…"
            Updater.check { release ->
                runOnUiThread {
                    if (release == null) {
                        status.text = "You're on the latest version."
                        notes.text = ""
                    } else {
                        status.text = "Update available: ${release.tag}"
                        notes.text = release.notes.take(800)
                        progress.visibility = android.view.View.VISIBLE
                        Updater.downloadAndInstall(this, release.apkUrl) { pct ->
                            runOnUiThread {
                                if (pct >= 0) {
                                    progress.progress = pct
                                    status.text = "Downloading… $pct%"
                                } else status.text = "Downloading…"
                            }
                        }
                    }
                }
            }
        }
    }
}
