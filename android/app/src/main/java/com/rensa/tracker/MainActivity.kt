package com.rensa.tracker

import android.content.Intent
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import androidx.drawerlayout.widget.DrawerLayout
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.HorizontalScrollView
import android.widget.ListView
import android.widget.Spinner
import android.widget.TextView
import com.bumptech.glide.Glide
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import org.json.JSONObject
import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder

/** Plain Views (no WebView, no Compose) to keep RAM minimal. */
class MainActivity : AppCompatActivity() {
    private lateinit var adapter: EntryAdapter
    private lateinit var sync: PeerSync
    private lateinit var relay: RelaySync
    private lateinit var discoverScroll: HorizontalScrollView
    private lateinit var discoverRow: LinearLayout
    private lateinit var upcomingBox: LinearLayout
    private lateinit var collectionRow: HorizontalScrollView
    private var currentCollection = ""
    private lateinit var accentButtons: MutableList<Button>
    private lateinit var listView: ListView
    private lateinit var drawerLayout: DrawerLayout
    private var currentAccent = 0xFF7C5CFF.toInt()
    private var dark = false
    private var bgColor = 0xFFFFFFFF.toInt()
    private var fgColor = 0xFF161B26.toInt()
    private val tabs = listOf("watching", "watch_later", "upcoming", "watched", "discover")
    private var currentTab = "watching"
    private var shown = mutableListOf<Entry>()
    private lateinit var tabButtons: List<Button>
    private var backupPass = "rensa-local"

