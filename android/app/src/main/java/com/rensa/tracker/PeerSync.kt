package com.rensa.tracker

import android.content.Context
import android.graphics.Bitmap
import android.util.Base64
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URL
import java.net.URLEncoder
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
                    val addr: String, val port: Int, val salt: ByteArray,
                    val relay: String = "")

    fun removePeer(deviceId: String) {
        prefs.edit().remove(deviceId).apply()
    }

    fun peers(): List<Peer> = prefs.all.mapNotNull { (key, value) ->
        try {
            val o = JSONObject(value as String)
            Peer(key, o.getString("x_pub"), o.getString("ed_pub"), o.getString("addr"),
                o.getInt("port"), Identity.b64d(o.getString("salt")),
                o.optString("relay", ""))
        } catch (e: Exception) { null }
    }

    fun pair(qr: String, pin: String): Peer {
        val o = JSONObject(qr)
        require(o.optInt("v") == 1) { "unsupported pairing version" }
        // QRs from the app carry their own short PIN (Brave-style capability).
        // Desktop QRs use the ECDH-derived PIN instead.
        val embedded = o.optString("pin", "")
        val expected = if (embedded.isNotBlank()) embedded else identity.pinFor(o.getString("x_pub"))
        require(pin.trim() == expected) { "PIN mismatch - check the code shown on the other device" }
        val ids = listOf(identity.deviceId, o.getString("device_id")).sorted()
        val salt = Identity.sha256Bytes(ids.joinToString("|").toByteArray()).copyOfRange(0, 16)
        val peer = Peer(o.getString("device_id"), o.getString("x_pub"), o.getString("ed_pub"),
            o.getString("addr"), o.getInt("port"), salt, o.optString("relay", ""))
        prefs.edit().putString(peer.id, JSONObject().put("x_pub", peer.xPub)
            .put("ed_pub", peer.edPub).put("addr", peer.addr).put("port", peer.port)
            .put("salt", Identity.b64e(peer.salt))
            .put("relay", peer.relay).toString()).apply()
        return peer
    }

    private fun keyFor(peer: Peer): ByteArray = identity.deriveKey(peer.xPub, peer.salt)

    fun envelopeFor(peer: Peer): String {
        val key = keyFor(peer)
        val body = JSONObject().put("device_id", identity.deviceId)
            .put("to", peer.id)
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
            .put("to", peer.id)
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
        if (e.optString("to").isNotBlank() && obj.optString("to") != e.optString("to"))
            throw IllegalArgumentException("recipient mismatch")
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
        val response = try {
            conn.inputStream.bufferedReader().use(BufferedReader::readText)
        } catch (e: Exception) {
            val code = try { conn.responseCode } catch (_: Exception) { -1 }
            val detail = try {
                conn.errorStream?.bufferedReader()?.use { it.readText()?.take(200) } ?: ""
            } catch (_: Exception) { "" }
            throw Exception("HTTP $code ${detail.ifBlank { e.message ?: "sync failed" }}")
        }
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

    private fun animePage(idParam: String, qParam: String): String {
        val id = idParam.toIntOrNull()
            ?: (if (qParam.isNotBlank()) AniList.search(qParam, "auto").firstOrNull()?.id else null)
        val d = id?.let { AniList.detail(it) }
        if (d != null && id != null &&
            ctx.getSharedPreferences("rensa_settings", android.content.Context.MODE_PRIVATE)
                .getBoolean("auto_add", false)) {
            LibraryDb(ctx).use { db ->
                if (db.entry(id.toString()) == null)
                    db.put(Entry(id.toString(), d.media.title, "watching", 0,
                        d.media.episodes, d.media.cover))
            }
        }
        if (d == null) return """
            <html><body style="font-family:system-ui;background:#0e1117;color:#e8edf7;padding:24px">
            <a href="/">← Back</a><h2>Anime not found</h2></body></html>""".trimIndent()
        val m = d.media
        fun songLinks(label: String, items: List<String>) = if (items.isEmpty()) "" else
            "<h3>$label</h3>" + items.joinToString("<br>") { song ->
                val q = URLEncoder.encode(song, "UTF-8")
                "<span>${esc(song)}</span> " +
                "<a style='color:#7c5cff' href='https://www.youtube.com/results?search_query=$q'>[YouTube]</a> " +
                "<a style='color:#1ed760' href='https://open.spotify.com/search/$q'>[Spotify]</a>"
            }
        val seasonCards = if (d.seasons.isEmpty()) "" else d.seasons.joinToString("") { s ->
            "<a style='color:#7c5cff;display:block' href='/anime?id=${s.id}'>${esc(s.title)} (${s.year})</a>"
        }
        val relatedCards = d.related.take(8).joinToString("") { r ->
            "<a style='color:#7c5cff;display:block' href='/anime?id=${r.id}'>${esc(r.title)}</a>"
        }
        val episodes = if (d.episodeTitles.isEmpty()) "" else
            "<h3>Episodes</h3><ol>" + d.episodeTitles.take(30).map { "<li>${esc(it)}</li>" }.joinToString("") + "</ol>"
        return """
        <html><head><meta name="viewport" content="width=device-width,initial-scale=1"><title>${esc(m.title)}</title></head>
        <body style="font-family:system-ui;background:#0e1117;color:#e8edf7;margin:0">
        ${if (m.banner.isNotBlank()) "<img src='${esc(m.banner)}' style='width:100%;height:170px;object-fit:cover'>" else ""}
        <div style="padding:20px">
        <a href="/">← Back to library</a>
        <h1 style="color:#7c5cff">${esc(m.title)}</h1>
        <p>${esc(listOfNotNull(
            if (m.year > 0) m.year.toString() else null,
            m.status.ifBlank { null },
            if (m.episodes > 0) "${m.episodes} episodes" else null,
            if (d.studio.isNotBlank()) d.studio else null,
            if (m.score > 0) "★ ${m.score / 10f}" else null
        ).joinToString(" · "))}</p>
        ${if (d.releaseDate.isNotBlank()) "<p>Released: ${esc(d.releaseDate)}</p>" else ""}
        ${if (d.trailerUrl.isNotBlank()) "<p><a style='color:#7c5cff' href='${esc(d.trailerUrl)}'>▶ Watch trailer</a></p>" else ""}
        <p>${esc(m.description.ifBlank { "No synopsis available." })}</p>
        <p style="color:#93a2bf">${esc(m.genres)}</p>
        ${songLinks("Opening", d.openings)}${songLinks("Ending", d.endings)}
        <h3>Voice actors</h3>
        <div style="display:flex;flex-wrap:wrap;gap:12px">
        ${d.cast.joinToString("") { va ->
            val url = va.staffUrl.ifBlank {
                "https://anilist.co/search/staff?q=" + URLEncoder.encode(va.actor, "UTF-8")
            }
            "<a href='$url' style='color:#7c5cff;text-decoration:none;width:110px'>" +
            (if (va.image.isNotBlank()) "<img src='${esc(va.image)}' style='width:90px;height:90px;object-fit:cover;border-radius:8px'><br>" else "") +
            "<b>${esc(va.actor.ifBlank { va.character })}</b><br><small>${esc(va.character)}</small></a>"
        }}
        </div>
        ${d.cast.filter { it.bio.isNotBlank() }.take(3).joinToString("") {
            "<p style='color:#93a2bf'>${esc(it.actor)}: ${esc(it.bio)}</p>"
        }}
        $episodes
        <h3>Seasons</h3>$seasonCards
        <h3>Related</h3>$relatedCards
        </div></body></html>
        """.trimIndent()
    }

    private fun dashboard(): String {
        val entries = LibraryDb(ctx).use { it.all() }
        fun statusOptions(current: String) = listOf("watching", "watch_later", "upcoming", "watched")
            .joinToString("") { s -> "<option value='$s' ${if (s == current) "selected" else ""}>$s</option>" }
        val rows = if (entries.isEmpty()) "<li>No entries yet</li>" else entries.joinToString("\n") {
            val e = it
            val link = "/anime?" + (e.animeId.toIntOrNull()?.let { id -> "id=$id" }
                ?: "q=${URLEncoder.encode(e.title, "UTF-8")}")
            val cover = if (e.cover.isNotBlank())
                "<img src='${esc(e.cover)}' style='width:48px;height:64px;object-fit:cover;border-radius:6px'>"
            else "<div style='width:48px;height:64px;background:#253047;border-radius:6px'></div>"
            val pill = when (e.status) {
                "watching" -> "#7c5cff"; "watched" -> "#3ddc97"; "upcoming" -> "#ffb020"; else -> "#93a2bf"
            }
            "<li style='display:flex;gap:12px;align-items:center;margin:10px 0;background:#161b26;padding:10px;border-radius:12px'>" +
            cover + "<div style='flex:1'><a style='color:#fff;text-decoration:none;font-weight:600' href='$link'>${esc(e.title)}</a>" +
            "<br><span style='font-size:11px;color:$pill'>● ${e.status.replace('_', ' ')}</span> " +
            "<span style='color:#93a2bf;font-size:12px'>ep ${e.progress}/${e.total}</span></div>" +
            "<form method='post' action='/move' style='display:flex;gap:4px;align-items:center'>" +
            "<input type='hidden' name='id' value='${esc(e.animeId)}'>" +
            "<select name='status' style='padding:4px'>${statusOptions(e.status)}</select>" +
            "<button style='padding:4px 8px'>Move</button></form>" +
            "<form method='post' action='/delete' style='display:inline'><input type='hidden' name='id' value='${esc(e.animeId)}'>" +
            "<button class='danger' style='padding:4px 8px'>Del</button></form></li>"
        }
        val wm = ctx.getSystemService(android.content.Context.WIFI_SERVICE) as android.net.wifi.WifiManager
        val ip = android.text.format.Formatter.formatIpAddress(wm.connectionInfo.ipAddress)
        val pin = Identity.pairingPin(ctx)
        val qr = identity.qrPayload(ip, BuildConfig.SYNC_PORT, pin, Identity.relaySecret(ctx))
        val provider = ctx.getSharedPreferences("rensa_search", Context.MODE_PRIVATE)
            .getString("provider", "auto") ?: "auto"
        val peerList = peers()
        val peersText = if (peerList.isEmpty()) "none" else peerList.joinToString(", ") { esc(it.id) }
        val deviceRows = if (peerList.isEmpty()) "<li>No paired devices</li>" else
            peerList.joinToString("\n") { p ->
                "<li>${esc(p.id)} · ${esc(p.addr)}:${p.port} " +
                "<form method='post' action='/forget' style='display:inline'><input type='hidden' name='id' value='${esc(p.id)}'>" +
                "<button class='danger' style='padding:3px 8px'>Forget</button></form></li>"
            }
        return """
<html><head><meta name="viewport" content="width=device-width,initial-scale=1"><title>Rensa</title>
<style>
 body{font-family:system-ui;background:#0e1117;color:#e8edf7;margin:0;padding:20px}
 h1{color:#7c5cff;font-size:22px;margin:0 0 14px} h2{font-size:16px;margin:18px 0 8px}
 .tabs{display:flex;gap:6px;margin-bottom:16px;flex-wrap:wrap}
 .tabs button{padding:8px 14px;background:#161b26;color:#93a2bf;border:1px solid #253047;border-radius:18px;cursor:pointer}
 .tabs button.on{background:#7c5cff;color:#fff;border-color:#7c5cff}
 .pane{display:none} .pane.on{display:block}
 input,textarea,select{padding:8px;background:#161b26;color:#fff;border:1px solid #253047;border-radius:6px;max-width:100%}
 textarea{width:100%;min-height:70px}
 button{padding:8px 14px;background:#7c5cff;color:#fff;border:0;border-radius:6px;cursor:pointer}
 button.danger{background:#e5484d} button.good{background:#3ddc97;color:#000}
 #suggest button{display:block;width:100%;text-align:left;background:#161b26;border:1px solid #253047;margin:3px 0}
 code{color:#93a2bf}
</style></head><body>
<h1>🎌 Rensa · ${esc(identity.name)}</h1>
<div class="tabs">
 <button class="on" onclick="tab('library',this)">Library</button>
 <button onclick="tab('add',this)">Add</button>
 <button onclick="tab('pair',this)">Pair</button>
 <button onclick="tab('tools',this)">Tools</button>
</div>

<div id="library" class="pane on">
 <form method="post" action="/sync"><button class="good">Sync now</button></form>
 <p>Paired devices: $peersText</p>
 <h2>Watch list</h2><ul>$rows</ul>
</div>

<div id="add" class="pane">
 <h2>Find an anime</h2>
 <p style="color:#93a2bf">Type a title, pick a result, then choose a list.</p>
 <input id="aq" placeholder="Search anime (AniList / Kitsu)" oninput="doSearch()" style="width:100%">
 <div id="suggest"></div>
 <form method="post" action="/add">
  <input id="aid" name="id" type="hidden"><input id="atitle" name="title" type="hidden">
  <input id="acover" name="cover" type="hidden"><input id="atotal" name="total" type="hidden">
  <div id="chosen" style="color:#93a2bf;margin:8px 0">No title selected yet</div>
  <select name="status"><option>watch_later</option><option>watching</option><option>upcoming</option><option>watched</option></select>
  <button>Add</button>
 </form>
 <h2>Add by URL / ID</h2>
 <form method="post" action="/urladd">
  <input name="url" placeholder="AniList / Kitsu / Miruro URL or ID" style="width:60%"><button>Add</button>
 </form>
 <h2>Search provider</h2>
 <form method="post" action="/provider">
  <select name="provider">
   <option value="auto" ${if (provider == "auto") "selected" else ""}>Auto (AniList → Kitsu)</option>
   <option value="anilist" ${if (provider == "anilist") "selected" else ""}>AniList only</option>
   <option value="kitsu" ${if (provider == "kitsu") "selected" else ""}>Kitsu only</option>
  </select><button>Save</button>
 </form>
</div>

<div id="pair" class="pane">
 <h2>My QR</h2>
 <p>Pairing PIN: <b style="color:#7c5cff;font-size:20px">$pin</b></p>
 <p>URL: <code>http://$ip:${BuildConfig.SYNC_PORT}/</code></p>
 <img src="/qr.png" alt="Pairing QR" style="background:#fff;padding:8px;border-radius:8px;max-width:240px">
 <textarea readonly>${esc(qr)}</textarea>
 <h2>Pair another device</h2>
 <form method="post" action="/pair">
  <input name="qr" placeholder="Other device QR JSON" style="width:100%">
  <input name="pin" placeholder="6-digit PIN (auto from QR)" maxlength="6">
  <button>Pair</button>
 </form>
 <h2>Manage devices</h2><ul>$deviceRows</ul>
</div>

<div id="tools" class="pane">
 <h2>Backup</h2>
 <form method="post" action="/backup">
  <input name="pass" value="rensa-local"><button>Download encrypted backup</button>
 </form>
 <h2>Restore</h2>
 <form method="post" action="/restore">
  <textarea name="data" placeholder="Paste backup JSON"></textarea>
  <input name="pass" value="rensa-local"><button>Restore</button>
 </form>
 <h2>Cross-network sync</h2>
 <p style="color:#93a2bf">Pairing shares a relay key. Sync now also publishes through an encrypted
 TLS relay, so devices can sync on different networks. Keep the app open on both devices.</p>
</div>

<script>
function tab(name,btn){
 document.querySelectorAll('.pane').forEach(function(p){p.classList.remove('on')});
 document.querySelectorAll('.tabs button').forEach(function(b){b.classList.remove('on')});
 document.getElementById(name).classList.add('on'); btn.classList.add('on');
}
var timer=null;
var searchItems=[];
function eh(s){return String(s==null?'':s).replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;')}
function doSearch(){
 clearTimeout(timer);
 var text=document.getElementById('aq').value;
 var box=document.getElementById('suggest');
 if(text.length<2){box.innerHTML='';return}
 timer=setTimeout(async function(){
  try{
   var r=await fetch('/search?q='+encodeURIComponent(text)); if(!r.ok)return;
   var items=await r.json(); searchItems=items; var html='';
   for(var i=0;i<items.length;i++){
    var x=items[i];
    html+='<button type="button" data-i="'+i+'">'+eh(x.title)+' ('+eh(x.year)+') · '+eh(x.source)+'</button>';
   }
   box.innerHTML=html;
   box.querySelectorAll('button').forEach(function(b){
    b.onclick=function(){pick(searchItems[parseInt(b.getAttribute('data-i'),10)])};
   });
  }catch(e){box.innerHTML='Search failed'}
 },300)
}
function pick(x){
 document.getElementById('aid').value=x.id;
 document.getElementById('atitle').value=x.title;
 document.getElementById('atotal').value=x.total;
 document.getElementById('acover').value=x.cover;
 document.getElementById('chosen').textContent='Selected: '+x.title+' ('+x.source+')';
 document.getElementById('suggest').innerHTML='';
 document.getElementById('aq').value=x.title;
}
</script>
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
                            fun respondJson(code: Int, payload: String) {
                                val bytes = payload.toByteArray()
                                out.write("HTTP/1.1 $code\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray() + bytes)
                            }

                            if (method == "GET" && path.startsWith("/anime?")) {
                                if (!loggedIn(headers)) { respond(403, "Not logged in"); return@Thread }
                                val query = path.substringAfter("?")
                                val id = query.split("&").firstOrNull { it.startsWith("id=") }
                                    ?.removePrefix("id=") ?: ""
                                val q = query.split("&").firstOrNull { it.startsWith("q=") }
                                    ?.removePrefix("q=")?.let {
                                        java.net.URLDecoder.decode(it, "UTF-8")
                                    } ?: ""
                                respond(200, animePage(id, q))
                            } else if (method == "GET" && path == "/qr.png") {
                                if (!loggedIn(headers)) { respond(403, "Not logged in"); return@Thread }
                                val wm = ctx.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager
                                val ip = android.text.format.Formatter.formatIpAddress(wm.connectionInfo.ipAddress)
                                val payload = identity.qrPayload(ip, BuildConfig.SYNC_PORT,
                                    Identity.pairingPin(ctx), Identity.relaySecret(ctx))
                                val matrix = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, 360, 360)
                                val bmp = Bitmap.createBitmap(360, 360, Bitmap.Config.ARGB_8888)
                                for (x in 0 until 360) for (y in 0 until 360)
                                    bmp.setPixel(x, y, if (matrix[x, y]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt())
                                val png = java.io.ByteArrayOutputStream()
                                bmp.compress(Bitmap.CompressFormat.PNG, 100, png)
                                val bytes = png.toByteArray()
                                out.write("HTTP/1.1 200 OK\r\nContent-Type: image/png\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray() + bytes)
                            } else if (method == "GET" && path.startsWith("/search?")) {
                                if (!loggedIn(headers)) { respondJson(403, "[]"); return@Thread }
                                val query = try {
                                    java.net.URLDecoder.decode(path.substringAfter("q="), "UTF-8")
                                } catch (e: Exception) { "" }
                                val provider = ctx.getSharedPreferences("rensa_search", Context.MODE_PRIVATE)
                                    .getString("provider", "auto") ?: "auto"
                                val results = AniList.search(query, provider).take(8)
                                val arr = org.json.JSONArray()
                                for (r in results) arr.put(org.json.JSONObject()
                                    .put("id", r.id).put("title", r.title).put("year", r.year)
                                    .put("total", r.episodes).put("cover", r.cover)
                                    .put("source", r.source))
                                respondJson(200, arr.toString())
                            } else if (method == "GET" && path == "/") {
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
                                        "/delete" -> {
                                            val d = form(body)
                                            LibraryDb(ctx).use { it.delete(d["id"] ?: "") }
                                            respond(303, "", "Location: /\r\n")
                                            return@Thread
                                        }
                                        "/forget" -> {
                                            val d = form(body)
                                            removePeer(d["id"] ?: "")
                                            respond(303, "", "Location: /\r\n")
                                            return@Thread
                                        }
                                        "/provider" -> {
                                            val d = form(body)
                                            ctx.getSharedPreferences("rensa_search", Context.MODE_PRIVATE)
                                                .edit().putString("provider", d["provider"] ?: "auto").apply()
                                            respond(303, "", "Location: /\r\n")
                                            return@Thread
                                        }
                                        "/restore" -> {
                                            val d = form(body)
                                            val n = Backup(ctx).import(
                                                (d["data"] ?: "").toByteArray(Charsets.UTF_8),
                                                d["pass"] ?: "rensa-local")
                                            respond(303, "", "Location: /\r\n")
                                            return@Thread
                                        }
                                        "/backup" -> {
                                            val d = form(body)
                                            val bytes = Backup(ctx).export(d["pass"] ?: "rensa-local")
                                            out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Disposition: attachment; filename=\"rensa-backup.json\"\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray() + bytes)
                                            return@Thread
                                        }
                                        "/urladd" -> {
                                            val d = form(body)
                                            val text = (d["url"] ?: "").trim()
                                            val anilistId = Regex("anilist\\.co/anime/(\\d+)").find(text)
                                                ?.groupValues?.get(1)?.toIntOrNull()
                                                ?: if (text.matches(Regex("\\d+"))) text.toInt() else null
                                            val added = when {
                                                anilistId != null -> {
                                                    val m = AniList.detail(anilistId)?.media
                                                    if (m != null) {
                                                        LibraryDb(ctx).use { db ->
                                                            db.put(Entry(m.id.toString(), m.title, "watch_later", 0, m.episodes, m.cover))
                                                        }; m.title
                                                    } else ""
                                                }
                                                text.contains("kitsu.io/anime/") -> {
                                                    val id = Regex("kitsu\\.io/anime/(\\d+)").find(text)
                                                        ?.groupValues?.get(1)?.toIntOrNull()
                                                    val m = id?.let { AniList.kitsuById(it) }
                                                    if (m != null) {
                                                        LibraryDb(ctx).use { db ->
                                                            db.put(Entry("kitsu-${m.id}", m.title, "watch_later", 0, m.episodes, m.cover))
                                                        }; m.title
                                                    } else ""
                                                }
                                                Detector.fromShareUrl(text) != null -> {
                                                    val det = Detector.fromShareUrl(text)!!
                                                    LibraryDb(ctx).use { it.recordEpisode(det.identifier, det.title, det.episode, "share") }
                                                    det.title
                                                }
                                                else -> ""
                                            }
                                            if (added.isBlank()) "Could not read that URL" else "Added $added"
                                        }
                                        "/move" -> {
                                            val f = form(body)
                                            val entry = LibraryDb(ctx).use { db ->
                                                db.all().firstOrNull { it.animeId == f["id"] }
                                            }
                                            if (entry != null && f["status"] in setOf(
                                                    "watching", "watch_later", "upcoming", "watched")) {
                                                entry.status = f["status"]!!
                                                LibraryDb(ctx).use { it.put(entry) }
                                            }
                                            respond(303, "", "Location: /\r\n")
                                            return@Thread
                                        }
                                        "/sync" -> if (peers().isEmpty())
                                            "No paired devices. Use My QR / Scan QR in the app first."
                                        else "Sync: ${syncAll()}"
                                        "/add" -> {
                                            val f = form(body)
                                            var id = f["id"]?.trim().orEmpty()
                                            val title = f["title"]?.trim().orEmpty()
                                            if (id.isBlank() && title.isNotBlank())
                                                id = "web-" + Integer.toUnsignedString(title.hashCode())
                                            if (title.isBlank()) throw IllegalArgumentException("Select an anime first")
                                            if (id.isBlank()) id = "web-" + Integer.toUnsignedString(title.hashCode())
                                            LibraryDb(ctx).use { db ->
                                                db.put(Entry(id, title,
                                                    f["status"] ?: "watch_later", 0,
                                                    f["total"]?.toIntOrNull() ?: 0,
                                                    f["cover"] ?: ""))
                                            }
                                            "Added $title"
                                        }
                                        else -> "Unknown action"
                                    }
                                    respond(200, "<html><body style='font-family:system-ui;background:#0e1117;color:#e8edf7;padding:24px'><a href='/'>← Back</a><pre>$message</pre></body></html>")
                                } catch (e: Exception) {
                                    respond(400, "Error: ${esc(e.message ?: "failed")}")
                                }
                            } else if (path == "/rensa/v1/sync") {
                                try {
                                    receive(body)
                                    val kid = JSONObject(body).getString("kid")
                                    val reply = envelopeFor(peers().first { it.id == kid })
                                    val bytes = reply.toByteArray()
                                    out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\n\r\n".toByteArray() + bytes)
                                } catch (e: Exception) {
                                    val msg = "Sync rejected: ${e.message ?: "failed"}"
                                    val b = msg.toByteArray()
                                    out.write("HTTP/1.1 400 Bad Request\r\nContent-Type: text/plain\r\nContent-Length: ${b.size}\r\nConnection: close\r\n\r\n".toByteArray() + b)
                                }
                            } else respond(404, "Not found")
                        } catch (e: Exception) {
                            val msg = ("Request failed: ${e.message ?: "bad request"}").toByteArray()
                            try { socket.getOutputStream().write("HTTP/1.1 400 Bad Request\r\nContent-Type: text/plain\r\nContent-Length: ${msg.size}\r\nConnection: close\r\n\r\n".toByteArray() + msg) } catch (_: Exception) {}
                        } finally { try { socket.close() } catch (_: Exception) {} }
                    }.start()
                } catch (e: Exception) { break }
            }
        }.apply { isDaemon = true }.start()
        return server
    }
}
