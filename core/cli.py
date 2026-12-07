"""Reference CLI - demonstrates every core feature without a UI."""
from __future__ import annotations

import argparse
import base64
import json
import os
import secrets
import socket
import sys
import time
from pathlib import Path

from .crypto import DeviceIdentity
from .detector import detect
from .metadata import MetadataClient
from .models import WatchStatus
from .store import Store
from .sync import Peer


def load_device(root: Path, name: str) -> tuple:
    root.mkdir(parents=True, exist_ok=True)
    ident_path = root / "identity.json"
    if ident_path.exists():
        data = json.loads(ident_path.read_text())
        changed = False
        if not data.get("pair_pin"):
            data["pair_pin"] = f"{secrets.randbelow(1_000_000):06d}"
            changed = True
        if not data.get("relay_secret"):
            data["relay_secret"] = base64.urlsafe_b64encode(os.urandom(16)).decode().rstrip("=")
            changed = True
        identity = DeviceIdentity.from_dict(data)
        if changed:
            ident_path.write_text(json.dumps(identity.to_dict()))
    else:
        identity = DeviceIdentity.generate(name)
        identity.pair_pin = f"{secrets.randbelow(1_000_000):06d}"
        identity.relay_secret = base64.urlsafe_b64encode(os.urandom(16)).decode().rstrip("=")
        ident_path.write_text(json.dumps(identity.to_dict()))
        os.chmod(ident_path, 0o600)
    store = Store(str(root / "library.db"), identity.local_key(b"rensa-sqlite-at-rest-v1"))
    return identity, store


def lan_ip() -> str:
    """Prefer a Wi-Fi/LAN address over VPN/USB-tether interfaces."""
    import subprocess

    try:
        out = subprocess.run(
            ["ip", "-4", "-o", "addr", "show", "scope", "global"],
            capture_output=True, text=True, timeout=5,
        ).stdout
        candidates = []
        for line in out.splitlines():
            parts = line.split()
            if len(parts) < 4:
                continue
            iface = parts[1]
            ip = parts[3].split("/")[0]
            candidates.append((iface, ip))
        for iface, ip in candidates:
            if iface.startswith(("wlan", "wlx", "eth", "enp", "eno")):
                return ip
        if candidates:
            return candidates[0][1]
    except (OSError, ValueError):
        pass
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        sock.connect(("8.8.8.8", 80))
        return sock.getsockname()[0]
    except OSError:
        return "127.0.0.1"
    finally:
        sock.close()


