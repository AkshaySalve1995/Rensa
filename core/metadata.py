"""AniList public metadata client.

Only public catalogue facts are requested (title, episode count, air dates).
No account is required, and no video content is fetched, proxied, or stored.
"""
from __future__ import annotations

import json
import time
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any, Dict, List, Optional

API = "https://graphql.anilist.co"
_CACHE_TTL = 24 * 3600

_QUERY = """
query Media($id: Int, $search: String, $season: MediaSeason, $year: Int) {
  Media(id: $id, search: $search, type: ANIME, season: $season, seasonYear: $year) {
    id
    title { romaji english native }
    episodes
    season
    seasonYear
    status
    coverImage { large }
    nextAiringEpisode { episode airingAt }
    siteUrl
  }
}
"""


class MetadataClient:
    def __init__(self, cache_dir: Optional[str] = None, timeout: float = 10.0):
        self.cache_dir = Path(cache_dir) if cache_dir else None
        if self.cache_dir:
            self.cache_dir.mkdir(parents=True, exist_ok=True)
        self.timeout = timeout

    def _cache_path(self, key: str) -> Optional[Path]:
        if not self.cache_dir:
            return None
        import hashlib

        digest = hashlib.sha256(key.encode()).hexdigest()[:24]
        return self.cache_dir / f"{digest}.json"

    def query(self, variables: Dict[str, Any]) -> Optional[Dict[str, Any]]:
        key = json.dumps(variables, sort_keys=True)
        path = self._cache_path(key)
        if path and path.exists():
            try:
                cached = json.loads(path.read_text("utf-8"))
                if time.time() - cached["_at"] < _CACHE_TTL:
                    return cached["data"]
            except (OSError, ValueError, KeyError):
                pass
        body = json.dumps({"query": _QUERY, "variables": variables}).encode("utf-8")
        request = urllib.request.Request(
            API,
            data=body,
            headers={"Content-Type": "application/json", "Accept": "application/json"},
        )
        try:
            with urllib.request.urlopen(request, timeout=self.timeout) as response:
                payload = json.loads(response.read().decode("utf-8"))
        except (urllib.error.URLError, TimeoutError, ValueError):
            return None
        data = payload.get("data", {}).get("Media")
        if path and data:
            path.write_text(
                json.dumps({"_at": time.time(), "data": data}), encoding="utf-8"
            )
        return data

    def by_id(self, anilist_id: int) -> Optional[Dict[str, Any]]:
        return self.query({"id": int(anilist_id)})

    def search(self, title: str) -> Optional[Dict[str, Any]]:
        return self.query({"search": title[:200]}) if title else None

    def seasonal(self, year: int, season: str) -> List[Dict[str, Any]]:
        # season handled via a separate lightweight query to keep _QUERY simple
        query = """
        query($season: MediaSeason, $year: Int){
          Page(page:1, perPage:50){ media(type:ANIME, season:$season, seasonYear:$year, sort:POPULARITY_DESC){
            id title{romaji english} episodes season seasonYear status coverImage{large} nextAiringEpisode{episode airingAt} siteUrl
          }}
        }"""
        body = json.dumps({"query": query, "variables": {"season": season.upper(), "year": year}}).encode()
        request = urllib.request.Request(
            API, data=body, headers={"Content-Type": "application/json"}
        )
        try:
            with urllib.request.urlopen(request, timeout=self.timeout) as response:
                payload = json.loads(response.read().decode("utf-8"))
            return payload["data"]["Page"]["media"]
        except (urllib.error.URLError, TimeoutError, ValueError, KeyError):
            return []

    def airing_schedule(self) -> List[Dict[str, Any]]:
        query = """
        query { Page(page:1, perPage:50){ airingSchedules(airingAt_greater:0, sort:TIME){
          airingAt episode media { id title{romaji english} coverImage{large} siteUrl episodes }
        }}}"""
        request = urllib.request.Request(
            API, data=json.dumps({"query": query}).encode(),
            headers={"Content-Type": "application/json"},
        )
        try:
            with urllib.request.urlopen(request, timeout=self.timeout) as response:
                payload = json.loads(response.read().decode("utf-8"))
            return payload["data"]["Page"]["airingSchedules"]
        except (urllib.error.URLError, TimeoutError, ValueError, KeyError):
            return []
