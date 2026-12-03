# Security & copyright review (Rensa v0.1)

## Threat model

| Threat | Mitigation | Test |
|---|---|---|
| Eavesdropper on LAN reads your library | X25519 → HKDF-SHA256 → AES-256-GCM; only ciphertext on wire | `test_encrypted_sync_and_bidirectional_merge` |
| Attacker forges a sync message | Ed25519 signature over every envelope, plus AEAD tag | `test_envelope_authenticity`, `test_identity_substitution_rejected` |
| MITM during pairing | 6-digit PIN derived from ECDH secret, confirmed out-of-band. QR contains only public keys. | `test_pin_is_symmetric_and_secret`, `test_pairing_requires_correct_pin` |
| Replay old traffic | 5-minute freshness window + nonce cache | `test_replay_detection`, `test_stale_envelope_rejected` |
| Malicious peer sends huge/evil records | 8 MB body cap, per-record validation, hostile records skipped | `test_hostile_records_are_skipped` |
| Other LAN device calls local bridge | `/progress`, `/entry`, `/mark`, `/pair`, `/state` are loopback-only | `test_local_progress_bridge` |
| Bookmarklet/XSS via page title | control chars stripped, lengths bounded, content rendered as text nodes | `test_sanitizes_metadata` |
| Domain spoofing (`miruro.com.evil`) | exact allowlist + HTTPS-only | `test_rejects_other_domains` |
| Leak at rest | SQLite blob encrypted with device-derived AES key; 0600 identity file | `test_user_data_encrypted_at_rest` |
| Concurrent DB access | RLock-serialized SQLite | `test_local_progress_bridge` (server thread) |

## Copyright compliance

- ✅ No torrents, no stream extraction, no Cloudflare bypass, no m3u8/proxy.
- ✅ No video bytes are fetched, stored, or served.
- ✅ Only public catalogue facts (title, episode count, air dates) from AniList's
  public GraphQL API — no scraping of streaming sites.
- ✅ The browser extension reads only the URL and visible DOM text; it never
  intercepts network responses or media.
- ✅ Users provide their own viewing links; the app does not distribute them.

## Android additions

- X25519 + Ed25519 (Bouncy Castle), HKDF-SHA256, AES-256-GCM — same wire format
  as the Python core, so Android and desktop pair/verify/decrypt each other.
- Pairing PIN is derived from ECDH and never sent; QR carries only public keys.
- Replay window (5 min) + nonce cache; peer public-key substitution is rejected.
- Encrypted backup uses PBKDF2-HMAC-SHA256 (120k iterations) + AES-256-GCM and
  is wire-compatible with `core/backup.py`.
- Local DB is AES-GCM encrypted with an Android Keystore key that cannot be exported.

## Known gaps / recommended follow-ups

1. **Cross-network sync** needs a user-controlled relay (not implemented) or
   encrypted file export (not yet implemented).
2. **Private-key protection at rest** relies on filesystem permissions (0600).
   For higher assurance, encrypt `identity.json` with a passphrase / OS keystore
   (Android Keystore, GNOME Keyring, DPAPI) — planned for v0.2.
3. **Notification-listener detection on Android** is not yet implemented.
4. AniList rate limits: metadata is cached on disk for 24h; no credential needed.
