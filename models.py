"""Data model. All user-authored content is treated as untrusted input."""
from __future__ import annotations

import re
import time
from dataclasses import dataclass, field
from enum import Enum
from typing import Any, Dict, List, Optional


class WatchStatus(str, Enum):
    WATCH_LATER = "watch_later"
    WATCHING = "watching"
    UPCOMING = "upcoming"
    COMPLETED = "completed"
    WATCHED = "watched"
    PAUSED = "paused"
    DROPPED = "dropped"


_VALID_STATUSES = {s.value for s in WatchStatus}
_CONTROL_CHARS = re.compile(r"[\x00-\x1f\x7f]")


def clean_text(value: Any, *, limit: int = 300) -> str:
    """Strip control characters and bound length (defends UI/log injection)."""
    if value is None:
        return ""
    text = _CONTROL_CHARS.sub(" ", str(value)).strip()
    return text[:limit]


def valid_key(value: Any) -> bool:
    """AniList IDs are positive ints; fallback keys are opaque tokens."""
    if isinstance(value, int):
        return 0 < value < 10**12
    if isinstance(value, str):
        return bool(re.fullmatch(r"[A-Za-z0-9_-]{1,128}", value))
    return False


@dataclass
class Entry:
    """One anime in the user's library."""

    anime_id: Any
    title: str
    status: str = WatchStatus.WATCH_LATER.value
    progress: int = 0
    total: int = 0
    season: str = ""
    year: int = 0
    note: str = ""
    updated_ms: int = field(default_factory=lambda: int(time.time() * 1000))
    device_id: str = ""
    lamport: int = 0

    def validate(self) -> None:
        if not valid_key(self.anime_id):
            raise ValueError("invalid anime_id")
        if not clean_text(self.title):
            raise ValueError("title required")
        if self.status not in _VALID_STATUSES:
            raise ValueError("invalid status")
        if not 0 <= self.progress <= 100_000:
            raise ValueError("invalid progress")
        if not 0 <= self.total <= 100_000:
            raise ValueError("invalid total")
        if self.year and not 1900 <= self.year <= 2200:
            raise ValueError("invalid year")
        if not re.fullmatch(r"[A-Za-z0-9]{1,16}", self.device_id or "local"):
            raise ValueError("invalid device_id")

    def to_dict(self) -> Dict[str, Any]:
        return {
            "anime_id": self.anime_id,
            "title": clean_text(self.title),
            "status": self.status,
            "progress": self.progress,
            "total": self.total,
            "season": clean_text(self.season, limit=32),
            "year": self.year,
            "note": clean_text(self.note, limit=2000),
            "updated_ms": self.updated_ms,
            "device_id": self.device_id,
            "lamport": self.lamport,
        }

    @classmethod
    def from_dict(cls, data: Dict[str, Any]) -> "Entry":
        entry = cls(
            anime_id=data["anime_id"],
            title=clean_text(data.get("title")),
            status=data.get("status", WatchStatus.WATCH_LATER.value),
            progress=int(data.get("progress", 0)),
            total=int(data.get("total", 0)),
            season=clean_text(data.get("season", ""), limit=32),
            year=int(data.get("year", 0) or 0),
            note=clean_text(data.get("note", ""), limit=2000),
            updated_ms=int(data.get("updated_ms", 0)),
            device_id=clean_text(data.get("device_id", "local"), limit=16),
            lamport=int(data.get("lamport", 0)),
        )
        entry.validate()
        return entry

    @property
    def version(self) -> tuple:
        """Last-writer-wins ordering. Tie-break by device_id for determinism."""
        return (self.lamport, str(self.device_id))


@dataclass
class EpisodeEvent:
    """An 'I watched episode N' fact. Append-only, deduplicated."""

    anime_id: Any
    episode: int
    watched_ms: int
    source: str = "manual"
    device_id: str = "local"

    def validate(self) -> None:
        if not valid_key(self.anime_id):
            raise ValueError("invalid anime_id")
        if not 1 <= self.episode <= 100_000:
            raise ValueError("invalid episode")
        if self.watched_ms < 0:
            raise ValueError("invalid timestamp")
        if self.source not in {"manual", "miruro", "import"}:
            raise ValueError("invalid source")

    def to_dict(self) -> Dict[str, Any]:
        return {
            "anime_id": self.anime_id,
            "episode": self.episode,
            "watched_ms": self.watched_ms,
            "source": self.source,
            "device_id": self.device_id,
        }

    @classmethod
    def from_dict(cls, data: Dict[str, Any]) -> "EpisodeEvent":
        event = cls(
            anime_id=data["anime_id"],
            episode=int(data["episode"]),
            watched_ms=int(data.get("watched_ms", 0)),
            source=clean_text(data.get("source", "manual"), limit=16),
            device_id=clean_text(data.get("device_id", "local"), limit=16),
        )
        event.validate()
        return event

    @property
    def key(self) -> tuple:
        return (str(self.anime_id), self.episode, self.source, self.device_id)


@dataclass
class Detection:
    """Result of page/URL detection - never contains video content."""

    is_watch_page: bool
    identifier: str
    slug: str
    episode: Optional[int]
    title: str = ""
    image_url: str = ""
    source_url: str = ""
    domain: str = ""

    def to_event(self, anime_id: Any, device_id: str) -> EpisodeEvent:
        if self.episode is None:
            raise ValueError("no episode detected")
        return EpisodeEvent(
            anime_id=anime_id,
            episode=self.episode,
            watched_ms=int(time.time() * 1000),
            source="miruro",
            device_id=device_id,
        )
