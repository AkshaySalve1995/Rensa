"""Cryptographic security tests: confidentiality, authenticity, replay."""
import os
import sys
import time
import unittest

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

from core.crypto import (
    DeviceIdentity,
    decrypt,
    encrypt,
    make_envelope,
    open_envelope,
)
from core.sync import pairing_salt


class TestCrypto(unittest.TestCase):
    def test_aes_gcm_roundtrip_and_tamper(self):
        identity = DeviceIdentity.generate("phone")
        key = identity.local_key(b"salt")
        blob = encrypt(key, b"secret progress data", b"aad")
        self.assertEqual(decrypt(key, blob, b"aad"), b"secret progress data")
        blob["c"] = blob["c"][:-2] + ("AA" if blob["c"][-2:] != "AA" else "BB")
        with self.assertRaises(Exception):
            decrypt(key, blob, b"aad")
        with self.assertRaises(Exception):
            decrypt(key, encrypt(key, b"x", b"aad"), b"wrong-aad")

    def test_pin_is_symmetric_and_secret(self):
        a = DeviceIdentity.generate("a")
        b = DeviceIdentity.generate("b")
        self.assertEqual(a.pin_for(b.x_pub_b64), b.pin_for(a.x_pub_b64))
        self.assertNotEqual(a.pin_for(b.x_pub_b64), a.pin_for(a.x_pub_b64))
        self.assertRegex(a.pin_for(b.x_pub_b64), r"^\d{6}$")

    def test_shared_key_is_symmetric(self):
        a = DeviceIdentity.generate("a")
        b = DeviceIdentity.generate("b")
        salt = pairing_salt(a.device_id, b.device_id)
        self.assertEqual(a.derive_key(b.x_pub_b64, salt), b.derive_key(a.x_pub_b64, salt))

    def test_envelope_authenticity(self):
        a = DeviceIdentity.generate("a")
        b = DeviceIdentity.generate("b")
        salt = pairing_salt(a.device_id, b.device_id)
        key = a.derive_key(b.x_pub_b64, salt)
        env = make_envelope(a, key, {"entries": [], "events": []}, salt=salt)
        body = open_envelope(env, key)
        self.assertEqual(body["device_id"], a.device_id)

        # Flip one character of ciphertext -> must fail authentication.
        bad = dict(env)
        bad["box"] = dict(env["box"])
        bad["box"]["c"] = ("A" if bad["box"]["c"][0] != "A" else "B") + bad["box"]["c"][1:]
        with self.assertRaises(Exception):
            open_envelope(bad, key)

        # Wrong signing key -> must fail.
        bad2 = dict(env)
        bad2["ed_pub"] = b.ed_pub_b64
        with self.assertRaises(Exception):
            open_envelope(bad2, key)

    def test_replay_detection(self):
        a = DeviceIdentity.generate("a")
        salt = b"1234567890123456"
        key = a.local_key(salt)
        env = make_envelope(a, key, {"hello": 1}, salt=salt)
        seen = set()
        open_envelope(env, key, seen_nonces=seen)
        with self.assertRaises(ValueError):
            open_envelope(env, key, seen_nonces=seen)

    def test_stale_envelope_rejected(self):
        a = DeviceIdentity.generate("a")
        key = a.local_key(b"1234567890123456")
        env = make_envelope(a, key, {"hello": 1}, salt=b"1234567890123456")
        with self.assertRaises(ValueError):
            open_envelope(env, key, max_age_seconds=-1)

    def test_private_keys_never_in_qr(self):
        a = DeviceIdentity.generate("a")
        qr = a.pairing_payload("127.0.0.1", 47778)
        self.assertNotIn("x_priv", qr)
        self.assertNotIn("ed_priv", qr)
        self.assertIn(a.x_pub_b64, qr)


if __name__ == "__main__":
    unittest.main()
