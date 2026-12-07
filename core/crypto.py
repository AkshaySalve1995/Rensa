"""Cryptographic primitives for Rensa.

Design goals:
  * No account, no server-side secret.
  * Devices pair with a QR code + a short out-of-band PIN (Brave-sync style).
  * All sync traffic is end-to-end encrypted and signed.
  * Local database payloads are encrypted at rest.

Uses only well-reviewed primitives from `cryptography`:
  X25519 ECDH -> HKDF-SHA256 -> AES-256-GCM, plus Ed25519 signatures.
"""
from __future__ import annotations

import base64
import hashlib
import hmac
import json
import re
import secrets
import time
from dataclasses import dataclass
from typing import Any, Dict, Optional

from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric.ed25519 import (
    Ed25519PrivateKey,
    Ed25519PublicKey,
)
from cryptography.hazmat.primitives.asymmetric.x25519 import (
    X25519PrivateKey,
    X25519PublicKey,
)
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.hashes import SHA256
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

PAYLOAD_VERSION = 1
_PIN_INFO = b"rensa-pairing-pin-v1"
_KEY_INFO = b"rensa-sync-key-v1"


# --------------------------------------------------------------------------- #
# Encoding helpers                                                            #
# --------------------------------------------------------------------------- #
def b64e(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def b64d(text: str) -> bytes:
    if not re.fullmatch(r"[A-Za-z0-9_-]+", text or ""):
        raise ValueError("invalid base64url value")
    return base64.urlsafe_b64decode(text + "=" * (-len(text) % 4))


# --------------------------------------------------------------------------- #
# Device identity                                                             #
# --------------------------------------------------------------------------- #
@dataclass
class DeviceIdentity:
    """A device's long-term identity. Store this file with 0600 permissions."""

    device_id: str
    name: str
    x_priv: X25519PrivateKey
    ed_priv: Ed25519PrivateKey
    pair_pin: str = ""
    relay_secret: str = ""

    @classmethod
    def generate(cls, name: str) -> "DeviceIdentity":
        x = X25519PrivateKey.generate()
        ed = Ed25519PrivateKey.generate()
        pub_bytes = ed.public_key().public_bytes(
            encoding=serialization.Encoding.Raw,
            format=serialization.PublicFormat.Raw,
        )
        return cls(
            device_id=hashlib.sha256(pub_bytes).hexdigest()[:16],
            name=name,
            x_priv=x,
            ed_priv=ed,
        )

    @property
    def x_pub_b64(self) -> str:
        return b64e(
            self.x_priv.public_key().public_bytes(
                encoding=serialization.Encoding.Raw,
                format=serialization.PublicFormat.Raw,
            )
        )

    @property
    def ed_pub_b64(self) -> str:
        return b64e(
            self.ed_priv.public_key().public_bytes(
                encoding=serialization.Encoding.Raw,
                format=serialization.PublicFormat.Raw,
            )
        )

    def to_dict(self) -> Dict[str, str]:
        """Export for local storage. Never transmit the private keys."""
        return {
            "device_id": self.device_id,
            "name": self.name,
            "x_priv": b64e(
                self.x_priv.private_bytes(
                    encoding=serialization.Encoding.Raw,
                    format=serialization.PrivateFormat.Raw,
                    encryption_algorithm=serialization.NoEncryption(),
                )
            ),
            "ed_priv": b64e(
                self.ed_priv.private_bytes(
                    encoding=serialization.Encoding.Raw,
                    format=serialization.PrivateFormat.Raw,
                    encryption_algorithm=serialization.NoEncryption(),
                )
            ),
            "pair_pin": self.pair_pin,
            "relay_secret": self.relay_secret,
        }

    @classmethod
    def from_dict(cls, data: Dict[str, str]) -> "DeviceIdentity":
        return cls(
            device_id=data["device_id"],
            name=data["name"],
            x_priv=X25519PrivateKey.from_private_bytes(b64d(data["x_priv"])),
            ed_priv=Ed25519PrivateKey.from_private_bytes(b64d(data["ed_priv"])),
            pair_pin=data.get("pair_pin", ""),
            relay_secret=data.get("relay_secret", ""),
        )

    # -- pairing ------------------------------------------------------------ #
    def pairing_payload(self, addr: str, port: int, pin: str = "", relay: str = "") -> str:
        """JSON to encode as a QR code on the pairing device."""
        if not re.fullmatch(r"[A-Za-z0-9.:_-]+", addr):
            raise ValueError("invalid address")
        if not 1 <= port <= 65535:
            raise ValueError("invalid port")
        payload: Dict[str, Any] = {
            "v": PAYLOAD_VERSION,
            "name": self.name[:64],
            "device_id": self.device_id,
            "x_pub": self.x_pub_b64,
            "ed_pub": self.ed_pub_b64,
            "addr": addr,
            "port": port,
        }
        if pin:
            payload["pin"] = pin
        if relay:
            payload["relay"] = relay
        return json.dumps(payload, separators=(",", ":"))

    def pin_for(self, peer_x_pub_b64: str) -> str:
        """Short code both devices derive independently from the ECDH secret.

        The QR code contains only public keys, so an observer cannot compute
        this PIN. The user confirms it out loud / by eye on the second device.
        """
        shared = self.x_priv.exchange(X25519PublicKey.from_public_bytes(b64d(peer_x_pub_b64)))
        digest = hmac.new(shared, _PIN_INFO, hashlib.sha256).digest()
        number = int.from_bytes(digest[:8], "big") % 1_000_000
        return f"{number:06d}"

    def derive_key(self, peer_x_pub_b64: str, salt: bytes) -> bytes:
        shared = self.x_priv.exchange(X25519PublicKey.from_public_bytes(b64d(peer_x_pub_b64)))
        return HKDF(
            algorithm=SHA256(),
            length=32,
            salt=salt,
            info=_KEY_INFO,
        ).derive(shared)

    # -- local at-rest key -------------------------------------------------- #
    def local_key(self, salt: bytes) -> bytes:
        raw = self.ed_priv.private_bytes(
            encoding=serialization.Encoding.Raw,
            format=serialization.PrivateFormat.Raw,
            encryption_algorithm=serialization.NoEncryption(),
        )
        return HKDF(algorithm=SHA256(), length=32, salt=salt, info=b"rensa-local-v1").derive(raw)

    # -- signatures --------------------------------------------------------- #
    def sign(self, message: bytes) -> bytes:
        return self.ed_priv.sign(message)

    @staticmethod
    def verify(ed_pub_b64: str, message: bytes, signature: bytes) -> bool:
        try:
            key = Ed25519PublicKey.from_public_bytes(b64d(ed_pub_b64))
            key.verify(signature, message)
            return True
        except Exception:
            return False


# --------------------------------------------------------------------------- #
# Authenticated encryption                                                    #
# --------------------------------------------------------------------------- #
def encrypt(key: bytes, plaintext: bytes, aad: bytes = b"") -> Dict[str, str]:
    if len(key) != 32:
        raise ValueError("key must be 32 bytes")
    nonce = secrets.token_bytes(12)
    ct = AESGCM(key).encrypt(nonce, plaintext, aad or None)
    return {"v": PAYLOAD_VERSION, "n": b64e(nonce), "c": b64e(ct)}


def decrypt(key: bytes, blob: Dict[str, str], aad: bytes = b"") -> bytes:
    if blob.get("v") != PAYLOAD_VERSION:
        raise ValueError("unsupported payload version")
    nonce, ct = b64d(blob["n"]), b64d(blob["c"])
    if len(nonce) != 12:
        raise ValueError("invalid nonce")
    return AESGCM(key).decrypt(nonce, ct, aad or None)


# --------------------------------------------------------------------------- #
# Signed + encrypted sync envelopes                                           #
# --------------------------------------------------------------------------- #
def make_envelope(
    identity: DeviceIdentity,
    key: bytes,
    payload: Dict[str, Any],
    *,
    salt: bytes,
    to: str = "",
) -> Dict[str, Any]:
    body = json.dumps(
        {
            "device_id": identity.device_id,
            "to": to,
            "ts": time.time(),
            "nonce": secrets.token_hex(16),
            "payload": payload,
        },
        sort_keys=True,
        separators=(",", ":"),
    ).encode("utf-8")
    signature = identity.sign(body)
    aad = identity.device_id.encode("ascii") + b"|" + salt
    return {
        # `kid`/`to` are non-secret routing hints. They are cryptographically
        # bound to the ciphertext through `aad`, so tampering fails decryption.
        "kid": identity.device_id,
        "to": to,
        "sig": b64e(signature),
        "ed_pub": identity.ed_pub_b64,
        "aad": b64e(aad),
        "box": encrypt(key, body, aad),
    }


def open_envelope(
    envelope: Dict[str, Any],
    key: bytes,
    *,
    max_age_seconds: float = 300.0,
    seen_nonces: Optional[set] = None,
) -> Dict[str, Any]:
    """Verify signature and decrypt. Raises on ANY tampering or replay."""
    aad_b64 = envelope["aad"]
    aad = b64d(aad_b64)
    expected_device, _, salt = aad.partition(b"|")
    if not expected_device or not salt:
        raise ValueError("malformed AAD")
    if envelope.get("kid") and envelope["kid"].encode("ascii") != expected_device:
        raise ValueError("kid/AAD mismatch")

    # Signature is over the plaintext body, which we can only trust after
    # decryption; the AEAD tag already binds ciphertext to this exact AAD.
    body = decrypt(key, envelope["box"], aad)
    if not DeviceIdentity.verify(envelope["ed_pub"], body, b64d(envelope["sig"])):
        raise ValueError("invalid signature")

    obj = json.loads(body)
    if obj["device_id"].encode("ascii") != expected_device:
        raise ValueError("device identity mismatch")
    if envelope.get("to") and obj.get("to") != envelope["to"]:
        raise ValueError("recipient mismatch")
    age = abs(time.time() - float(obj["ts"]))
    if age > max_age_seconds:
        raise ValueError("stale envelope (possible replay)")
    nonce = obj["nonce"]
    if seen_nonces is not None:
        if nonce in seen_nonces:
            raise ValueError("replayed nonce")
        seen_nonces.add(nonce)
    return obj
