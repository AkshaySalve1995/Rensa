"""Miruro page detection, modelled on MAL-Sync's open-source integration.

Detection NEVER reads or proxies video content. It only recognizes a page URL
and optional DOM metadata (title / cover / AniList link) supplied by the
companion browser extension.
"""
from __future__ import annotations

import re
from typing import Any, Dict, Optional
from urllib.parse import parse_qs, urlparse

from .models import Detection, clean_text

# Miruro domains observed in MAL-Sync's integration and tests.
MIRURO_DOMAINS = {
    "miruro.to", "miruro.tv", "miruro.bz", "miruro.cx", "miruro.pw",
    "miruro.ws", "miruro.ru", "miruro.com",
}

_ID_RE = re.compile(r"^[A-Za-z0-9_-]{10,128}$")
_ANILIST_RE = re.compile(r"anilist\.co/anime/(\d+)")


def parse_miruro_url(url: str) -> Optional[Detection]:
    """Parse a Miruro watch/info URL. Returns None for anything unrecognized."""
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
    if len(parts) < 3 or parts[0] not in {"watch", "info"}:
        return None
    identifier = parts[1]
    if not _ID_RE.fullmatch(identifier):
        return None

    episode: Optional[int] = None
    if parts[0] == "watch":
        raw_ep = parse_qs(parsed.query).get("ep", [None])[0]
        if raw_ep is None or not str(raw_ep).isdigit():
            return None
        episode = int(raw_ep)
        if not 1 <= episode <= 100_000:
            return None

    return Detection(
        is_watch_page=(parts[0] == "watch"),
        identifier=identifier,
        slug=clean_text(parts[2], limit=200),
        episode=episode,
        source_url=url,
        domain=host,
    )


def detect(
    url: str,
    *,
    page_title: str = "",
    image_url: str = "",
    external_links: str = "",
) -> Optional[Detection]:
    """Enrich a parsed URL with untrusted DOM metadata, safely cleaned."""
    result = parse_miruro_url(url)
    if result is None:
        return None
    result.title = clean_text(page_title, limit=300)
    # Only accept AniList cover images over HTTPS.
    if image_url.startswith("https://s4.anilist.co/") and len(image_url) < 1000:
        result.image_url = image_url
    match = _ANILIST_RE.search(external_links or "")
    if match:
        result.slug = result.slug or match.group(1)
    return result


def anilist_id_from_html(external_links: str) -> Optional[int]:
    match = _ANILIST_RE.search(external_links or "")
    return int(match.group(1)) if match else None
