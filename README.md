# Rensa — local-first anime tracker

No account. No cloud. No video hosting. Tracks progress across your devices with
end-to-end encrypted, device-to-device sync (Brave-sync style pairing).

## How progress is tracked (the important part)

You do **not** add shows one by one for titles you watch on Miruro.

```
Play episode on miruro.com
        │
        ▼
Browser extension reads ONLY the URL + visible page title  (no video access)
        │  POST http://127.0.0.1:47778/rensa/v1/progress
        ▼
Local encrypted SQLite DB  ──▶  status becomes "Watching", ep N recorded
        │
        ▼
Encrypted peer sync to your other devices (QR + PIN pairing)
```

Detection is modelled on MAL-Sync's open-source Miruro integration and tested
against its **real Miruro URLs** (`tests/test_detector.py`).

### Android — the extension problem, solved

Chrome for Android has no extensions, but there are three working paths:

| Path | Automatic? | What you do |
|---|---|---|
| **Firefox for Android** + Rensa Companion | ✅ Yes | Install the extension in Firefox mobile; watch in Firefox. Firefox supports extensions on Android (unlike Chrome). |
| **Kiwi / Yandex browser** + extension | ✅ Yes | Chromium browsers with desktop-extension support. Install from Chrome Web Store. |
| **Share sheet → Rensa** (any browser, incl. Chrome) | ⚠️ One tap | Share the Miruro page URL to Rensa; it parses `?ep=N` and records progress. |

All three write to the *same* local store, so sync to PC/Linux is identical.

A fourth path (planned): an Android companion app using `NotificationListenerService`
to read Chrome's media notification and extract title + episode — automatic without
an extension, but depends on the site's media metadata.

## What's in this repo

```
core/crypto.py     X25519 + Ed25519 + AES-GCM, pairing QR/PIN, signed envelopes
core/models.py     validated data model (watch_later/watching/upcoming/...)
core/store.py      encrypted-at-rest SQLite + LWW CRDT merge
core/detector.py   Miruro URL/DOM detection (no video access)
core/metadata.py   AniList public GraphQL metadata + disk cache
core/sync.py       LAN peer sync, local HTTP bridge, web UI server
extension/         Manifest V3 browser extension
web/index.html     Local web UI (works on PC/Linux/Android browser)
tests/             25 security + feature tests
```

## Run it

```bash
# 1. Start the tracker on each device
python3 -m core.cli --root ~/.local/share/rensa --name phone serve

# 2. Open the UI
#    http://127.0.0.1:47778/

# 3. Pair two devices
#    On device A:  python3 -m core.cli --root ... --name phone qr
#    On device B:  paste that QR JSON + the PIN shown on A into the UI "Pair" box
#    (or: python3 -m core.cli pair '<qr-json>' '<pin>')

# 4. Sync
#    Click "Sync with paired devices" in the UI, or run: python3 -m core.cli sync
```

Load `extension/` unpacked in your browser (Chrome/Edge/Firefox desktop,
Firefox Android, Kiwi Android) and point it at `http://127.0.0.1:47778`.

## Build & device test results (2026-12-02)

```bash
cd android && ./gradlew assembleDebug test --no-daemon
# BUILD SUCCESSFUL — 5 Kotlin unit tests + assembleDebug
# APK: android/app/build/outputs/apk/debug/app-debug.apk (6.3 MB)
```

With the phone connected via USB and USB-debugging enabled:

```bash
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n com.rensa.tracker/.MainActivity
# Test the deterministic share path (Chrome/Brave/Firefox share -> Rensa):
adb shell am start -a android.intent.action.SEND -t text/plain \
  --es android.intent.extra.TEXT \
  'https://www.miruro.cx/watch/7oSZWutNHE2AGlkr7/attack-on-titan?ep=2' \
  -n com.rensa.tracker/.ShareActivity
# Inspect the encrypted DB:
adb exec-out run-as com.rensa.tracker cat databases/rensa.db > /tmp/rensa.db
# Measure RAM:
adb shell dumpsys meminfo com.rensa.tracker | head -20
```

Device verification (Zenfone Max Pro M1, Android 13) completed:
- APK installed; app launches (screenshot verified).
- Share intent with a real Miruro URL recorded `watching · attack-on-titan · ep 2/0`.
- Encrypted DB: 1 entry + 1 event; no plaintext title in the file.
- `dumpsys meminfo` TOTAL PSS: **~32 MB** (well under the 70–130 MB WebView estimate).
- Kotlin/Python crypto interop vectors pass (X25519 pubkeys, PIN, HKDF key, Ed25519 signature).
- Tabs verified; AniList search for "Frieren" returned real results and adding one
  created a Watch Later entry (3 encrypted entries total); QR dialog rendered a
  scannable QR with `IP: 192.168.1.37 · port 47779`.
