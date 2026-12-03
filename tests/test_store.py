"""Storage, encryption-at-rest, CRDT convergence, and input validation."""
import os
import sqlite3
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

from core.crypto import DeviceIdentity
from core.models import Entry, WatchStatus
from core.store import Store


class TestStore(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.ident = DeviceIdentity.generate("phone")
        self.store = Store(
            os.path.join(self.tmp.name, "library.db"),
            self.ident.local_key(b"rensa-sqlite-at-rest-v1"),
        )

    def tearDown(self):
        self.store.close()
        self.tmp.cleanup()

    def test_user_data_encrypted_at_rest(self):
        entry = Entry(anime_id=123, title="SUPER SECRET TITLE",
                      note="private note", device_id=self.ident.device_id)
        self.store.put_entry(entry)
        with open(self.store.path, "rb") as fh:
            raw = fh.read()
        self.assertNotIn(b"SUPER SECRET TITLE", raw)
        self.assertNotIn(b"private note", raw)
        self.assertEqual(self.store.get_entry(123).title, "SUPER SECRET TITLE")

    def test_progress_marks_watching_and_completed(self):
        self.store.put_entry(Entry(anime_id=1, title="Show", total=12,
                                   status=WatchStatus.WATCH_LATER.value))
        self.store.mark_progress(1, 5, device_id=self.ident.device_id)
        e = self.store.get_entry(1)
        self.assertEqual(e.status, WatchStatus.WATCHING.value)
        self.assertEqual(e.progress, 5)

        for ep in range(6, 13):
            self.store.mark_progress(1, ep, device_id=self.ident.device_id)
        e = self.store.get_entry(1)
        self.assertEqual(e.status, WatchStatus.COMPLETED.value)
        events = [ev.episode for ev in self.store.events() if ev.anime_id == 1]
        self.assertEqual(sorted(events), list(range(5, 13)))

    def test_event_deduplication(self):
        from core.models import EpisodeEvent

        ev = EpisodeEvent(anime_id=1, episode=3, watched_ms=1000,
                          source="miruro", device_id="phone")
        self.assertTrue(self.store.add_event(ev))
        self.assertFalse(self.store.add_event(ev))

    def test_lww_uses_lamport_then_device(self):
        a = Entry(anime_id=9, title="A", device_id="deviceA", lamport=5)
        b = Entry(anime_id=9, title="B", device_id="deviceB", lamport=5)
        self.assertTrue(self.store.put_entry(a))
        self.assertTrue(self.store.put_entry(b))  # equal clock, higher device id wins
        self.assertEqual(self.store.get_entry(9).title, "B")

    def test_merge_converges_regardless_of_order(self):
        payload_a = {
            "entries": [
                Entry(anime_id=1, title="One", device_id="devA", lamport=1).to_dict(),
                Entry(anime_id=2, title="Two", device_id="devA", lamport=2).to_dict(),
            ],
            "events": [],
        }
        payload_b = {
            "entries": [
                Entry(anime_id=1, title="One-new", device_id="devB", lamport=3).to_dict(),
                Entry(anime_id=3, title="Three", device_id="devB", lamport=1).to_dict(),
            ],
            "events": [],
        }
        self.store.merge_payload(payload_b)
        self.store.merge_payload(payload_a)
        titles = {e.anime_id: e.title for e in self.store.entries()}
        self.assertEqual(titles, {1: "One-new", 2: "Two", 3: "Three"})

    def test_hostile_records_are_skipped(self):
        payload = {
            "entries": [
                {"anime_id": 1, "title": "ok", "device_id": "devA", "lamport": 1},
                {"anime_id": -5, "title": "bad", "device_id": "devA", "lamport": 99},
                {"anime_id": 2, "title": "\x00", "device_id": "devA", "lamport": 1},
            ],
            "events": [{"anime_id": 1, "episode": -1}],
        }
        applied, added = self.store.merge_payload(payload)
        self.assertEqual((applied, added), (1, 0))
        self.assertEqual([e.anime_id for e in self.store.entries()], [1])


if __name__ == "__main__":
    unittest.main()
