package com.rensa.tracker

import android.app.Application
import com.google.android.material.color.DynamicColors

/** Applies Material You dynamic colour where the device supports it. */
class RensaApp : Application() {
    override fun onCreate() {
        super.onCreate()
        DynamicColors.applyToActivitiesIfAvailable(this)
    }
}
