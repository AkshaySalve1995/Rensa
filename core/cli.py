"""Reference CLI - demonstrates every core feature without a UI."""
from __future__ import annotations

import argparse
import json
import os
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
        identity = DeviceIdentity.from_dict(json.loads(ident_path.read_text()))
    else:
        identity = DeviceIdentity.generate(name)
        ident_path.write_text(json.dumps(identity.to_dict()))
        os.chmod(ident_path, 0o600)
    store = Store(str(root / "library.db"), identity.local_key(b"rensa-sqlite-at-rest-v1"))
    return identity, store


def lan_ip() -> str:
    """Best-effort local network address for the QR code."""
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
    sub.add_parser("qr")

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
    sub.add_parser("serve")

    args = parser.parse_args(argv)
    root = Path(args.root)
    identity, store = load_device(root, args.name)

    if args.cmd == "show":
        show(store)
    elif args.cmd == "qr":
        print(json.dumps({"qr": identity.pairing_payload(lan_ip(), 47778),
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
