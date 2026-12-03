"""Encrypted backup round-trip and tamper tests (Android-compatible format)."""
import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

from core.backup import decrypt_snapshot, encrypt_snapshot


class TestBackup(unittest.TestCase):
    SNAPSHOT = {
        "entries": [
            {"anime_id": 163139, "title": "Frieren", "status": "watching", "progress": 12, "total": 28}
        ],
        "events": [{"anime_id": 163139, "episode": 12, "method": "share"}],
    }

    def test_roundtrip(self):
        blob = encrypt_snapshot(self.SNAPSHOT, "correct horse battery staple")
        self.assertEqual(decrypt_snapshot(blob, "correct horse battery staple"), self.SNAPSHOT)

    def test_wrong_passphrase_fails(self):
        blob = encrypt_snapshot(self.SNAPSHOT, "right")
        with self.assertRaises(Exception):
            decrypt_snapshot(blob, "wrong")

    def test_tamper_fails(self):
        import base64
        import json

        blob = json.loads(encrypt_snapshot(self.SNAPSHOT, "pw"))
        raw = bytearray(base64.urlsafe_b64decode(blob["box"] + "=="))
        raw[0] ^= 1
        blob["box"] = base64.urlsafe_b64encode(bytes(raw)).rstrip(b"=").decode()
        with self.assertRaises(Exception):
            decrypt_snapshot(json.dumps(blob).encode(), "pw")

    def test_plaintext_not_leaked(self):
        blob = encrypt_snapshot(self.SNAPSHOT, "pw")
        self.assertNotIn(b"Frieren", blob)


if __name__ == "__main__":
    unittest.main()
