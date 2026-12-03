package com.rensa.tracker

import android.content.Context
import android.util.Base64
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URL
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Account-free, end-to-end encrypted device-to-device sync. */
class PeerSync(private val ctx: Context, private val identity: Identity) {
    private val prefs = ctx.getSharedPreferences("rensa_peers", Context.MODE_PRIVATE)
    private val seen = ConcurrentHashMap<String, Long>()

    data class Peer(val id: String, val xPub: String, val edPub: String,
                    val addr: String, val port: Int, val salt: ByteArray)

    fun removePeer(deviceId: String) {
        prefs.edit().remove(deviceId).apply()
    }

    fun peers(): List<Peer> = prefs.all.mapNotNull { (key, value) ->
        try {
            val o = JSONObject(value as String)
            Peer(key, o.getString("x_pub"), o.getString("ed_pub"), o.getString("addr"),
                o.getInt("port"), Identity.b64d(o.getString("salt")))
        } catch (e: Exception) { null }
    }

    fun pair(qr: String, pin: String): Peer {
        val o = JSONObject(qr)
        require(o.optInt("v") == 1) { "unsupported pairing version" }
        val expected = identity.pinFor(o.getString("x_pub"))
        require(pin.trim() == expected) { "PIN mismatch - possible MITM" }
        val ids = listOf(identity.deviceId, o.getString("device_id")).sorted()
        val salt = Identity.sha256Bytes(ids.joinToString("|").toByteArray()).copyOfRange(0, 16)
        val peer = Peer(o.getString("device_id"), o.getString("x_pub"), o.getString("ed_pub"),
            o.getString("addr"), o.getInt("port"), salt)
        prefs.edit().putString(peer.id, JSONObject().put("x_pub", peer.xPub)
            .put("ed_pub", peer.edPub).put("addr", peer.addr).put("port", peer.port)
            .put("salt", Identity.b64e(peer.salt)).toString()).apply()
        return peer
    }

    private fun keyFor(peer: Peer): ByteArray = identity.deriveKey(peer.xPub, peer.salt)

    fun envelopeFor(peer: Peer): String {
        val key = keyFor(peer)
        val body = JSONObject().put("device_id", identity.deviceId)
            .put("ts", System.currentTimeMillis() / 1000)
            .put("nonce", java.util.UUID.randomUUID().toString().replace("-", ""))
            .put("payload", LibraryDb(ctx).use { it.snapshot() }).toString().toByteArray()
        val aad = identity.deviceId.toByteArray() + "|".toByteArray() + peer.salt
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        cipher.updateAAD(aad)
        val ct = cipher.doFinal(body)
        val iv = cipher.iv
        return JSONObject().put("kid", identity.deviceId)
            .put("sig", Identity.b64e(identity.sign(body)))
            .put("ed_pub", identity.edPubB64)
            .put("aad", Identity.b64e(aad))
            .put("box", JSONObject().put("v", 1).put("n", Identity.b64e(iv))
                .put("c", Identity.b64e(ct))).toString()
    }

