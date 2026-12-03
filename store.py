"""Local encrypted store with conflict-free (LWW) merging.

Only an indexed key and a Lamport clock are stored in plaintext; all
user-authored fields live inside an AES-GCM encrypted JSON blob.
"""
from __future__ import annotations

import json
import os
import sqlite3
import threading
import time
from pathlib import Path
from typing import Dict, Iterable, List, Optional, Tuple

from .crypto import decrypt, encrypt
from .models import Entry, EpisodeEvent, WatchStatus

_LOCAL_SALT = b"rensa-sqlite-at-rest-v1"


def _synchronized(fn):
    """SQLite connections are not thread-safe; serialize all store access."""
    def wrapper(self, *args, **kwargs):
        with self._lock:
            return fn(self, *args, **kwargs)
    return wrapper


class Store:
    def __init__(self, db_path: str, local_key: bytes):
        if len(local_key) != 32:
            raise ValueError("local_key must be 32 bytes")
        self.path = Path(db_path)
        self.path.parent.mkdir(parents=True, exist_ok=True)
        self.key = local_key
        self._lock = threading.RLock()
        self.db = sqlite3.connect(str(self.path), check_same_thread=False)
        self.db.execute("PRAGMA journal_mode=WAL")
        self._create()

    @_synchronized
    def _create(self) -> None:
        self.db.executescript(
            """
            CREATE TABLE IF NOT EXISTS entries (
                anime_key TEXT PRIMARY KEY,
                lamport   INTEGER NOT NULL,
                box       TEXT NOT NULL
            );
            CREATE TABLE IF NOT EXISTS events (
                event_key TEXT PRIMARY KEY,
                box       TEXT NOT NULL
            );
            CREATE TABLE IF NOT EXISTS peers (
                device_id TEXT PRIMARY KEY,
                x_pub     TEXT NOT NULL,
                ed_pub    TEXT NOT NULL,
                addr      TEXT NOT NULL,
                port      INTEGER NOT NULL,
                salt_hex  TEXT NOT NULL,
                pin_ok    INTEGER NOT NULL DEFAULT 0,
                created   INTEGER NOT NULL
            );
            CREATE TABLE IF NOT EXISTS meta (k TEXT PRIMARY KEY, v TEXT NOT NULL);
            """
        )
        self.db.commit()

    # -- crypto helpers ----------------------------------------------------- #
    @_synchronized
    def _seal(self, obj: Dict) -> str:
        return json.dumps(
            encrypt(self.key, json.dumps(obj, sort_keys=True).encode("utf-8"), _LOCAL_SALT),
            separators=(",", ":"),
        )

    @_synchronized
    def _open(self, blob: str) -> Dict:
        return json.loads(decrypt(self.key, json.loads(blob), _LOCAL_SALT))

    # -- clock -------------------------------------------------------------- #
    @_synchronized
    def tick(self) -> int:
        row = self.db.execute("SELECT v FROM meta WHERE k='lamport'").fetchone()
        value = int(row[0]) + 1 if row else 1
        self.db.execute(
            "INSERT INTO meta(k,v) VALUES('lamport',?) "
            "ON CONFLICT(k) DO UPDATE SET v=excluded.v",
            (str(value),),
        )
        return value

    @_synchronized
    def _observe(self, lamport: int) -> None:
        row = self.db.execute("SELECT v FROM meta WHERE k='lamport'").fetchone()
        current = int(row[0]) if row else 0
        if lamport > current:
            self.db.execute(
                "INSERT INTO meta(k,v) VALUES('lamport',?) "
                "ON CONFLICT(k) DO UPDATE SET v=excluded.v",
                (str(lamport),),
            )

    # -- entries ------------------------------------------------------------ #
    @_synchronized
    def put_entry(self, entry: Entry) -> bool:
        """Insert/update. Returns True if the new value won the LWW merge."""
        entry.validate()
        key = str(entry.anime_id)
        row = self.db.execute(
            "SELECT lamport, box FROM entries WHERE anime_key=?", (key,)
        ).fetchone()
        if row:
            existing = Entry.from_dict(self._open(row[1]))
            if existing.version >= entry.version:
                self._observe(existing.lamport)
                return False
        entry.lamport = max(entry.lamport, self.tick())
        self._observe(entry.lamport)
        self.db.execute(
            "INSERT INTO entries(anime_key,lamport,box) VALUES(?,?,?) "
            "ON CONFLICT(anime_key) DO UPDATE SET lamport=excluded.lamport, box=excluded.box",
            (key, entry.lamport, self._seal(entry.to_dict())),
        )
        self.db.commit()
        return True

    @_synchronized
    def mark_progress(
        self,
        anime_id: Any,
        episode: int,
        *,
        device_id: str,
        total: int = 0,
        title: Optional[str] = None,
    ) -> Tuple[bool, Entry]:
        """Apply a watched episode to the library and emit an append-only event."""
        event = EpisodeEvent(
            anime_id=anime_id,
            episode=episode,
            watched_ms=int(time.time() * 1000),
            source="miruro",
            device_id=device_id,
        )
        event.validate()
        added_event = self.add_event(event)

        row = self.db.execute(
            "SELECT box FROM entries WHERE anime_key=?", (str(anime_id),)
        ).fetchone()
        if row:
            entry = Entry.from_dict(self._open(row[0]))
        else:
            if not title:
                title = str(anime_id)
            entry = Entry(
                anime_id=anime_id,
                title=title,
                status=WatchStatus.WATCHING.value,
                device_id=device_id,
            )
        entry.progress = max(entry.progress, episode)
        if total:
            entry.total = max(entry.total, total)
        if entry.status in (WatchStatus.WATCH_LATER.value, WatchStatus.UPCOMING.value):
            entry.status = WatchStatus.WATCHING.value
        if entry.total and entry.progress >= entry.total:
            entry.status = WatchStatus.COMPLETED.value
        entry.updated_ms = int(time.time() * 1000)
        entry.device_id = device_id
        # A local edit must advance the clock before LWW comparison, otherwise
        # successive edits sharing the same timestamp would be discarded.
        entry.lamport = self.tick()
        won = self.put_entry(entry)
        return (won or added_event), entry

    @_synchronized
    def get_entry(self, anime_id: Any) -> Optional[Entry]:
        row = self.db.execute(
            "SELECT box FROM entries WHERE anime_key=?", (str(anime_id),)
        ).fetchone()
        return Entry.from_dict(self._open(row[0])) if row else None

    @_synchronized
    def entries(self, status: Optional[str] = None) -> List[Entry]:
        rows = self.db.execute("SELECT box FROM entries").fetchall()
        result = [Entry.from_dict(self._open(r[0])) for r in rows]
        if status:
            result = [e for e in result if e.status == status]
        return sorted(result, key=lambda e: (-e.updated_ms, str(e.anime_id)))

    # -- events ------------------------------------------------------------- #
    @_synchronized
    def add_event(self, event: EpisodeEvent) -> bool:
        event.validate()
        key = "|".join(map(str, event.key))
        try:
            self.db.execute(
                "INSERT INTO events(event_key,box) VALUES(?,?)",
                (key, self._seal(event.to_dict())),
            )
        except sqlite3.IntegrityError:
            return False
        self.db.commit()
        return True

    @_synchronized
    def events(self) -> List[EpisodeEvent]:
        rows = self.db.execute("SELECT box FROM events").fetchall()
        return [EpisodeEvent.from_dict(self._open(r[0])) for r in rows]

    # -- peer registry ------------------------------------------------------ #
    @_synchronized
    def add_peer(
        self,
        device_id: str,
        x_pub: str,
        ed_pub: str,
        addr: str,
        port: int,
        salt: bytes,
        pin_ok: bool,
    ) -> None:
        if not pin_ok:
            raise ValueError("refusing to pair without PIN verification")
        self.db.execute(
            "INSERT INTO peers(device_id,x_pub,ed_pub,addr,port,salt_hex,pin_ok,created) "
            "VALUES(?,?,?,?,?,?,1,?) ON CONFLICT(device_id) DO UPDATE SET "
            "x_pub=excluded.x_pub, ed_pub=excluded.ed_pub, addr=excluded.addr, "
            "port=excluded.port, salt_hex=excluded.salt_hex, pin_ok=1",
            (device_id, x_pub, ed_pub, addr, port, salt.hex(), int(time.time())),
        )
        self.db.commit()

    @_synchronized
    def peer(self, device_id: str) -> Optional[Dict]:
        row = self.db.execute(
            "SELECT device_id,x_pub,ed_pub,addr,port,salt_hex FROM peers "
            "WHERE device_id=? AND pin_ok=1",
            (device_id,),
        ).fetchone()
        if not row:
            return None
        return {
            "device_id": row[0],
            "x_pub": row[1],
            "ed_pub": row[2],
            "addr": row[3],
            "port": row[4],
            "salt": bytes.fromhex(row[5]),
        }

    @_synchronized
    def peers(self) -> List[Dict]:
        rows = self.db.execute(
            "SELECT device_id,x_pub,ed_pub,addr,port,salt_hex FROM peers WHERE pin_ok=1"
        ).fetchall()
        return [
            {
                "device_id": r[0],
                "x_pub": r[1],
                "ed_pub": r[2],
                "addr": r[3],
                "port": r[4],
                "salt": bytes.fromhex(r[5]),
            }
            for r in rows
        ]

    # -- sync payloads ------------------------------------------------------ #
    @_synchronized
    def export_payload(self) -> Dict:
        return {"entries": [e.to_dict() for e in self.entries()], "events": [e.to_dict() for e in self.events()]}

    @_synchronized
    def merge_payload(self, payload: Dict) -> Tuple[int, int]:
        """Merge a verified remote payload. Returns (entries_applied, events_added)."""
        if not isinstance(payload, dict):
            raise ValueError("invalid payload")
        applied = added = 0
        for raw in payload.get("entries", [])[:100_000]:
            try:
                if self.put_entry(Entry.from_dict(raw)):
                    applied += 1
            except (ValueError, KeyError, TypeError):
                continue  # never let one hostile record abort a merge
        for raw in payload.get("events", [])[:1_000_000]:
            try:
                if self.add_event(EpisodeEvent.from_dict(raw)):
                    added += 1
            except (ValueError, KeyError, TypeError):
                continue
        return applied, added

    @_synchronized
    def close(self) -> None:
        self.db.close()