def show(store: Store) -> None:
    for label, status in (
        ("WATCHING", WatchStatus.WATCHING.value),
        ("WATCH LATER", WatchStatus.WATCH_LATER.value),
        ("UPCOMING", WatchStatus.UPCOMING.value),
        ("WATCHED", WatchStatus.WATCHED.value),
        ("COMPLETED", WatchStatus.COMPLETED.value),
    ):
        rows = store.entries(status)
        print(f"\n--- {label} ({len(rows)}) ---")
        for e in rows:
            total = f"/{e.total}" if e.total else ""
            print(f"  [{e.anime_id}] {e.title}  ep {e.progress}{total}")

    events = store.events()
    print(f"\n--- WATCHED EPISODES ({len(events)}) ---")
    for ev in events[-10:]:
        print(f"  {ev.anime_id} ep{ev.episode} via {ev.source} @ {ev.device_id}")


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(prog="rensa")
    parser.add_argument("--root", default=str(Path.home() / ".local/share/rensa"))
    parser.add_argument("--name", default="device")
    sub = parser.add_subparsers(dest="cmd", required=True)

    sub.add_parser("show")
    p = sub.add_parser("qr")
    p.add_argument("--addr", help="IP address to put in the QR (override)")

    p = sub.add_parser("watch-later")
    p.add_argument("anilist_id", type=int)
    p.add_argument("title")
    p.add_argument("--total", type=int, default=0)

    p = sub.add_parser("upcoming")
    p.add_argument("anilist_id", type=int)
    p.add_argument("title")
    p.add_argument("--episode", type=int, default=1)
    p.add_argument("--at", type=float, default=0)

    p = sub.add_parser("detect")
    p.add_argument("url")
    p.add_argument("--anilist-id", type=int, default=0)

    p = sub.add_parser("pair")
    p.add_argument("qr_json")
    p.add_argument("pin")

    p = sub.add_parser("pin")
    p.add_argument("qr_json", help="QR JSON shown by the other device")

    sub.add_parser("sync")
    p = sub.add_parser("link", help="start the server and print a pairing QR in one command")
    p.add_argument("--addr", help="LAN IP to put in the QR (auto-detected by default)")

    sub.add_parser("serve")

    args = parser.parse_args(argv)
    root = Path(args.root)
    identity, store = load_device(root, args.name)

    if args.cmd == "show":
        show(store)
    elif args.cmd == "qr":
        address = args.addr or lan_ip()
        print(json.dumps({"qr": identity.pairing_payload(
            address, 47778, identity.pair_pin, identity.relay_secret),
            "note": "give this QR to the other device"}))
    elif args.cmd == "watch-later":
        from .models import Entry

        e = Entry(anime_id=args.anilist_id, title=args.title, total=args.total,
                  status=WatchStatus.WATCH_LATER.value, device_id=identity.device_id)
        store.put_entry(e)
        print("added to watch later")
    elif args.cmd == "upcoming":
        from .models import Entry

        e = Entry(anime_id=args.anilist_id, title=args.title,
                  status=WatchStatus.UPCOMING.value, progress=args.episode - 1,
                  device_id=identity.device_id)
        store.put_entry(e)
        if args.at:
            print(f"airing at {time.strftime('%Y-%m-%d %H:%M', time.localtime(args.at))}")
        print("added to upcoming")
    elif args.cmd == "detect":
        result = detect(args.url)
        if not result:
            print("not a recognized miruro watch page", file=sys.stderr)
            return 1
        print(json.dumps(result.__dict__, indent=2))
        if args.anilist_id:
            _, entry = store.mark_progress(
                args.anilist_id, result.episode, device_id=identity.device_id,
                title=result.title or str(args.anilist_id),
            )
            print(f"progress updated: {entry.title} ep {entry.progress}")
    elif args.cmd == "pair":
        peer = Peer(identity, store).pair(args.qr_json, args.pin)
        print(f"paired with {peer['device_id']} @ {peer['addr']}:{peer['port']}")
    elif args.cmd == "pin":
        info = json.loads(args.qr_json)
        pin = identity.pin_for(info["x_pub"])
        peer = Peer(identity, store).pair(args.qr_json, pin)
        print(json.dumps({"pin": pin, "paired": peer["device_id"],
                          "addr": peer["addr"], "port": peer["port"]}))
    elif args.cmd == "sync":
        print(json.dumps(Peer(identity, store).sync_all(), indent=2, default=str))
    elif args.cmd == "link":
        address = args.addr or lan_ip()
        print("Rensa desktop link — scan this QR with the Android app:")
        print(json.dumps({"qr": identity.pairing_payload(
            address, 47778, identity.pair_pin, identity.relay_secret),
            "note": "scan with Rensa -> Scan QR"}))
        print(f"Desktop link ready on http://{address}:47778 (Ctrl+C to stop)")
        peer = Peer(identity, store)
        try:
            from .relay import RelayClient

            relay = RelayClient(peer, identity.relay_secret)
            if relay.start(identity.pair_pin, address):
                print("Cross-network relay connected — sync works on any network.")
            else:
                print("Relay unavailable (" + relay.error + ") — LAN sync still works.")
        except ImportError:
            print("Install paho-mqtt for cross-network sync: pip install paho-mqtt")
        try:
            server = peer.make_server()
        except OSError:
            print("Port 47778 is already in use — run 'serve' (already running) or stop the other process.")
            return 0
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            server.server_close()
    elif args.cmd == "serve":
        server = Peer(identity, store).make_server()
        print(f"serving on {server.server_address}", flush=True)
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            pass
        finally:
            server.server_close()
    store.close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
