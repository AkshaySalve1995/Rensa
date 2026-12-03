"""End-to-end tests: pairing, encrypted LAN sync, tamper and brute-force resistance."""
import os
import socket
import sys
import tempfile
import threading
import unittest

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

from core.crypto import DeviceIdentity
from core.models import Entry, WatchStatus
from core.store import Store
from core.sync import Peer


def free_port():
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    port = s.getsockname()[1]
    s.close()
    return port


class TestSync(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.port_a, self.port_b = free_port(), free_port()
        self.id_a = DeviceIdentity.generate("phone")
        self.id_b = DeviceIdentity.generate("laptop")
        self.store_a = Store(os.path.join(self.tmp.name, "a.db"),
                             self.id_a.local_key(b"rensa-sqlite-at-rest-v1"))
        self.store_b = Store(os.path.join(self.tmp.name, "b.db"),
                             self.id_b.local_key(b"rensa-sqlite-at-rest-v1"))
        self.a = Peer(self.id_a, self.store_a, self.port_a)
        self.b = Peer(self.id_b, self.store_b, self.port_b)

    def tearDown(self):
        for name in ("server_a", "server_b"):
            server = getattr(self, name, None)
            if server is not None:
                server.shutdown()
                server.server_close()
        self.store_a.close()
        self.store_b.close()
        self.tmp.cleanup()

    def pair(self):
        # Each side presents its QR and verifies the PIN derived on the other.
        self.b.pair(self.id_a.pairing_payload("127.0.0.1", self.port_a),
                    self.id_a.pin_for(self.id_b.x_pub_b64))
        self.a.pair(self.id_b.pairing_payload("127.0.0.1", self.port_b),
                    self.id_b.pin_for(self.id_a.x_pub_b64))

    def start_servers(self):
        self.server_a = self.a.make_server()
        self.server_b = self.b.make_server()
        for name in ("server_a", "server_b"):
            t = threading.Thread(target=getattr(self, name).serve_forever, daemon=True)
            t.start()

    def test_pairing_requires_correct_pin(self):
        qr = self.id_a.pairing_payload("127.0.0.1", self.port_a)
        with self.assertRaises(ValueError):
            self.b.pair(qr, "000000" if self.id_a.pin_for(self.id_b.x_pub_b64) != "000000" else "111111")
        self.assertEqual(self.store_b.peers(), [])

    def test_encrypted_sync_and_bidirectional_merge(self):
        self.pair()
        self.start_servers()

        self.store_a.put_entry(Entry(anime_id=123, title="Frieren", total=28,
                                     status=WatchStatus.WATCHING.value,
                                     device_id=self.id_a.device_id))
        self.store_b.put_entry(Entry(anime_id=456, title="Slime", total=24,
                                     status=WatchStatus.WATCH_LATER.value,
                                     device_id=self.id_b.device_id))

        self.a.sync_with(self.store_a.peers()[0])
        self.assertEqual(self.store_b.get_entry(123).title, "Frieren")

        self.b.sync_with(self.store_b.peers()[0])
        self.assertEqual(self.store_a.get_entry(456).title, "Slime")

        # Wire traffic must not contain plaintext titles.
        env = self.a.envelope_for(self.id_b.device_id)
        self.assertNotIn("Frieren", str(env))

    def test_tampered_envelope_rejected(self):
        self.pair()
        env = self.a.envelope_for(self.id_b.device_id)
        env["kid"] = self.id_b.device_id  # route to B
        env["box"]["c"] = ("A" if env["box"]["c"][0] != "A" else "B") + env["box"]["c"][1:]
        with self.assertRaises(Exception):
            self.b.receive(env)

    def test_unpaired_device_rejected(self):
        env = self.a.envelope_for(self.id_b.device_id)
        with self.assertRaises(ValueError):
            self.b.receive(env)

    def test_identity_substitution_rejected(self):
        self.pair()
        env = self.a.envelope_for(self.id_b.device_id)
        env["ed_pub"] = DeviceIdentity.generate("attacker").ed_pub_b64
        with self.assertRaises(ValueError):
            self.b.receive(env)

    def test_web_ui_and_local_state_endpoints(self):
        self.start_servers()
        import json
        import urllib.request

        with urllib.request.urlopen(f"http://127.0.0.1:{self.port_a}/", timeout=5) as r:
            self.assertIn(b"Rensa", r.read())
        with urllib.request.urlopen(f"http://127.0.0.1:{self.port_a}/rensa/v1/state", timeout=5) as r:
            data = json.loads(r.read())
        self.assertEqual(data["device_id"], self.id_a.device_id)

        req = urllib.request.Request(
            f"http://127.0.0.1:{self.port_a}/rensa/v1/entry",
            data=json.dumps({"anime_id": 999, "title": "Manual Show", "status": "watch_later"}).encode(),
            headers={"Content-Type": "application/json"}, method="POST")
        with urllib.request.urlopen(req, timeout=5) as r:
            self.assertEqual(r.status, 200)
        self.assertEqual(self.store_a.get_entry(999).title, "Manual Show")

    def test_local_progress_bridge(self):
        self.start_servers()
        import json
        import urllib.request

        url = ("https://www.miruro.tv/watch/"
               "qsM8VP3YsFM6vf_WAVFC_O7MpoVy-icy/tensei-shitara-slime-datta-ken?ep=19")
        body = json.dumps({"url": url, "title": "That Time I Got Reincarnated as a Slime",
                           "anilist_id": 101280}).encode()
        req = urllib.request.Request(
            f"http://127.0.0.1:{self.port_a}/rensa/v1/progress",
            data=body, headers={"Content-Type": "application/json"}, method="POST")
        with urllib.request.urlopen(req, timeout=5) as r:
            self.assertEqual(r.status, 200)
        entries = self.store_a.entries()
        self.assertEqual(len(entries), 1)
        self.assertEqual(entries[0].progress, 19)
        self.assertEqual(entries[0].status, WatchStatus.WATCHING.value)
        self.assertEqual(len(self.store_a.events()), 1)


if __name__ == "__main__":
    unittest.main()
