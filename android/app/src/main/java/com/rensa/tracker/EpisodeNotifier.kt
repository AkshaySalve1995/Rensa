package com.rensa.tracker

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/** Checks Upcoming entries and notifies when an episode has aired. */
object EpisodeNotifier {
    private const val CHANNEL = "rensa_upcoming"
    private const val WORK = "rensa-upcoming-check"

    fun ensureChannel(ctx: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = ctx.getSystemService(NotificationManager::class.java)
            if (manager.getNotificationChannel(CHANNEL) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(CHANNEL, "Upcoming episodes", NotificationManager.IMPORTANCE_DEFAULT)
                )
            }
        }
    }

    fun schedule(ctx: Context) {
        ensureChannel(ctx)
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(
            WORK,
            ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<EpisodeCheckWorker>(6, TimeUnit.HOURS).build()
        )
    }

    fun checkNow(ctx: Context) {
        ensureChannel(ctx)
        try {
            val db = LibraryDb(ctx)
            val now = System.currentTimeMillis() / 1000
            val all = db.all()
            android.util.Log.i("RensaUpcoming", "all entries: ${all.map { it.animeId + ":" + it.status + ":" + it.airingAt }}")
            val upcoming = all.filter { it.status == "upcoming" }
            android.util.Log.i("RensaUpcoming", "checking ${upcoming.size} upcoming, now=$now")
            for (e in upcoming) {
                android.util.Log.i("RensaUpcoming", "${e.title}: airingAt=${e.airingAt}")
                if (e.airingAt > 0 && e.airingAt <= now) {
                    val ep = if (e.nextEpisode > 0) e.nextEpisode else e.progress + 1
                    notify(ctx, e.title, ep)
                    e.status = "watching"
                    e.progress = maxOf(e.progress, ep)
                    e.airingAt = 0
                    e.nextEpisode = 0
                    db.put(e)
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("RensaUpcoming", "check failed: ${e.message}", e)
        }
    }

    private fun notify(ctx: Context, title: String, episode: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED) return
        val notification = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("New episode: $title")
            .setContentText("Episode $episode is out — added to Watching")
            .setAutoCancel(true)
            .build()
        @Suppress("MissingPermission")
        ctx.getSystemService(NotificationManager::class.java)
            .notify(title.hashCode(), notification)
    }
}

class EpisodeCheckWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        EpisodeNotifier.checkNow(applicationContext)
        return Result.success()
    }
}
