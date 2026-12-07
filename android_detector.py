"""Android notification / share-intent detection reference implementation.

This is the logic that will ship in the Kotlin NotificationListenerService.
It is deliberately tiny: no browser extension, no WebView, no network calls.
Only a notification's text or a shared URL is inspected.

Mirrors `core/detector.py` for URLs, plus title/episode parsing for media
notifications from Chrome, Brave and Firefox on Android.
"""
from __future__ import annotations

import re
from typing import Any, Dict, Optional
from urllib.parse import parse_qs, urlparse

MIRURO_DOMAINS = {
    "miruro.to", "miruro.tv", "miruro.bz", "miruro.cx", "miruro.pw",
    "miruro.ws", "miruro.ru", "miruro.com", "miruro.moe",
    "hianime.to", "hianime.tv", "hianimez.to", "hanime.tv", "hanime.me",
    "hanime.com", "hanime.app", "hanime.io", "9anime.to", "9anime.id",
    "gogoanime.gg", "gogoanime.ai", "animepahe.ru", "animepahe.com",
    "zoro.to", "aniwatch.to", "kickassanime.ro", "animetime.gg",
}
BROWSER_PACKAGES = {
    "com.android.chrome", "com.brave.browser", "org.mozilla.firefox",
    "com.microsoft.emmx", "com.opera.browser", "org.mozilla.firefox_beta",
    "com.kiwibrowser.browser",
}
_ID_RE = re.compile(r"^[A-Za-z0-9_-]{10,128}$")

# Episode markers, ordered from most specific to least.
_EP_PATTERNS = [
    re.compile(r"\bS(?P<season>\d{1,2})\s?E(?P<ep>\d{1,4})\b", re.I),
    re.compile(r"\bE(?:p(?:isode)?\.?)?\s*[-#:]?\s*(?P<ep>\d{1,4})\b", re.I),
    re.compile(r"\b第\s*(?P<ep>\d{1,4})\s*話", re.I),
    re.compile(r"\s[-–—|:]\s*(?P<ep>\d{1,4})\s*$"),
    re.compile(r"\b(?P<ep>\d{1,4})\s*(?:of|/)\s*\d{1,4}\s*$", re.I),
]
_REJECT_TITLES = {
    "home / x", "chrome", "brave", "firefox", "usb debugging connected",
    "no title", "unknown", "playing", "media", "notification",
}


def parse_share_url(url: str) -> Optional[Dict[str, Any]]:
    """Deterministic path: a Miruro watch URL shared from any browser."""
    if not isinstance(url, str) or len(url) > 2048:
        return None
    try:
        parsed = urlparse(url)
    except ValueError:
        return None
    if parsed.scheme != "https":
        return None
    host = (parsed.hostname or "").lower().removeprefix("www.")
    if host not in MIRURO_DOMAINS:
        return None
    parts = [p for p in parsed.path.split("/") if p]
    if not parts or "info" in parts:
        return None
    query = parse_qs(parsed.query)
    raw = (query.get("ep") or query.get("episode") or [None])[0]
    if raw is None or not str(raw).isdigit():
        for part in parts:
            match = re.match(r"(?i)^(?:episode|ep)[-_/]?(\d+)", part)
            if match:
                raw = match.group(1)
                break
    if raw is None:
        # Some sites (e.g. Hanime) don't put an episode number in the URL.
        # Add the title to Watching at episode 1; the user can correct it with +1.
        if host.startswith("miruro."):
            return None
        raw = 1
    if not 1 <= int(raw) <= 100_000:
        return None
    slug = next((p for p in reversed(parts)
                 if not re.fullmatch(r"(?i)ep(?:isode)?[-_]?\d+", p) and not _ID_RE.fullmatch(p)),
                parts[-1])
    identifier = next((p for p in parts if _ID_RE.fullmatch(p)), f"{host}-{slug}")
    return {
        "identifier": identifier[:128],
        "slug": slug[:200],
        "episode": int(raw),
        "domain": host,
        "method": "share",
    }


def parse_notification(title: str, package: str = "", text: str = "") -> Optional[Dict[str, Any]]:
    """Best-effort path: read a browser's media notification title.

    Returns None unless a clear episode marker is present. False positives are
    far worse than misses here, so this is intentionally conservative.
    """
    if package and package not in BROWSER_PACKAGES:
        return None
    for field in (title, text):
        if not isinstance(field, str) or len(field) > 300:
            continue
        cleaned = re.sub(r"[\x00-\x1f\x7f]", " ", field).strip()
        if cleaned.lower() in _REJECT_TITLES:
            continue
        for pattern in _EP_PATTERNS:
            match = pattern.search(cleaned)
            if not match:
                continue
            ep = int(match.group("ep"))
            if not 1 <= ep <= 100_000:
                continue
            name = cleaned[:match.start()].strip(" -–—|:·\t")
            name = re.sub(r"\s+", " ", name)[:120]
            if len(name) < 2 or name.lower() in _REJECT_TITLES:
                continue
            return {
                "title": name,
                "episode": ep,
                "season": int(match.group("season")) if "season" in match.groupdict() and match.group("season") else 0,
                "package": package,
                "method": "notification",
            }
    return None