    fun receive(envelope: String): Int {
        val e = JSONObject(envelope)
        val kid = e.getString("kid")
        val peer = peers().firstOrNull { it.id == kid } ?: throw IllegalArgumentException("unknown peer")
        if (e.getString("ed_pub") != peer.edPub) throw IllegalArgumentException("peer identity changed")
        val aad = Identity.b64d(e.getString("aad"))
        val key = keyFor(peer)
        val box = e.getJSONObject("box")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"),
            GCMParameterSpec(128, Identity.b64d(box.getString("n"))))
        cipher.updateAAD(aad)
        val body = cipher.doFinal(Identity.b64d(box.getString("c")))
        if (!identity.verify(peer.edPub, body, Identity.b64d(e.getString("sig"))))
            throw IllegalArgumentException("invalid signature")
        val obj = JSONObject(String(body, Charsets.UTF_8))
        if (obj.getString("device_id") != kid) throw IllegalArgumentException("device mismatch")
        val ts = obj.getLong("ts") * 1000
        if (System.currentTimeMillis() - ts > 300_000 || ts - System.currentTimeMillis() > 300_000)
            throw IllegalArgumentException("stale envelope")
        val nonce = obj.getString("nonce")
        if (seen.putIfAbsent(nonce, System.currentTimeMillis()) != null)
            throw IllegalArgumentException("replayed nonce")
        return LibraryDb(ctx).use { it.merge(obj.getJSONObject("payload")) }
    }

    fun syncWith(peer: Peer): Int {
        val body = envelopeFor(peer).toByteArray()
        val conn = URL("http://${peer.addr}:${peer.port}/rensa/v1/sync").openConnection() as HttpURLConnection
        conn.requestMethod = "POST"; conn.connectTimeout = 10_000; conn.readTimeout = 15_000
        conn.doOutput = true; conn.setRequestProperty("Content-Type", "application/json")
        conn.outputStream.use { it.write(body) }
        val response = conn.inputStream.bufferedReader().use(BufferedReader::readText)
        return receive(response)
    }

    fun syncAll(): Map<String, Any> = peers().associate { peer ->
        peer.id to (try { syncWith(peer) as Any } catch (e: Exception) { e.message ?: "error" })
    }

    // -- browser session (temporary TOTP login) ----------------------------- //
    private val sessions = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun form(body: String): Map<String, String> = body.split("&").mapNotNull { part ->
        val kv = part.split("=", limit = 2)
        if (kv.size == 2) java.net.URLDecoder.decode(kv[0], "UTF-8") to
            java.net.URLDecoder.decode(kv[1], "UTF-8") else null
    }.toMap()

    private fun loggedIn(headers: Map<String, String>): Boolean {
        val cookie = headers["cookie"] ?: return false
        val token = cookie.split(";").map { it.trim() }
            .firstOrNull { it.startsWith("rensa_session=") }
            ?.removePrefix("rensa_session=") ?: return false
        val expiry = sessions[token] ?: return false
        if (expiry < System.currentTimeMillis()) { sessions.remove(token); return false }
        return true
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;")
        .replace(">", "&gt;").replace("\"", "&quot;")

    private fun loginPage(error: String) = """
      <html><head><meta name="viewport" content="width=device-width,initial-scale=1">
      <title>Rensa login</title></head>
      <body style="font-family:system-ui;background:#0e1117;color:#e8edf7;margin:0;padding:32px">
      <h1 style="color:#7c5cff">Rensa</h1><h2>Browser login</h2>
      <p>Enter the 6-digit code shown in the Rensa app (tap <b>WEB CODE</b>).
      It changes every 30 seconds.</p>
      ${if (error.isNotBlank()) "<p style='color:#ff8a8a'>$error</p>" else ""}
      <form method="post" action="/login">
      <input name="code" maxlength="6" inputmode="numeric" placeholder="000000"
        style="font-size:24px;padding:10px;width:180px;background:#161b26;color:#fff;border:1px solid #253047;border-radius:8px">
      <button style="padding:12px 20px;background:#7c5cff;color:#fff;border:0;border-radius:8px">Log in</button>
      </form></body></html>
    """.trimIndent()

    private fun dashboard(): String {
        val entries = LibraryDb(ctx).use { it.all() }
        val rows = if (entries.isEmpty()) "<li>No entries yet</li>" else entries.joinToString("\n") {
            "<li><b>${esc(it.title)}</b> — ${esc(it.status)} · ep ${it.progress}/${it.total}</li>"
        }
        val wm = ctx.getSystemService(android.content.Context.WIFI_SERVICE) as android.net.wifi.WifiManager
        val ip = android.text.format.Formatter.formatIpAddress(wm.connectionInfo.ipAddress)
        val qr = identity.qrPayload(ip, BuildConfig.SYNC_PORT)
        val peers = peers().joinToString(", ") { esc(it.id) }
        return """
        <html><head><meta name="viewport" content="width=device-width,initial-scale=1">
        <title>Rensa</title></head>
        <body style="font-family:system-ui;background:#0e1117;color:#e8edf7;margin:0;padding:24px">
        <h1 style="color:#7c5cff">Rensa · ${esc(identity.name)}</h1>
        <p>Paired devices: $peers</p>
        <h2>My QR (copy to a second device)</h2>
        <textarea readonly rows="3" style="width:100%;background:#161b26;color:#93a2bf;border:1px solid #253047">${esc(qr)}</textarea>
        <h2>Pair another device</h2>
        <form method="post" action="/pair">
          <input name="qr" placeholder="Other device QR JSON" style="width:100%;padding:8px;background:#161b26;color:#fff;border:1px solid #253047">
          <input name="pin" placeholder="6-digit PIN" maxlength="6" style="padding:8px;background:#161b26;color:#fff;border:1px solid #253047">
          <button style="padding:8px 16px;background:#7c5cff;color:#fff;border:0">Pair</button>
        </form>
        <h2>Add anime</h2>
        <form method="post" action="/add">
          <input name="id" placeholder="ID or title" style="padding:8px;background:#161b26;color:#fff;border:1px solid #253047">
          <input name="title" placeholder="Title" style="padding:8px;background:#161b26;color:#fff;border:1px solid #253047">
          <select name="status" style="padding:8px;background:#161b26;color:#fff;border:1px solid #253047">
            <option>watch_later</option><option>watching</option><option>upcoming</option>
            <option>watched</option><option>completed</option>
          </select>
          <button style="padding:8px 16px;background:#7c5cff;color:#fff;border:0">Add</button>
        </form>
        <form method="post" action="/sync" style="margin:16px 0">
          <button style="padding:10px 18px;background:#3ddc97;color:#000;border:0;border-radius:6px">Sync now</button>
        </form>
        <h2>Library</h2><ul>$rows</ul>
        </body></html>
        """.trimIndent()
    }

    /** Tiny HTTP server: encrypted device sync + TOTP-protected browser UI. */
    fun startServer(port: Int): ServerSocket {
        val server = ServerSocket()
        server.reuseAddress = true
        server.bind(InetSocketAddress(port))
        Thread {
            while (!server.isClosed) {
                try {
                    val socket = server.accept()
                    Thread {
                        try {
                            val reader = socket.getInputStream().bufferedReader()
                            val request = reader.readLine() ?: ""
                            val method = request.substringBefore(" ")
                            val path = request.split(" ").getOrNull(1) ?: "/"
                            val headers = mutableMapOf<String, String>()
                            var length = 0
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                                val idx = line.indexOf(':')
                                if (idx > 0) headers[line.substring(0, idx).lowercase()] =
                                    line.substring(idx + 1).trim()
                                if (line.lowercase().startsWith("content-length:"))
                                    length = line.substringAfter(":").trim().toIntOrNull() ?: 0
                            }
                            val buffer = CharArray(length.coerceAtMost(1_000_000))
                            var read = 0
                            while (read < buffer.size) {
                                val n = reader.read(buffer, read, buffer.size - read)
                                if (n < 0) break
                                read += n
                            }
                            val body = String(buffer, 0, read)
                            val out = socket.getOutputStream()

                            fun respond(code: Int, payload: String, extra: String = "") {
                                val bytes = payload.toByteArray()
                                out.write("HTTP/1.1 $code\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${bytes.size}\r\n$extra Connection: close\r\n\r\n".toByteArray() + bytes)
                            }

                            if (method == "GET" && path == "/") {
                                respond(200, if (loggedIn(headers)) dashboard() else loginPage(""))
                            } else if (method == "POST" && path == "/login") {
                                val f = form(body)
                                if (Totp.verify(ctx, f["code"] ?: "")) {
                                    val token = java.util.UUID.randomUUID().toString().replace("-", "")
                                    sessions[token] = System.currentTimeMillis() + 30 * 60 * 1000
                                    respond(303, "", "Location: /\r\nSet-Cookie: rensa_session=$token; Path=/; HttpOnly\r\n")
                                } else respond(200, loginPage("Invalid or expired code."))
                            } else if (method == "POST" && path != "/rensa/v1/sync") {
                                if (!loggedIn(headers)) { respond(403, "Not logged in"); return@Thread }
                                try {
                                    val message = when (path) {
                                        "/pair" -> {
                                            val f = form(body)
                                            pair(f["qr"] ?: "", f["pin"] ?: "")
                                            "Paired"
                                        }
                                        "/sync" -> "Sync: ${syncAll()}"
                                        "/add" -> {
                                            val f = form(body)
                                            val title = f["title"]?.takeIf { it.isNotBlank() } ?: f["id"] ?: ""
                                            LibraryDb(ctx).use { db ->
                                                db.put(Entry(f["id"] ?: title, title,
                                                    f["status"] ?: "watch_later", 0, 0))
                                            }
                                            "Added"
                                        }
                                        else -> "Unknown action"
                                    }
                                    respond(200, "<html><body style='font-family:system-ui;background:#0e1117;color:#e8edf7;padding:24px'><a href='/'>← Back</a><pre>$message</pre></body></html>")
                                } catch (e: Exception) {
                                    respond(400, "Error: ${esc(e.message ?: "failed")}")
                                }
                            } else if (path == "/rensa/v1/sync") {
                                val applied = receive(body)
                                val kid = JSONObject(body).getString("kid")
                                val reply = envelopeFor(peers().first { it.id == kid })
                                val bytes = reply.toByteArray()
                                out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\n\r\n".toByteArray() + bytes)
                            } else respond(404, "Not found")
                        } catch (e: Exception) {
                            try { socket.getOutputStream().write("HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\n\r\n".toByteArray()) } catch (_: Exception) {}
                        } finally { try { socket.close() } catch (_: Exception) {} }
                    }.start()
                } catch (e: Exception) { break }
            }
        }.apply { isDaemon = true }.start()
        return server
    }
}