    private val exportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri == null) return@registerForActivityResult
        try {
            contentResolver.openOutputStream(uri)?.use { it.write(Backup(this).export(backupPass)) }
            toast("Backup exported")
        } catch (e: Exception) { toast("Export failed: ${e.message}") }
    }
    private val scanLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK)
            result.data?.getStringExtra("qr")?.let { handleQr(it) }
    }

    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        try {
            val blob = contentResolver.openInputStream(uri)?.readBytes() ?: return@registerForActivityResult
            toast("Imported ${Backup(this).import(blob, backupPass)} entries")
            refresh()
        } catch (e: Exception) { toast("Import failed: ${e.message}") }
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    /** Show release notes on the first launch after an update. */
    private fun showWhatsNewIfUpdated() {
        val p = getSharedPreferences("rensa_settings", MODE_PRIVATE)
        val seen = p.getString("last_seen_version", "") ?: ""
        if (seen == BuildConfig.VERSION_NAME) return
        p.edit().putString("last_seen_version", BuildConfig.VERSION_NAME).apply()
        val box = TextView(this).apply {
            text = "Loading changelog…"; setTextColor(ThemeUtils.text(this@MainActivity))
            setPadding(4, 8, 4, 4)
        }
        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle("What's new in ${BuildConfig.VERSION_NAME}")
            .setView(box).setPositiveButton("OK", null).create()
        dialog.show()
        Updater.changelog { notes ->
            runOnUiThread {
                if (dialog.isShowing) box.text = notes
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ThemeUtils.apply(this)
        showWhatsNewIfUpdated()
        val identity = Identity.load(this)
        sync = PeerSync(this, identity)
        relay = RelaySync(this, identity, sync)
        relay.start()
        Totp.code(this) // initialize the temporary browser-login secret
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 2)
        EpisodeNotifier.schedule(this)
        Thread { EpisodeNotifier.checkNow(this) }.start()
        checkForUpdate(false)
        // Remove any blank entries created by older builds.
        LibraryDb(this).use { db ->
            db.all().filter { it.title.isBlank() || it.animeId.isBlank() }
                .forEach { db.delete(it.animeId) }
        }
        dark = ThemeUtils.dark(this)
        bgColor = ThemeUtils.bg(this)
        fgColor = ThemeUtils.text(this)
        drawerLayout = DrawerLayout(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(20, 20, 20, 20)
            setBackgroundColor(bgColor)
        }
        val sp = LinearLayout.LayoutParams(MATCH(), wrap())

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val hamburger = Button(this).apply { text = "☰"; layoutParams = LinearLayout.LayoutParams(wrap(), wrap()) }
        val appTitle = TextView(this).apply {
            text = "🎌 Rensa"; textSize = 20f; setTextColor(currentAccent)
            setPadding(14, 0, 0, 0)
        }
        hamburger.setOnClickListener { drawerLayout.openDrawer(Gravity.START) }
        topBar.addView(hamburger); topBar.addView(appTitle)
        root.addView(topBar, sp)

        val search = EditText(this).apply {
            hint = "Search anime by title (AniList)"; setTextColor(fgColor)
            setHintTextColor(if (dark) 0xFF93A2BF.toInt() else 0xFF777777.toInt())
        }
        val searchBtn = Button(this).apply { text = "Search AniList" }
        val tabRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tabButtons = tabs.map { key ->
            Button(this).apply {
                text = key.replace('_', ' ').uppercase()
                layoutParams = LinearLayout.LayoutParams(0, wrap(), 1f)
                setOnClickListener { currentTab = key; refresh(); updateTabStyles(tabButtons) }
            }
        }
        tabButtons.forEach { tabRow.addView(it) }

        val chipBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            id = R.id.collectionChips
        }
        collectionRow = HorizontalScrollView(this).apply {
            visibility = View.GONE
            addView(chipBox)
        }
        val chips = listOf("", "on_hold", "might_watch", "next_week", "next_month")
        chips.forEach { c ->
            chipBox.addView(Button(this).apply {
                text = if (c.isEmpty()) "All" else c.replace('_', ' ').uppercase()
                textSize = 10f
                setOnClickListener { currentCollection = c; refresh() }
            })
        }

        listView = ListView(this)
        adapter = EntryAdapter()
        listView.adapter = adapter
        listView.onItemClickListener = AdapterView.OnItemClickListener { _, _, pos, _ ->
            if (pos in shown.indices) openEntry(shown[pos])
        }

        discoverRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(8, 8, 8, 8) }
        discoverScroll = HorizontalScrollView(this).apply { addView(discoverRow); visibility = View.GONE }
        upcomingBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; visibility = View.GONE
        }

        listOf(search, searchBtn, tabRow, collectionRow, listView, discoverScroll, upcomingBox).forEach {
            root.addView(it, when {
                it === listView || it === upcomingBox -> LinearLayout.LayoutParams(MATCH(), 0, 1f)
                else -> sp
            })
        }

        accentButtons = mutableListOf(searchBtn, hamburger)

        val drawerPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bgColor)
            setPadding(24, 60, 24, 24)
        }
        drawerPanel.addView(TextView(this).apply {
            text = "🎌 Rensa"; textSize = 22f; setTextColor(currentAccent)
            setPadding(8, 8, 8, 24)
        })
        val labels = arrayOf(
            "Sync now", "My QR", "Scan QR", "Invite QR", "Pair device (QR + PIN)",
            "Manage devices", "Web login code", "Theme", "Notifications",
            "Backup", "Restore", "Share APK", "Search provider", "Add by URL / ID",
            "Relay sync (any network)", "Check upcoming now", "Check for update", "About", "Changelog"
        )
        labels.forEachIndexed { index, label ->
            drawerPanel.addView(TextView(this).apply {
                text = label; textSize = 17f; setTextColor(fgColor)
                setPadding(10, 16, 10, 16)
                setOnClickListener { drawerLayout.closeDrawers(); runAction(index) }
            })
        }
        drawerLayout.addView(root, DrawerLayout.LayoutParams(MATCH(), MATCH()))
        drawerLayout.addView(drawerPanel, DrawerLayout.LayoutParams(780, MATCH(), Gravity.START))
        setContentView(drawerLayout)

        searchBtn.setOnClickListener {
            toast("Searching AniList...")
            Thread {
                val provider = getSharedPreferences("rensa_search", MODE_PRIVATE)
                    .getString("provider", "auto") ?: "auto"
                val results = AniList.search(search.text.toString(), provider)
                runOnUiThread {
                    if (results.isEmpty()) toast("No results / check internet")
                    else showSearchResults(results)
                }
            }.start()
        }

        intent?.data?.let { handleIncoming(it) }

        refresh()
        updateTabStyles(tabButtons)
        val accents = intArrayOf(0xFF7C5CFF.toInt(), 0xFFE5484D.toInt(),
            0xFF0096C7.toInt(), 0xFFF59F00.toInt())
        applyAccent(accents[getSharedPreferences("rensa_theme", MODE_PRIVATE)
            .getInt("accent", 0).coerceIn(0, 3)])
        try { sync.startServer(BuildConfig.SYNC_PORT) } catch (e: Exception) { /* port in use */ }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.data?.let { handleIncoming(it) }
    }

    private fun handleIncoming(uri: android.net.Uri) {
        if (uri.scheme == "rensa") {
            when (uri.host) {
                "relay" -> triggerRelay()
                "testupcoming" -> testUpcoming()
                "checkupdate" -> checkForUpdate(true)
                "anime" -> handleAnimeLink(uri)
                else -> handleQr(uri.toString())
            }
            return
        }
        if (uri.scheme == "https" && uri.host == "akshaysalve1995.github.io" &&
            uri.path?.startsWith("/Rensa/a/") == true) {
            val id = uri.getQueryParameter("id")?.toIntOrNull()
                ?: uri.lastPathSegment?.toIntOrNull()
            val title = uri.getQueryParameter("t") ?: ""
            if (id != null && id > 0) addSharedAnime(id, title) else toast("Invalid anime link")
        }
    }

    /** Shared anime link: confirm, add to Watch Later, then open its detail page. */
    private fun handleAnimeLink(uri: android.net.Uri) {
        val id = uri.getQueryParameter("id")?.toIntOrNull()
        val title = uri.getQueryParameter("t")?.trim().orEmpty()
        if (id == null || id <= 0) { toast("Invalid anime link"); return }
        addSharedAnime(id, title)
    }

    private fun addSharedAnime(id: Int, title: String) {
        val label = title.ifBlank { "this anime" }
        android.app.AlertDialog.Builder(this)
            .setTitle("Add to Watch Later?")
            .setMessage("Add \"$label\" to your Watch Later list?")
            .setPositiveButton("Add") { _, _ ->
                LibraryDb(this).use { db ->
                    if (db.entry(id.toString()) == null)
                        db.put(Entry(id.toString(), label, "watch_later", 0, 0, ""))
                }
                toast("Added $label to Watch Later")
                startActivity(Intent(this, DetailActivity::class.java).putExtra("id", id))
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun checkForUpdate(showIfNone: Boolean) {
        if (showIfNone) toast("Checking for updates...")
        Updater.check { release ->
            runOnUiThread {
                if (release == null) {
                    if (showIfNone) toast("You're on the latest version")
                    return@runOnUiThread
                }
                android.app.AlertDialog.Builder(this)
                    .setTitle("Update available: ${release.tag}")
                    .setMessage(release.notes.take(500).ifBlank { "A new APK is available." })
                    .setPositiveButton("Download & install") { _, _ ->
                        Updater.downloadAndInstall(this, release.apkUrl)
                    }
                    .setNegativeButton("Later", null).show()
            }
        }
    }

    /** Tell a desktop peer (no relay key) to register us back after a QR scan. */
    private fun pairBackDesktop(info: JSONObject) {
        if (info.optString("relay", "").isNotBlank()) return
        val addr = info.optString("addr", "")
        val port = info.optInt("port", 0)
        if (addr.isBlank() || port <= 0) return
        Thread {
            try {
                val wm = getSystemService(WIFI_SERVICE) as android.net.wifi.WifiManager
                val ip = android.text.format.Formatter.formatIpAddress(wm.connectionInfo.ipAddress)
                val mine = Identity.load(this@MainActivity).qrPayload(
                    ip, BuildConfig.SYNC_PORT, Identity.pairingPin(this@MainActivity),
                    Identity.relaySecret(this@MainActivity))
                val body = JSONObject().put("qr", mine)
                    .put("pin", Identity.pairingPin(this@MainActivity)).toString()
                val conn = java.net.URL("http://$addr:$port/rensa/v1/pairback").openConnection()
                    as java.net.HttpURLConnection
                conn.requestMethod = "POST"; conn.doOutput = true
                conn.connectTimeout = 5_000; conn.readTimeout = 5_000
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                android.util.Log.i("RensaPair", "pairback -> $addr:$port status ${conn.responseCode}")
            } catch (e: Exception) {
                android.util.Log.w("RensaPair", "pairback failed: ${e.message}")
            }
        }.apply { isDaemon = true }.start()
    }

    /** Demo hook: adds an Upcoming entry whose episode aired 1 minute ago. */
    private fun testUpcoming() {
        LibraryDb(this).use { db ->
            db.put(Entry("test-upcoming", "Test Upcoming Show", "upcoming", 4, 12,
                "", System.currentTimeMillis() / 1000 - 60, 5))
        }
        toast("Added test Upcoming entry - checking now")
        Thread { EpisodeNotifier.checkNow(this) }.start()
    }

    private fun triggerRelay() {
        Thread {
            val replies = relay.syncNow()
            runOnUiThread { toast("Relay replies: $replies"); refresh() }
        }.start()
    }

    private fun MATCH() = ViewGroup.LayoutParams.MATCH_PARENT
    private fun wrap() = ViewGroup.LayoutParams.WRAP_CONTENT

    private fun updateTabStyles(buttons: List<Button>) {
        buttons.forEachIndexed { i, b ->
            val active = i == tabs.indexOf(currentTab)
            b.setBackgroundColor(if (active) currentAccent else ThemeUtils.card(this))
            b.setTextColor(if (active) 0xFFFFFFFF.toInt() else fgColor)
        }
    }

    private fun refresh() {
        val isDiscover = currentTab == "discover"
        val isLater = currentTab == "watch_later"
        discoverScroll.visibility = if (isDiscover) View.VISIBLE else View.GONE
        upcomingBox.visibility = if (isDiscover) View.VISIBLE else View.GONE
        collectionRow.visibility = if (isLater) View.VISIBLE else View.GONE
        listView.visibility = if (isDiscover) View.GONE else View.VISIBLE
        adapter.notifyDataSetChanged()
        if (isDiscover) loadDiscover() else {
            shown = LibraryDb(this).use { it.all() }
                .filter {
                    val statusOk = if (currentTab == "watched")
                        it.status in setOf("watched", "completed")
                    else it.status == currentTab
                    statusOk && (!isLater || currentCollection.isEmpty() ||
                        it.collection == currentCollection)
                }.toMutableList()
            adapter.notifyDataSetChanged()
        }
    }

    private fun loadDiscover() {
        discoverRow.removeAllViews()
        discoverRow.addView(TextView(this).apply { text = "Loading trending…"; setTextColor(0xFF93A2BF.toInt()) })
        upcomingBox.removeAllViews()
        upcomingBox.addView(TextView(this).apply {
            text = "Airing this week (not in your list)"; textSize = 16f
            setTypeface(typeface, android.graphics.Typeface.BOLD); setTextColor(currentAccent)
            setPadding(8, 8, 8, 4)
        })
        Thread {
            val items = AniList.discover()
            runOnUiThread {
                discoverRow.removeAllViews()
                if (items.isEmpty()) discoverRow.addView(
                    TextView(this).apply { text = "No results (check internet)" })
                for (r in items) {
                    val card = layoutInflater.inflate(R.layout.item_poster, discoverRow, false)
                    card.findViewById<TextView>(R.id.label).apply {
                        text = r.title; setTextColor(fgColor)
                    }
                    if (r.cover.isNotBlank()) Glide.with(this).load(r.cover)
                        .into(card.findViewById<ImageView>(R.id.cover))
                    card.setOnClickListener {
                        startActivity(Intent(this, DetailActivity::class.java).putExtra("id", r.id))
                    }
                    discoverRow.addView(card)
                }
            }
        }.start()
        // Upcoming episodes this week, excluding anything already tracked locally.
        Thread {
            val upcoming = AniList.upcomingWeek()
            val libraryTitles = LibraryDb(this).use { db ->
                db.all().map { it.title.trim().lowercase() }.toSet()
            }
            val filtered = upcoming.filterNot { it.title.trim().lowercase() in libraryTitles }
            runOnUiThread { bindUpcoming(filtered) }
        }.apply { isDaemon = true }.start()
    }

    private fun bindUpcoming(items: List<AniResult>) {
        // Keep the header (first child), drop previous episode rows.
        while (upcomingBox.childCount > 1) upcomingBox.removeViewAt(upcomingBox.childCount - 1)
        if (items.isEmpty()) {
            upcomingBox.addView(TextView(this).apply {
                text = "Nothing new this week."; setTextColor(0xFF93A2BF.toInt())
                setPadding(8, 4, 8, 8)
            })
            return
        }
        val fmt = java.text.SimpleDateFormat("EEE, MMM d · h:mm a", java.util.Locale.getDefault())
        for (r in items) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(8, 6, 8, 6)
            }
            row.addView(TextView(this).apply {
                text = if (r.nextEpisode > 0) "Ep ${r.nextEpisode}" else "New"
                setTextColor(currentAccent); textSize = 13f
                layoutParams = LinearLayout.LayoutParams(wrap(), wrap())
            })
            val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            info.addView(TextView(this).apply {
                text = r.title; setTextColor(fgColor); textSize = 14f
                maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            })
            val whenText = if (r.airingAt > 0)
                fmt.format(java.util.Date(r.airingAt * 1000)) else "Time TBA"
            info.addView(TextView(this).apply {
                text = whenText; setTextColor(0xFF93A2BF.toInt()); textSize = 12f
            })
            row.addView(info, LinearLayout.LayoutParams(0, wrap(), 1f))
            row.setOnClickListener {
                startActivity(Intent(this, DetailActivity::class.java).putExtra("id", r.id))
            }
            upcomingBox.addView(row)
        }
    }

    inner class EntryAdapter : ArrayAdapter<String>(this, R.layout.item_entry) {
        private val coverCache = mutableMapOf<String, String>()
        override fun getCount() = shown.size
        override fun getItem(position: Int) = shown[position].title
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val v = convertView ?: layoutInflater.inflate(R.layout.item_entry, parent, false)
            val e = shown[position]
            v.findViewById<TextView>(R.id.label).apply {
                val now = if (e.status == "watching" && e.progress > 0) "● NOW WATCHING · " else ""
                text = now + "${e.title} · ${e.status.replace('_', ' ')} · ep ${e.progress}/${e.total}"
                setTextColor(fgColor)
                setOnClickListener { openEntry(e) }
            }
            val img = v.findViewById<ImageView>(R.id.cover)
            val cached = if (e.cover.isNotBlank()) e.cover else coverCache[e.animeId] ?: ""
            if (cached.isNotBlank()) {
                Glide.with(this@MainActivity).load(cached).into(img)
            } else {
                img.setImageResource(R.drawable.ic_launcher_foreground)
                if (!coverCache.containsKey(e.animeId)) {
                    coverCache[e.animeId] = "" // mark as loading / not found
                    Thread {
                        val url = AniList.search(e.title, "auto").firstOrNull()?.cover ?: ""
                        coverCache[e.animeId] = url
                        if (url.isNotBlank()) {
                            LibraryDb(this@MainActivity).use { db ->
                                db.all().firstOrNull { it.animeId == e.animeId }?.let { found ->
                                    found.cover = url
                                    db.put(found)
                                }
                            }
                        }
                        runOnUiThread { notifyDataSetChanged() }
                    }.start()
                }
            }
            v.findViewById<Button>(R.id.minus).setOnClickListener {
                LibraryDb(this@MainActivity).use { db ->
                    val undone = db.decrement(e.animeId)
                    toast(if (undone > 0) "Unmarked episode $undone" else "Nothing to undo")
                }
                refresh()
            }
            v.findViewById<Button>(R.id.plus).setOnClickListener {
                val next = e.progress + 1
                if (next <= (if (e.total > 0) e.total else 100000)) {
                    LibraryDb(this@MainActivity).use { db ->
                        db.recordEpisode(e.animeId, e.title, next, "manual")
                    }
                    refresh()
                }
            }
            return v
        }
    }

    private fun showSearchResults(results: List<AniResult>) {
        val labels = results.map {
            "${it.title} (${it.year}) · ${it.episodes} eps · ${it.source}"
        }.toTypedArray()
        android.app.AlertDialog.Builder(this)
            .setTitle("Search results")
            .setItems(labels) { _, which ->
                val r = results[which]
                if (r.source == "anilist")
                    startActivity(Intent(this, DetailActivity::class.java).putExtra("id", r.id))
                else chooseList(r)
            }
            .show()
    }

    private fun chooseList(r: AniResult) {
        val options = arrayOf("Watching", "Watch Later", "Upcoming")
        android.app.AlertDialog.Builder(this).setTitle("Add ${r.title} to")
            .setItems(options) { _, which ->
                val status = listOf("watching", "watch_later", "upcoming")[which]
                val progress = if (status == "upcoming" && r.nextEpisode > 1) r.nextEpisode - 1 else 0
                val key = if (r.source == "kitsu") "kitsu-${r.id}" else r.id.toString()
                val entry = Entry(key, r.title, status, progress, r.episodes, r.cover,
                    if (status == "upcoming") r.airingAt else 0,
                    if (status == "upcoming") r.nextEpisode else 0)
                LibraryDb(this).use { it.put(entry) }
                currentTab = status
                refresh()
                toast("Added ${r.title} to $status")
            }.show()
    }

    private fun openEntry(e: Entry) {
        val id = e.animeId.toIntOrNull()
        if (id != null) {
            startActivity(Intent(this, DetailActivity::class.java).putExtra("id", id))
            return
        }
        toast("Opening ${e.title}...")
        Thread {
            val found = AniList.search(e.title.replace('-', ' '), "auto").firstOrNull()
            runOnUiThread {
                if (found != null) startActivity(Intent(this, DetailActivity::class.java)
                    .putExtra("id", found.id))
                else showEntryMenu(e)
            }
        }.apply { isDaemon = true }.start()
    }

    private fun showEntryMenu(e: Entry) {
        val actions = arrayOf("View details", "Move to another list", "Edit progress", "Delete")
        android.app.AlertDialog.Builder(this)
            .setTitle(e.title.ifBlank { "(untitled)" })
            .setMessage("${e.status.replace('_', ' ')} · episode ${e.progress}/${e.total}")
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> openEntry(e)
                    1 -> moveEntry(e)
                    2 -> editEntry(e)
                    3 -> { LibraryDb(this).use { it.delete(e.animeId) }; refresh() }
                }
            }.show()
    }

    private fun moveEntry(e: Entry) {
        val statuses = arrayOf("watching", "watch_later", "upcoming", "watched")
        android.app.AlertDialog.Builder(this).setTitle("Move ${e.title} to")
            .setSingleChoiceItems(statuses, statuses.indexOf(e.status).coerceAtLeast(0)) { dialog, which ->
                e.status = statuses[which]
                LibraryDb(this).use { it.put(e) }
                dialog.dismiss()
                refresh()
                toast("Moved to ${statuses[which].replace('_', ' ')}")
            }.show()
    }

    private fun editEntry(e: Entry) {
        val ep = EditText(this).apply { inputType = android.text.InputType.TYPE_CLASS_NUMBER; setText(e.progress.toString()) }
        val spinner = Spinner(this).apply {
            val statuses = listOf("watching", "watch_later", "upcoming", "watched", "completed", "paused", "dropped")
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_item, statuses)
                .also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            setSelection(statuses.indexOf(e.status).coerceAtLeast(0))
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(context).apply { text = "Episodes watched" })
            addView(ep); addView(spinner)
        }
        android.app.AlertDialog.Builder(this).setTitle("Edit ${e.title}")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                e.progress = ep.text.toString().toIntOrNull()?.coerceIn(0, 100_000) ?: e.progress
                e.status = spinner.selectedItem.toString()
                LibraryDb(this).use { it.put(e) }
                refresh()
            }
            .setNeutralButton("Delete") { _, _ ->
                LibraryDb(this).use { it.delete(e.animeId) }
                refresh()
            }
            .show()
    }

    private fun qrBitmap(text: String, size: Int): Bitmap {
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size,
            mapOf(EncodeHintType.MARGIN to 1))
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        for (x in 0 until size) for (y in 0 until size)
            bmp.setPixel(x, y, if (matrix[x, y]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt())
        return bmp
    }

    private fun showMyQr() {
        val wm = getSystemService(WIFI_SERVICE) as android.net.wifi.WifiManager
        val ip = android.text.format.Formatter.formatIpAddress(wm.connectionInfo.ipAddress)
        val qr = Identity.load(this).qrPayload(ip, BuildConfig.SYNC_PORT, Identity.pairingPin(this), Identity.relaySecret(this))
        val image = ImageView(this).apply { setImageBitmap(qrBitmap(qr, 520)) }
        val label = TextView(this).apply {
            text = "Pairing PIN: ${Identity.pairingPin(this@MainActivity)}\n" +
                "IP: $ip · port ${BuildConfig.SYNC_PORT}"
            textSize = 17f; setTextColor(fgColor); setPadding(0, 12, 0, 0)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(image); addView(label)
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Scan with another Rensa device")
            .setView(box).setPositiveButton("OK", null).show()
    }

    private fun runAction(i: Int) {
        when (i) {
            0 -> {
                if (sync.peers().isEmpty()) toast("No paired devices - use My QR / Scan QR first")
                else {
                    Thread {
                        val lan = try { sync.syncAll().toString() } catch (e: Exception) { e.message ?: "failed" }
                        val replies = relay.syncNow()
                        runOnUiThread {
                            toast("LAN: $lan · Relay replies: $replies")
                            refresh()
                        }
                    }.start()
                }
            }
            1 -> showMyQr()
            2 -> scanLauncher.launch(Intent(this, ScanActivity::class.java))
            3 -> showInviteQr()
            4 -> pairDialog()
            5 -> devicesDialog()
            6 -> showWebCode()
            7 -> themeDialog()
            8 -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            else toast("Requires Android 8+")
            9 -> exportLauncher.launch("rensa-backup.json")
            10 -> importLauncher.launch(arrayOf("application/json", "*/*"))
            11 -> shareApk()
            12 -> providerDialog()
            13 -> urlAddDialog()
            14 -> triggerRelay()
            15 -> Thread { EpisodeNotifier.checkNow(this) }.start()
            16 -> checkForUpdate(true)
            17 -> startActivity(Intent(this, AboutActivity::class.java))
            18 -> startActivity(Intent(this, AboutActivity::class.java))
        }
    }

    private fun providerDialog() {
        val p = getSharedPreferences("rensa_search", MODE_PRIVATE)
        val labels = arrayOf("Auto (AniList → Kitsu)", "AniList only", "Kitsu only")
        val values = arrayOf("auto", "anilist", "kitsu")
        val current = values.indexOf(p.getString("provider", "auto")).coerceAtLeast(0)
        android.app.AlertDialog.Builder(this).setTitle("Search provider")
            .setSingleChoiceItems(labels, current) { dialog, which ->
                p.edit().putString("provider", values[which]).apply()
                toast("Provider: ${labels[which]}"); dialog.dismiss()
            }.show()
    }

    private fun urlAddDialog() {
        val input = EditText(this).apply { hint = "AniList / Kitsu / Miruro URL or ID" }
        android.app.AlertDialog.Builder(this).setTitle("Add by URL or ID")
            .setView(input)
            .setPositiveButton("Add") { _, _ ->
                val text = input.text.toString().trim()
                val anilistId = Regex("anilist\\.co/anime/(\\d+)").find(text)?.groupValues?.get(1)?.toIntOrNull()
                    ?: if (text.matches(Regex("\\d+"))) text.toInt() else null
                when {
                    anilistId != null -> startActivity(Intent(this, DetailActivity::class.java)
                        .putExtra("id", anilistId))
                    text.contains("kitsu.io/anime/") -> {
                        val id = Regex("kitsu\\.io/anime/(\\d+)").find(text)?.groupValues?.get(1)?.toIntOrNull()
                        val found = id?.let { AniList.kitsuById(it) }
                        if (found != null) {
                            LibraryDb(this).use { db ->
                                db.put(Entry("kitsu-${found.id}", found.title, "watch_later", 0,
                                    found.episodes, found.cover))
                            }
                            toast("Added ${found.title}")
                        } else toast("Could not read Kitsu link")
                    }
                    Detector.fromShareUrl(text) != null -> {
                        val d = Detector.fromShareUrl(text)!!
                        LibraryDb(this).use { it.recordEpisode(d.identifier, d.title, d.episode, "share") }
                        toast("Saved ${d.title} ep ${d.episode}")
                    }
                    else -> toast("Paste an AniList URL/ID, Kitsu URL, or Miruro episode URL")
                }
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun devicesDialog() {
        val peers = sync.peers()
        if (peers.isEmpty()) { toast("No paired devices yet"); return }
        val labels = peers.map { "${it.id.take(12)} · ${it.addr}:${it.port}" }.toTypedArray()
        android.app.AlertDialog.Builder(this).setTitle("Paired devices")
            .setItems(labels) { _, i ->
                val peer = peers[i]
                android.app.AlertDialog.Builder(this)
                    .setTitle("Forget ${peer.id.take(12)}?")
                    .setMessage("This device will no longer sync with it.")
                    .setPositiveButton("Forget") { _, _ ->
                        sync.removePeer(peer.id); toast("Device forgotten")
                    }
                    .setNegativeButton("Cancel", null).show()
            }
            .setPositiveButton("Close", null).show()
    }

    private fun themeDialog() {
        val p = getSharedPreferences("rensa_theme", MODE_PRIVATE)
        val options = arrayOf("Purple", "Crimson", "Ocean", "Amber")
        val colors = intArrayOf(0xFF7C5CFF.toInt(), 0xFFE5484D.toInt(),
            0xFF0096C7.toInt(), 0xFFF59F00.toInt())
        android.app.AlertDialog.Builder(this).setTitle("Appearance")
            .setSingleChoiceItems(options, p.getInt("accent", 0)) { dialog, which ->
                p.edit().putInt("accent", which).apply()
                applyAccent(colors[which])
                dialog.dismiss()
            }
            .setPositiveButton(if (dark) "Switch to Light" else "Switch to Dark") { _, _ ->
                p.edit().putBoolean("dark", !dark).apply()
                recreate()
            }
            .setNegativeButton("Close", null).show()
    }

    private fun applyAccent(color: Int) {
        currentAccent = color
        accentButtons.forEach { it.setBackgroundColor(color) }
        if (::tabButtons.isInitialized) updateTabStyles(tabButtons)
    }

    private fun showWebCode() {
        val tv = TextView(this).apply { textSize = 22f; setPadding(24, 24, 24, 24) }
        val dialog = android.app.AlertDialog.Builder(this).setTitle("Browser login code")
            .setView(tv).setPositiveButton("OK", null).create()
        val handler = Handler(mainLooper)
        val update = object : Runnable {
            override fun run() {
                if (!dialog.isShowing) return
                val wm = getSystemService(WIFI_SERVICE) as android.net.wifi.WifiManager
                val ip = android.text.format.Formatter.formatIpAddress(wm.connectionInfo.ipAddress)
                tv.text = "${Totp.code(this@MainActivity)}\n" +
                    "\nAuto-refreshes in ${Totp.secondsRemaining()}s\n" +
                    "\nOpen this exact address on your computer:\n" +
                    "http://$ip:${BuildConfig.SYNC_PORT}/\n" +
                    "\nUse the code from THIS app instance (port ${BuildConfig.SYNC_PORT})."
                handler.postDelayed(this, 1000)
            }
        }
        dialog.setOnDismissListener { handler.removeCallbacks(update) }
        dialog.show()
        update.run()
    }

    /** Accepts a plain QR JSON or a rensa://pair deep link. PIN is derived locally. */
    private fun handleQr(text: String) {
        val json = if (text.startsWith("rensa://pair"))
            URLDecoder.decode(text.substringAfter("qr="), "UTF-8") else text
        try {
            val info = JSONObject(json)
            val pin = info.optString("pin", "").ifBlank {
                Identity.load(this).pinFor(info.getString("x_pub"))
            }
            val peer = sync.pair(json, pin)
            relay.pairBack(peer)
            pairBackDesktop(info)
            toast("Paired with ${info.optString("name", "device")} - tap Sync")
        } catch (e: Exception) {
            toast("Invalid pairing QR: ${e.message}")
        }
    }

    private fun inviteLink(): String {
        val wm = getSystemService(WIFI_SERVICE) as android.net.wifi.WifiManager
        val ip = android.text.format.Formatter.formatIpAddress(wm.connectionInfo.ipAddress)
        val qr = Identity.load(this).qrPayload(ip, BuildConfig.SYNC_PORT, Identity.pairingPin(this), Identity.relaySecret(this))
        return "rensa://pair?qr=" + URLEncoder.encode(qr, "UTF-8")
    }

    private fun showInviteQr() {
        val link = inviteLink()
        val image = ImageView(this).apply { setImageBitmap(qrBitmap(link, 520)) }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(image)
            addView(TextView(context).apply { text = "Scan to pair, or share the link" })
        }
        android.app.AlertDialog.Builder(this).setTitle("Invite QR")
            .setView(box)
            .setPositiveButton("Share link") { _, _ ->
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, "Pair with my Rensa tracker: $link")
                }
                startActivity(Intent.createChooser(send, "Share Rensa invite"))
            }
            .setNegativeButton("Close", null).show()
    }

    private fun shareApk() {
        try {
            val source = File(applicationInfo.sourceDir)
            val dest = File(cacheDir, "rensa.apk")
            source.copyTo(dest, overwrite = true)
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", dest)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "application/vnd.android.package-archive"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, "Share Rensa APK"))
        } catch (e: Exception) { toast("Could not share APK: ${e.message}") }
    }

    private fun pairDialog() {
        val qr = EditText(this).apply { hint = "Other device QR JSON" }
        val pin = EditText(this).apply { hint = "6-digit PIN" }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(qr); addView(pin) }
        android.app.AlertDialog.Builder(this).setTitle("Pair device")
            .setView(box)
            .setPositiveButton("Pair") { _, _ ->
                try {
                    val info = JSONObject(qr.text.toString())
                    val code = info.optString("pin", "").ifBlank { pin.text.toString() }
                    val peer = sync.pair(qr.text.toString(), code)
                    relay.pairBack(peer)
                    pairBackDesktop(info)
                    toast("Paired — tap Sync to exchange episodes")
                } catch (e: Exception) { toast("Pair failed: ${e.message}") }
            }.show()
    }
}
