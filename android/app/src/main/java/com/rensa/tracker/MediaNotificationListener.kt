package com.rensa.tracker

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Low-RAM opportunistic detector.
 * Reads only already-visible media notification text; never launches a browser
 * or WebView, never touches video data. Real-device test showed Miruro does not
 * reliably publish title/episode in the media notification, so this is a
 * best-effort supplement to the Share path, not the primary mechanism.
 */
class MediaNotificationListener : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val n = sbn ?: return
        val extras = n.notification.extras ?: return
        val title = extras.getCharSequence("android.title")?.toString()
        val text = extras.getCharSequence("android.text")?.toString()
        val found = Detector.fromNotification(title, text, n.packageName) ?: return
        LibraryDb(this).use { db ->
            db.recordEpisode(found.title, found.title, found.episode, "notification")
        }
    }
}
