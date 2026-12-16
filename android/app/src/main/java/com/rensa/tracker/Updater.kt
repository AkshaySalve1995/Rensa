package com.rensa.tracker

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * In-app updater using GitHub Releases as the distribution channel.
 *
 * Android does not allow fully silent APK installs: the user must grant
 * "Install unknown apps" once and confirm the install prompt. Everything else
 * (checking, downloading, launching the installer) happens in the app.
 */
object Updater {
    private const val RELEASES_API =
        "https://api.github.com/repos/AkshaySalve1995/Rensa/releases/latest"

    data class Release(val tag: String, val apkUrl: String, val notes: String)

    /** Pure version compare for unit tests: "v0.2" is newer than "0.1". */
    fun isNewer(latest: String, current: String): Boolean {
        fun parts(s: String) = s.trim().removePrefix("v").split(".").map {
            it.toIntOrNull() ?: 0
        }
        val a = parts(latest); val b = parts(current)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }; val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    fun check(onResult: (Release?) -> Unit) {
        Thread {
            val release = try {
                val conn = URL(RELEASES_API).openConnection() as HttpURLConnection
                conn.connectTimeout = 8_000; conn.readTimeout = 12_000
                conn.setRequestProperty("Accept", "application/vnd.github+json")
                conn.setRequestProperty("User-Agent", "Rensa-App/1.0")
                val raw = conn.inputStream.bufferedReader().use(BufferedReader::readText)
                conn.disconnect()
                val obj = JSONObject(raw)
                val tag = obj.optString("tag_name", "")
                val assets = obj.optJSONArray("assets")
                var apk = ""
                if (assets != null) for (i in 0 until assets.length()) {
                    val a = assets.getJSONObject(i)
                    val name = a.optString("name", "")
                    if (name.endsWith(".apk")) {
                        apk = a.optString("browser_download_url", "")
                        break
                    }
                }
                if (tag.isNotBlank() && apk.isNotBlank() &&
                    isNewer(tag, BuildConfig.VERSION_NAME))
                    Release(tag, apk, obj.optString("body", "")) else null
            } catch (e: Exception) { null }
            onResult(release)
        }.apply { isDaemon = true }.start()
    }

    /** Release notes for the Changelog screen and post-update "What's new". */
    fun changelog(limit: Int = 6, onResult: (String) -> Unit) {
        Thread {
            val text = try {
                val conn = URL("https://api.github.com/repos/AkshaySalve1995/Rensa/releases?per_page=$limit")
                    .openConnection() as HttpURLConnection
                conn.connectTimeout = 8_000; conn.readTimeout = 12_000
                conn.setRequestProperty("Accept", "application/vnd.github+json")
                conn.setRequestProperty("User-Agent", "Rensa-App/1.0")
                val raw = conn.inputStream.bufferedReader().use(BufferedReader::readText)
                conn.disconnect()
                val arr = org.json.JSONArray(raw)
                buildString {
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        append("● ").append(o.optString("tag_name", ""))
                            .append("  (").append(o.optString("published_at", "").take(10)).append(")\n")
                        val body = o.optString("body", "").trim()
                            .replace("\r", "").take(400)
                        append(if (body.isBlank()) "  No notes." else body.prependIndent("  ")).append("\n\n")
                    }
                }.ifBlank { "No releases published yet." }
            } catch (e: Exception) { "Changelog unavailable (offline)." }
            onResult(text)
        }.apply { isDaemon = true }.start()
    }

    fun canInstall(ctx: Context): Boolean =
        ctx.packageManager.canRequestPackageInstalls()

    fun openInstallPermission(ctx: Context) {
        val uri = Uri.parse("package:${ctx.packageName}")
        ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, uri))
    }

    fun downloadAndInstall(activity: Activity, url: String, onProgress: (Int) -> Unit = {}) {
        val manager = activity.getSystemService(android.app.NotificationManager::class.java)
        fun notify(progress: Int, done: Boolean) {
            val n = androidx.core.app.NotificationCompat.Builder(activity, "rensa_update")
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("Rensa update")
                .setContentText(if (done) "Download complete" else "Downloading APK… $progress%")
                .setProgress(100, progress, progress < 0)
                .setOngoing(!done)
                .setAutoCancel(done)
                .build()
            @Suppress("MissingPermission")
            manager.notify(9001, n)
        }
        Thread {
            try {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    manager.createNotificationChannel(android.app.NotificationChannel(
                        "rensa_update", "App updates",
                        android.app.NotificationManager.IMPORTANCE_LOW))
                }
                notify(0, false)
                val conn = URL(url).openConnection() as HttpURLConnection
                conn.connectTimeout = 10_000; conn.readTimeout = 30_000
                val total = conn.contentLength
                val file = File(activity.cacheDir, "rensa-update.apk")
                var bytes = 0L
                conn.inputStream.use { input ->
                    file.outputStream().use { output ->
                        val buf = ByteArray(8192)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            output.write(buf, 0, n)
                            bytes += n
                            val pct = if (total > 0) (bytes * 100 / total).toInt() else -1
                            onProgress(pct)
                            notify(pct, false)
                        }
                    }
                }
                conn.disconnect()
                notify(100, true)
                val uri = FileProvider.getUriForFile(
                    activity, "${activity.packageName}.fileprovider", file)
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                activity.runOnUiThread {
                    if (canInstall(activity)) {
                        activity.startActivity(intent)
                        manager.cancel(9001)
                    }
                    else {
                        Toast.makeText(activity,
                            "Allow Rensa to install unknown apps, then tap Update again",
                            Toast.LENGTH_LONG).show()
                        openInstallPermission(activity)
                    }
                }
            } catch (e: Exception) {
                activity.runOnUiThread {
                    Toast.makeText(activity, "Download failed: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.apply { isDaemon = true }.start()
    }
}
