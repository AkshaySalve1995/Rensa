#!/usr/bin/env python3
"""Publish a new Rensa APK as a GitHub Release for in-app updates.

Usage:
  GITHUB_TOKEN=<pat-with-repo-scope> python3 scripts/release.py v0.2 "notes"
"""
import json
import os
import subprocess
import sys
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
REPO = "AkshaySalve1995/Rensa"
APK = ROOT / "android/app/build/outputs/apk/debug/app-debug.apk"


def api(path: str, method: str = "GET", payload: dict | None = None, headers: dict | None = None):
    url = f"https://api.github.com/repos/{REPO}{path}"
    data = json.dumps(payload).encode() if payload is not None else None
    h = {"Accept": "application/vnd.github+json",
         "Authorization": f"Bearer {os.environ['GITHUB_TOKEN']}"}
    h.update(headers or {})
    req = urllib.request.Request(url, data=data, headers=h, method=method)
    with urllib.request.urlopen(req, timeout=60) as r:
        return json.loads(r.read().decode())


def main() -> int:
    if len(sys.argv) < 2:
        print("usage: release.py <tag> [notes]")
        return 1
    tag = sys.argv[1]
    notes = sys.argv[2] if len(sys.argv) > 2 else "Rensa update"
    if "GITHUB_TOKEN" not in os.environ:
        print("set GITHUB_TOKEN first")
        return 1
    print("building APK...")
    subprocess.run(["./gradlew", "assembleDebug"], cwd=ROOT / "android", check=True)
    if not APK.exists():
        print("APK not found", APK)
        return 1
    print("creating release", tag)
    try:
        release = api("/releases", "POST", {
            "tag_name": tag, "name": f"Rensa {tag}", "body": notes,
            "draft": False, "prerelease": False,
        })
    except Exception as exc:
        print("release creation failed:", exc)
        return 1
    upload_url = release["upload_url"].split("{")[0]
    upload = f"{upload_url}?name=rensa.apk"
    req = urllib.request.Request(
        upload, data=APK.read_bytes(), method="POST",
        headers={"Authorization": f"Bearer {os.environ['GITHUB_TOKEN']}",
                 "Content-Type": "application/vnd.android.package-archive"})
    with urllib.request.urlopen(req, timeout=120) as r:
        print("uploaded:", r.status)
    print(release["html_url"])
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