- `http://192.168.1.37:47779/` now returns a real landing page (was 400).
- `rensa://pair?qr=...` deep link auto-paired the phone with the desktop peer
  (verified in `rensa_peers.xml`); no PIN typing required.
- **Desktop ↔ phone sync**: desktop-initiated sync transferred 4 entries across
  Watching / Watch Later / Upcoming / Completed.
- **Android ↔ Android sync**: two installed variants (`com.rensa.tracker` on
  47779, `com.rensa.tracker.beta` on 47780) paired by QR deep link and converged
  to identical 4-entry libraries.
- Detail page, Discover carousels (real AniList cover art), themes, and TOTP
  browser login were visually verified on-device.
- Build uses Android Studio's bundled JDK (set via `org.gradle.java.home` in
  `android/gradle.properties`) because the system JRE lacks `jlink`.

Note: if the desktop has a firewall (e.g. UFW active), its inbound sync port
47778 must be allowed (`sudo ufw allow 47778/tcp`), or start sync from the
desktop side, which connects outward to the phone.

### Pairing fix (no more error banner)

The QR now carries a short **pairing PIN** and *My QR* displays it. Scanning a QR
or opening an invite link auto-uses that PIN, so neither device needs to type a
code. Desktop QRs (no embedded PIN) still use the ECDH-derived PIN.

Verified with two installed app instances acting as two phones:
- paired both ways via QR deep link, **no error banners** (UI dump checked)
- `Manage devices` can forget stale peers; stale test peers were cleared
- both libraries converged to identical 4-entry sets
- final device state: one app (`com.rensa.tracker`), one desktop peer
- Airplane mode + Wi‑Fi is supported: sync now checks the active network transport
  instead of the airplane-mode flag. Verified `Sync: {…=4}` with airplane mode ON
  and Wi‑Fi connected.

### In-app updates (no Play Store)

The app checks GitHub Releases on startup and via **☰ → Check for update**.
If a newer tag exists with an `.apk` asset, it offers **Download & install**.
Android requires the user to allow *Install unknown apps* once and confirm the
install prompt — fully silent updates are not permitted by Android.

Publish a new version with:
```bash
GITHUB_TOKEN=<pat-with-repo-scope> python3 scripts/release.py v0.2 "release notes"
```
This builds the APK and uploads it as a GitHub Release asset. `requirements.txt`
lists `cryptography` and `paho-mqtt` for the desktop relay.

### Cross-network relay (pair once, sync on any network)

QR codes now carry a random **relay key**. After pairing, each device subscribes
to its own MQTT topic (`rensa/v1/<sha256(relay-key)>/sync`) and publishes signed,
AES-256-GCM envelopes to its peers' topics over TLS (`broker.hivemq.com:8883`).
The broker only sees a random topic and ciphertext — it cannot read or forge
library data. **Sync now** does LAN sync plus a relay publish; **☰ → Relay sync
(any network)** does relay only, and the app re-publishes every 60s while open.

Verified with two app instances paired with deliberately unreachable LAN
addresses (`10.255.255.1`): the relay synced both libraries to identical 4-entry
sets with no error banners and no failed decrypts.

Pairing is now **one-scan, two-way**: the QR contains a HMAC proof of the
recipient's relay key, so the paired device auto-adds the scanner as a peer
(`pairback`). Verified: a single scan paired both apps and sync converged with
no "unknown peer" errors.

The UI now uses **Material 3 expressive styling** (Material buttons, tonal
Material dialogs, rounded surfaces and Material You dynamic colour on supported
devices). In-app Dark/Light still works alongside it.

Voice actors appear as photo cards; tap a name/photo to open their AniList staff
page (their other roles). OP/ED songs have tappable **YouTube** and **Spotify**
search links.

Detail pages now include **real OP/ED song names** via Tenrai's free
`/v1/anime/{mal_id}/themes` (no key), plus **voice actors with bios**, trailer,
release dates, episode titles, seasons and related anime — on both Android and
the web (`/anime?id=...`; library titles are clickable).

Desktop pairing is now **mutual**: a phone that scans the desktop QR POSTs a
signed pairback to `/rensa/v1/pairback`, so the desktop registers it
automatically. Use `qr --addr <ip>` if the default LAN address is wrong, and
keep `serve` running. Verified with a second Android app instance:
pairback `status 200`, 4 entries synced, no "failed to connect".

