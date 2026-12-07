"""Account-free, end-to-end encrypted device-to-device sync.

Pairing: device A shows a QR payload; device B derives the same 6-digit PIN
from X25519 ECDH and the user confirms it out-of-band. Only paired devices
can decrypt anything. All traffic stays on the local network.
"""
from __future__ import annotations

import hashlib
import json
import socket
import threading
import time
import urllib.error
from pathlib import Path
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any, Dict, List, Optional, Tuple

from .crypto import (
    DeviceIdentity,
    make_envelope,
    open_envelope,
)
from .detector import detect
from .store import Store

MAX_BODY = 8 * 1024 * 1024
SYNC_PATH = "/rensa/v1/sync"
DISCOVERY_PORT = 47777
DISCOVERY_MAGIC = b"RENSA1"


def pairing_salt(device_a: str, device_b: str) -> bytes:
    """Deterministic shared salt, identical on both devices."""
    pair = "|".join(sorted([device_a, device_b])).encode("ascii")
    return hashlib.sha256(pair).digest()[:16]


class Peer:
    """A local device participating in a sync chain."""

    def __init__(self, identity: DeviceIdentity, store: Store, port: int = 47778):
        self.identity = identity
        self.store = store
        self.port = port
        self.web_root = Path(__file__).resolve().parent.parent / "web"
        self._seen: set = set()
        self._seen_lock = threading.Lock()

    @staticmethod
    def _loopback(handler: BaseHTTPRequestHandler) -> bool:
        addr = handler.client_address[0] if handler.client_address else ""
        return addr in {"127.0.0.1", "::1"}

    def local_state(self) -> Dict[str, Any]:
        return {
            "device_id": self.identity.device_id,
            "name": self.identity.name,
            "entries": [e.to_dict() for e in self.store.entries()],
            "events": [e.to_dict() for e in self.store.events()],
            "peers": [p["device_id"] for p in self.store.peers()],
        }

    def _handle_entry(self, handler: BaseHTTPRequestHandler) -> None:
        """Manually add an anime from the local UI (no account required)."""
        if not self._loopback(handler):
            handler.send_response(403)
            handler.end_headers()
            return
        try:
            length = int(handler.headers.get("Content-Length", "0"))
            if not 0 < length <= 16_384:
                raise ValueError("bad length")
            payload = json.loads(handler.rfile.read(length))
            from .models import Entry

            entry = Entry(
                anime_id=payload["anime_id"],
                title=payload["title"],
                status=payload.get("status", "watch_later"),
                total=int(payload.get("total", 0) or 0),
                device_id=self.identity.device_id,
            )
            entry.validate()
        except (ValueError, KeyError, TypeError):
            handler.send_response(400)
            handler.end_headers()
            return
        self.store.put_entry(entry)
        body = b'{"ok":true}'
        handler.send_response(200)
        handler.send_header("Content-Type", "application/json")
        handler.send_header("Content-Length", str(len(body)))
        handler.end_headers()
        handler.wfile.write(body)

    # -- pairing ------------------------------------------------------------ #
    def pair(self, qr_json: str, pin: str) -> Dict[str, Any]:
        """Pair with a device from its QR payload after verifying the PIN."""
        try:
            info = json.loads(qr_json)
            if info.get("v") != 1:
                raise ValueError("unsupported pairing version")
            embedded = info.get("pin", "")
            expected_pin = embedded if embedded else self.identity.pin_for(info["x_pub"])
        except (ValueError, KeyError, TypeError) as exc:
            raise ValueError("invalid pairing payload") from exc
        if not isinstance(pin, str) or not _constant_eq(pin.strip(), expected_pin):
            raise ValueError("PIN mismatch - possible man-in-the-middle")

        salt = pairing_salt(self.identity.device_id, info["device_id"])
        self.store.add_peer(
            device_id=info["device_id"],
            x_pub=info["x_pub"],
            ed_pub=info["ed_pub"],
            addr=info["addr"],
            port=int(info["port"]),
            salt=salt,
            pin_ok=True,
        )
        return self.store.peer(info["device_id"])

    def _key_for(self, device_id: str) -> Optional[bytes]:
        peer = self.store.peer(device_id)
        if not peer:
            return None
        return self.identity.derive_key(peer["x_pub"], peer["salt"])

    # -- envelopes ---------------------------------------------------------- #
    def envelope_for(self, device_id: str) -> Optional[Dict[str, Any]]:
        key = self._key_for(device_id)
        if key is None:
            return None
        return make_envelope(
            self.identity,
            key,
            self.store.export_payload(),
            salt=pairing_salt(self.identity.device_id, device_id),
        )

    def receive(self, envelope: Dict[str, Any]) -> Tuple[int, int]:
        """Verify + decrypt + merge a remote envelope. Raises on any attack."""
        if not isinstance(envelope, dict):
            raise ValueError("invalid envelope")
        kid = envelope.get("kid")
        peer = self.store.peer(str(kid)) if kid else None
        if not peer:
            raise ValueError("unknown peer")
        if envelope.get("ed_pub") != peer["ed_pub"]:
            raise ValueError("peer identity changed - unpair and re-pair")
        key = self._key_for(peer["device_id"])
        if key is None:
            raise ValueError("no key")
        with self._seen_lock:
            obj = open_envelope(envelope, key, seen_nonces=self._seen)
        if obj.get("device_id") != peer["device_id"]:
            raise ValueError("device mismatch")
        return self.store.merge_payload(obj.get("payload", {}))

    # -- active sync -------------------------------------------------------- #
    def sync_with(self, peer: Dict[str, Any], timeout: float = 15.0) -> Tuple[int, int]:
        """Exchange libraries with one paired peer. Returns (applied, added)."""
        env = self.envelope_for(peer["device_id"])
        if env is None:
            raise ValueError("not paired")
        url = f"http://{peer['addr']}:{peer['port']}{SYNC_PATH}"
        request = urllib.request.Request(
            url,
            data=json.dumps(env).encode("utf-8"),
            headers={"Content-Type": "application/json"},
            method="POST",
        )
        try:
            with urllib.request.urlopen(request, timeout=timeout) as response:
                raw = response.read(MAX_BODY + 1)
        except (urllib.error.URLError, TimeoutError, OSError) as exc:
            raise ConnectionError(str(exc)) from exc
        if len(raw) > MAX_BODY:
            raise ValueError("response too large")
        remote = json.loads(raw)
        return self.receive(remote)

    def sync_all(self) -> Dict[str, Tuple[int, int]]:
        results = {}
        for peer in self.store.peers():
            try:
                results[peer["device_id"]] = self.sync_with(peer)
            except (ConnectionError, ValueError) as exc:
                results[peer["device_id"]] = str(exc)
        return results

    # -- LAN discovery (informational only, never authorizes) --------------- #
    def announce(self) -> None:
        payload = DISCOVERY_MAGIC + json.dumps(
            {"name": self.identity.name, "device_id": self.identity.device_id, "port": self.port}
        ).encode("utf-8")
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        try:
            sock.sendto(payload, ("255.255.255.255", DISCOVERY_PORT))
        finally:
            sock.close()

    @staticmethod
    def listen_announcements(seconds: float = 5.0) -> List[Dict[str, Any]]:
        found: List[Dict[str, Any]] = []
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        sock.bind(("0.0.0.0", DISCOVERY_PORT))
        sock.settimeout(0.5)
        deadline = time.time() + seconds
        try:
            while time.time() < deadline:
                try:
                    data, addr = sock.recvfrom(2048)
                except socket.timeout:
                    continue
                if not data.startswith(DISCOVERY_MAGIC) or len(data) > 2048:
                    continue
                try:
                    info = json.loads(data[len(DISCOVERY_MAGIC):])
                    info["addr"] = addr[0]
                    if all(k in info for k in ("name", "device_id", "port")):
                        found.append(info)
                except ValueError:
                    continue
        finally:
            sock.close()
        return found

    # -- local companion bridge -------------------------------------------- #
    def handle_progress(self, payload: Dict[str, Any]) -> bool:
        """Accept a detection from the local browser extension.

        This endpoint is loopback-only and never accepts video content - only
        an anime id (or Miruro identifier), episode number and optional title.
        """
        from .models import Detection

        url = payload.get("url", "")
        detection = detect(url, page_title=payload.get("title", ""),
                           external_links=payload.get("links", ""))
        if detection is None or not detection.is_watch_page or detection.episode is None:
            raise ValueError("not a Miruro watch page")
        anime_id = payload.get("anilist_id")
        if anime_id is None:
            # Stable fallback key derived from the Miruro content identifier.
            anime_id = "miruro-" + hashlib.sha256(
                detection.identifier.encode("utf-8")
            ).hexdigest()[:16]
        _, entry = self.store.mark_progress(
            anime_id,
            detection.episode,
            device_id=self.identity.device_id,
            title=detection.title or payload.get("title") or str(anime_id),
        )
        return entry is not None

    def _handle_progress(self, handler: BaseHTTPRequestHandler) -> None:
        client_ip = handler.client_address[0] if handler.client_address else ""
        if client_ip not in {"127.0.0.1", "::1"}:
            handler.send_response(403)
            handler.end_headers()
            return
        try:
            length = int(handler.headers.get("Content-Length", "0"))
            if not 0 < length <= 16_384:
                raise ValueError("bad length")
            payload = json.loads(handler.rfile.read(length))
            self.handle_progress(payload)
            body = b'{"ok":true}'
            code = 200
        except (ValueError, KeyError, TypeError):
            body, code = b'{"ok":false}', 400
        handler.send_response(code)
        handler.send_header("Content-Type", "application/json")
        handler.send_header("Access-Control-Allow-Origin", "http://127.0.0.1")
        handler.send_header("Content-Length", str(len(body)))
        handler.end_headers()
        handler.wfile.write(body)

    def _handle_pairback(self, handler: BaseHTTPRequestHandler) -> None:
        """A phone that scanned our QR can register itself with us."""
        try:
            length = int(handler.headers.get("Content-Length", "0"))
            if not 0 < length <= 16_384:
                raise ValueError("bad length")
            payload = json.loads(handler.rfile.read(length))
            self.pair(payload["qr"], payload["pin"])
            body, code = b'{"ok":true}', 200
        except (ValueError, KeyError, TypeError):
            body, code = b'{"ok":false}', 400
        handler.send_response(code)
        handler.send_header("Content-Type", "application/json")
        handler.send_header("Access-Control-Allow-Origin", "*")
        handler.send_header("Content-Length", str(len(body)))
        handler.end_headers()
        handler.wfile.write(body)

    def _handle_pair(self, handler: BaseHTTPRequestHandler) -> None:
        if not self._loopback(handler):
            handler.send_response(403)
            handler.end_headers()
            return
        try:
            length = int(handler.headers.get("Content-Length", "0"))
            if not 0 < length <= 16_384:
                raise ValueError("bad length")
            payload = json.loads(handler.rfile.read(length))
            self.pair(payload["qr"], payload["pin"])
            body = b'{"ok":true}'
            code = 200
        except (ValueError, KeyError, TypeError):
            body, code = b'{"ok":false}', 400
        handler.send_response(code)
        handler.send_header("Content-Type", "application/json")
        handler.send_header("Content-Length", str(len(body)))
        handler.end_headers()
        handler.wfile.write(body)

    def _handle_mark(self, handler: BaseHTTPRequestHandler) -> None:
        if not self._loopback(handler):
            handler.send_response(403)
            handler.end_headers()
            return
        try:
            length = int(handler.headers.get("Content-Length", "0"))
            if not 0 < length <= 16_384:
                raise ValueError("bad length")
            payload = json.loads(handler.rfile.read(length))
            self.store.mark_progress(
                payload["anime_id"], int(payload["episode"]),
                device_id=self.identity.device_id,
                title=payload.get("title"),
            )
            body = b'{"ok":true}'
            code = 200
        except (ValueError, KeyError, TypeError):
            body, code = b'{"ok":false}', 400
        handler.send_response(code)
        handler.send_header("Content-Type", "application/json")
        handler.send_header("Content-Length", str(len(body)))
        handler.end_headers()
        handler.wfile.write(body)

    # -- HTTP server -------------------------------------------------------- #
    def make_server(self) -> ThreadingHTTPServer:
        peer = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args: Any) -> None:
                return

            def _reply(self, code: int, body: bytes = b"") -> None:
                self.send_response(code)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                if body:
                    self.wfile.write(body)

            def do_GET(self) -> None:  # noqa: N802
                if self.path in ("/", "/index.html"):
                    try:
                        body = (peer.web_root / "index.html").read_bytes()
                        self.send_response(200)
                        self.send_header("Content-Type", "text/html; charset=utf-8")
                    except OSError:
                        body = b"not found"
                        self.send_response(404)
                        self.send_header("Content-Type", "text/plain")
                elif self.path == "/rensa/v1/state":
                    if not peer._loopback(self):
                        self.send_response(403)
                        self.end_headers()
                        return
                    body = json.dumps(peer.local_state()).encode("utf-8")
                    self.send_response(200)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Access-Control-Allow-Origin", "*")
                else:
                    self.send_response(404)
                    body = b""
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                if body:
                    self.wfile.write(body)

            def do_POST(self) -> None:  # noqa: N802
                if self.path == "/rensa/v1/pairback":
                    peer._handle_pairback(self)
                    return
                if self.path == "/rensa/v1/sync-now":
                    results = peer.sync_all()
                    body = json.dumps(results, default=str).encode("utf-8")
                    handler.send_response(200)
                    handler.send_header("Content-Type", "application/json")
                    handler.send_header("Content-Length", str(len(body)))
                    handler.end_headers()
                    handler.wfile.write(body)
                    return
                if self.path == "/rensa/v1/pair":
                    peer._handle_pair(self)
                    return
                if self.path == "/rensa/v1/mark":
                    peer._handle_mark(self)
                    return
                if self.path == "/rensa/v1/entry":
                    peer._handle_entry(self)
                    return
                if self.path == "/rensa/v1/progress":
                    peer._handle_progress(self)
                    return
                if self.path != SYNC_PATH:
                    self._reply(404)
                    return
                try:
                    length = int(self.headers.get("Content-Length", "0"))
                except ValueError:
                    self._reply(400)
                    return
                if length <= 0 or length > MAX_BODY:
                    self._reply(413 if length > MAX_BODY else 400)
                    return
                raw = self.rfile.read(length)
                try:
                    envelope = json.loads(raw)
                    applied, added = peer.receive(envelope)
                    kid = str(envelope.get("kid", ""))
                    reply = peer.envelope_for(kid)
                    if reply is None:
                        self._reply(403)
                        return
                    self._reply(200, json.dumps(reply).encode("utf-8"))
                except (ValueError, KeyError, TypeError):
                    self._reply(400)

        return ThreadingHTTPServer(("0.0.0.0", self.port), Handler)


def _constant_eq(a: str, b: str) -> bool:
    from hmac import compare_digest

    return compare_digest(a, b)
