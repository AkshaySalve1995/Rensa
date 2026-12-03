"""Passphrase-encrypted backup, wire-compatible with the Android Backup.kt.

Format: {"v":1,"alg":"pbkdf2-sha256-aes-gcm","salt":b64url,"iv":b64url,"box":b64url}
PBKDF2-HMAC-SHA256, 120000 iterations, 256-bit key, AES-256-GCM.
"""
from __future__ import annotations

import json
import os
from typing import Any, Dict

from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.pbkdf2 import PBKDF2HMAC
from cryptography.hazmat.primitives.hashes import SHA256

from .crypto import b64d, b64e

_ALG = "pbkdf2-sha256-aes-gcm"
_ITERATIONS = 120_000


def _derive(passphrase: str, salt: bytes) -> bytes:
    return PBKDF2HMAC(
        algorithm=SHA256(), length=32, salt=salt, iterations=_ITERATIONS
    ).derive(passphrase.encode("utf-8"))


def encrypt_snapshot(snapshot: Dict[str, Any], passphrase: str) -> bytes:
    salt, iv = os.urandom(16), os.urandom(12)
    key = _derive(passphrase, salt)
    plain = json.dumps(snapshot, sort_keys=True, separators=(",", ":")).encode("utf-8")
    blob = {
        "v": 1,
        "alg": _ALG,
        "salt": b64e(salt),
        "iv": b64e(iv),
        "box": b64e(AESGCM(key).encrypt(iv, plain, None)),
    }
    return json.dumps(blob, separators=(",", ":")).encode("utf-8")


def decrypt_snapshot(blob: bytes, passphrase: str) -> Dict[str, Any]:
    data = json.loads(blob)
    if data.get("v") != 1 or data.get("alg") != _ALG:
        raise ValueError("unsupported backup format")
    salt, iv, ct = b64d(data["salt"]), b64d(data["iv"]), b64d(data["box"])
    if len(salt) != 16 or len(iv) != 12:
        raise ValueError("invalid backup")
    plain = AESGCM(_derive(passphrase, salt)).decrypt(iv, ct, None)
    return json.loads(plain)