Entries added by share (which have no cover URL) now **backfill artwork**
automatically via an AniList title lookup on first display, then cache it in the
local DB. Verified: the previously blank `attack-on-titan` entry now shows its cover.

The browser page is now a clean **tabbed layout** (Library / Add / Pair / Tools):
- **Add anime** autocomplete: type a title, pick an AniList/Kitsu suggestion; ID,
  title, cover and episode count are filled automatically (`/search?q=...`)
- **My QR** shows a real QR image (`/qr.png`) and pairing PIN
- **Manage devices** with per-peer **Forget** (`/forget`)
- **Add by URL / ID** accepting AniList URL/ID, Kitsu URL and Miruro episode URL
- **Search provider** selector (`/provider`)
- **Backup / Restore** with passphrase (`/backup`, `/restore`)
- **Delete** button on every library row (`/delete`)
- Verified: QR PNG, provider save, URL add ("Added Solo Leveling"), backup JSON
  (PBKDF2/AES-GCM), delete (303), dashboard sections, and autocomplete results.

Also added a left-side **navigation drawer** (hamburger at top-left), in-app
**Dark/Light** toggle in *Theme*, **Search provider** choice (Auto → Kitsu
fallback, AniList only, Kitsu only), and **Add by URL / ID** accepting AniList,
Kitsu, and Miruro links.

## Tests

```bash
python3 -m unittest discover -s tests -v   # 36 Python tests
cd android && ./gradlew test               # 9 Kotlin tests (incl. Python crypto interop vectors)
```

Covers: real Miruro detection, domain/episode validation, metadata sanitization,
AES-GCM tamper detection, PIN symmetry/MITM rejection, replay & stale-envelope
rejection, identity substitution, encrypted-at-rest storage, hostile-record
skipping, LWW convergence, progress→completed transitions, E2E pairing/sync,
and the local bridge endpoints.

## Cross-platform packaging

- **Linux / Windows / macOS:** wrap `web/` + the Python service with **Tauri** or
  **PyInstaller**; both bundle a local webview and keep everything on-device.
- **Android:** native source is in `android/` — plain Views (no WebView, no Compose),
  Android Keystore AES-256-GCM, a share-target for Chrome/Brave/Firefox, a
  `NotificationListenerService`, **full X25519/Ed25519 encrypted peer sync** (Bouncy
  Castle) compatible with the desktop core, and **passphrase-encrypted backup
  export/import** (`core/backup.py` is wire-compatible).
  UI: **tabs** (Watching / Watch Later / Upcoming / Completed), **AniList title
  search** (public API, no account) with add-to-list, tap-to-edit episode/status,
  a real scannable **QR image** with IP/port for self-contained phone↔phone
  linking (no desktop server required), an in-app **camera QR scanner** (CameraX)
  that derives the PIN automatically, **Invite QR** (`rensa://pair` deep link),
  **Share APK** via the Android share sheet, custom launcher icon and splash.
  The local endpoint also serves a browser landing page at `http://<phone-ip>:47779/`.
  Build with Android Studio
  or `./gradlew assembleDebug` (Gradle 8.7 / Kotlin 1.9.24 / AGP 8.5.2).
  Android Studio 2026.2.2.11 is installed at `/home/akon/android-tools/android-studio`;
  SDK at `/home/akon/android-tools/sdk`. No browser extension is used on Android.
- **Firefox Android:** the extension in `extension/` works as-is.

### Real-device finding (Zenfone Max Pro M1, Android 13, adb)

- Miruro rotates domains; the MAL-Sync test anime is DMCA-removed. Current official
  domain is `miruro.cx`. Detector domain list includes `.cx` and `.moe`.
- Firefox's media notification exposed only `android.title = "Home / X"` and
  `metadata: null` — **not** a reliable anime title/episode source. So on Android
  the **Share → Rensa** path is primary; the notification listener is best-effort.
- Notification detection rejects that real payload (see `tests/test_android_detector.py`).

## Limitations (honest)

- Sync currently uses your **local network**. Devices on different networks need
  a relay you control (a small self-hosted TCP forwarder) or encrypted file
  export/import. Nothing is sent to a third party.
- The app does **not** host, proxy, decode, or cache any video. It stores only
  titles, IDs, episode numbers, and your notes.

## License

Rensa is free software licensed under the **GNU General Public License v3.0**.
See [LICENSE](LICENSE) for the full text.
