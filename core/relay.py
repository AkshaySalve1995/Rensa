"""Cross-network relay for the desktop core.

Uses a public MQTT broker over TLS. All payloads are already signed and
AES-GCM encrypted by `core.crypto`; the broker only sees a random topic.
"""
from __future__ import annotations

import base64
import hashlib
import hmac
import json
import threading
import time
import uuid
from typing import Any, Dict, Optional

from .crypto import b64d
from .sync import Peer

BROKER = "broker.hivemq.com"
PORT = 8883
TOPIC_PREFIX = "rensa/v1"


def topic_for(relay_key: str) -> str:
    raw = b64d(relay_key)
    digest = hashlib.sha256(raw).digest()[:12]
    return f"{TOPIC_PREFIX}/{digest.hex()}/sync"


def pair_proof(relay_key: str) -> str:
    return hmac.new(b64d(relay_key), b"rensa-pairback-v1", hashlib.sha256).hexdigest()


class RelayClient:
    def __init__(self, peer: Peer, relay_key: str):
        self.peer = peer
        self.relay_key = relay_key
        self.topic = topic_for(relay_key)
        self.received = 0
        self._client = None
        self._error = ""

    def _on_message(self, client, userdata, msg) -> None:  # type: ignore[no-untyped-def]
        try:
            obj = json.loads(msg.payload.decode("utf-8"))
        except Exception:
            return
        if obj.get("type") == "pairback":
            if obj.get("to") == self.peer.identity.device_id and \
                    obj.get("proof") == pair_proof(self.relay_key):
                try:
                    self.peer.pair(obj["qr"], obj.get("pin", ""))
                except Exception:
                    pass
            return
        envelopes = obj.get("envelopes", [])
        for env in envelopes:
            if env.get("kid") == self.peer.identity.device_id:
                continue
            if env.get("to") and env["to"] != self.peer.identity.device_id:
                continue
            try:
                self.peer.receive(json.dumps(env))
                self.received += 1
            except Exception:
                pass

    def publish(self) -> None:
        peers = self.peer.store.peers()
        if not peers or self._client is None:
            return
        envelopes = []
        for p in peers:
            env = self.peer.envelope_for(p["device_id"])
            if env:
                envelopes.append(env)
        if not envelopes:
            return
        payload = json.dumps({"type": "envelopes", "envelopes": envelopes})
        info = self._client.publish(self.topic, payload, qos=1)
        info.wait_for_publish(timeout=10)

    def pair_back(self, peer: Dict[str, Any]) -> None:
        if not peer.get("relay") or self._client is None:
            return
        from .crypto import DeviceIdentity

        ident = self.peer.identity
        qr = ident.pairing_payload(self._addr, 47778, self._pin, peer["relay"])
        payload = json.dumps({
            "type": "pairback", "to": peer["device_id"],
            "proof": pair_proof(peer["relay"]), "qr": qr, "pin": self._pin,
        })
        self._client.publish(topic_for(peer["relay"]), payload, qos=1)

    def start(self, pin: str = "", addr: str = "127.0.0.1") -> bool:
        self._pin = pin
        self._addr = addr
        try:
            import paho.mqtt.client as mqtt
        except ImportError:
            self._error = "paho-mqtt is not installed (pip install paho-mqtt)"
            return False
        try:
            client = mqtt.Client(client_id=f"rensa-{uuid.uuid4().hex[:12]}")
            client.tls_set()
            client.username_pw_set(None, None) if False else None
            client.on_message = self._on_message
            client.connect(BROKER, PORT, keepalive=60)
            client.subscribe(self.topic, qos=1)
            client.loop_start()
            self._client = client
        except Exception as exc:  # network / TLS
            self._error = str(exc)
            return False

        def loop() -> None:
            while True:
                try:
                    self.publish()
                except Exception:
                    pass
                time.sleep(60)

        threading.Thread(target=loop, daemon=True).start()
        return True

    @property
    def error(self) -> str:
        return self._error
