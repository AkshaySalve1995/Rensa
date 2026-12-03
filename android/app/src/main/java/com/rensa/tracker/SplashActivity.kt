package com.rensa.tracker

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler

/** Brief branded splash, then the low-RAM main UI. */
class SplashActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_splash)
        Handler(mainLooper).postDelayed({
            startActivity(Intent(this, MainActivity::class.java))
            finish()
        }, 900)
    }
}
