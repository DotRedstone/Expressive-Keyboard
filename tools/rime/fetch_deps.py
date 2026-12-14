#!/usr/bin/env python3
"""Fetch and cache native Rime dependencies and rime-ice data (stdlib only).

Downloads:
  * prebuilt arm64-v8a static libraries + headers from fcitx5-android/prebuilt
    (pinned commit) into app/src/main/jni/rime_prebuilt/arm64-v8a/
  * rime-ice (雾凇拼音) full.zip into app/src/main/assets/rime/rime_ice.zip,
    plus a small version stamp (rime_ice.version) that RimeDataManager uses to
    decide when to re-extract.

All outputs are gitignored. Re-running is cheap: valid cached files are kept.

Usage:
  python3 tools/rime/fetch_deps.py [--force] [--skip-rime-ice]
                                   [--rime-ice-url URL] [--rime-ice-sha256 HEX]
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import sys
import tempfile
import time
import urllib.error
import urllib.request
import zipfile
from pathlib import Path

PREBUILT_REPO = "fcitx5-android/prebuilt"
PREBUILT_SHA = "3f987c60ae1485a7b2a2cf7db301726af4700f29"
ABI = "arm64-v8a"

# destination (relative to rime_prebuilt/<abi>/) -> source path inside the prebuilt repo
PREBUILT_FILES: dict[str, str] = {
    "lib/librime.a": f"librime/{ABI}/lib/librime.a",
    "lib/libglog.a": f"glog/{ABI}/lib/libglog.a",
    "lib/libleveldb.a": f"leveldb/{ABI}/lib/libleveldb.a",
    "lib/liblua_static.a": f"lua/{ABI}/lib/liblua_static.a",
    "lib/libmarisa.a": f"marisa/{ABI}/lib/libmarisa.a",
    "lib/libopencc.a": f"opencc/{ABI}/lib/libopencc.a",
    "lib/libyaml-cpp.a": f"yaml-cpp/{ABI}/lib/libyaml-cpp.a",
    "include/rime_api.h": f"librime/{ABI}/include/rime_api.h",
    "include/rime_api_stdbool.h": f"librime/{ABI}/include/rime_api_stdbool.h",
    "include/rime_api_deprecated.h": f"librime/{ABI}/include/rime_api_deprecated.h",
    "include/rime_levers_api.h": f"librime/{ABI}/include/rime_levers_api.h",
}

# OpenCC data for rime-ice's `traditionalization` switch (s2t.json) and its regional variants.
# rime-ice only ships emoji.json/others.txt; librime looks these up in <shared_data_dir>/opencc/.
# destination (relative to assets/rime/opencc/) -> source path inside the prebuilt repo
OPENCC_FILES: dict[str, str] = {
    name: f"opencc/data/{name}"
    for name in (
        "s2t.json", "s2tw.json", "s2twp.json", "s2hk.json",
        "STCharacters.ocd2", "STPhrases.ocd2",
        "TWVariants.ocd2", "TWPhrases.ocd2", "HKVariants.ocd2",
    )
}

RIME_ICE_URL = "https://github.com/iDvel/rime-ice/releases/download/nightly/full.zip"
RIME_ICE_REQUIRED = ("rime_ice.schema.yaml", "default.yaml")

AR_MAGIC = b"!<arch>\n"
LFS_PREFIX = b"version https://git-lfs"
USER_AGENT = "rime-deps-fetcher/1.0"

ROOT = Path(__file__).resolve().parents[2]
PREBUILT_DIR = ROOT / "app/src/main/jni/rime_prebuilt" / ABI
ASSET_DIR = ROOT / "app/src/main/assets/rime"


def log(msg: str) -> None:
    print(msg, flush=True)


def http_get(url: str, retries: int = 3, timeout: int = 120) -> bytes:
    last: Exception | None = None
    for attempt in range(1, retries + 1):
        try:
            req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
            with urllib.request.urlopen(req, timeout=timeout) as r:
                return r.read()
        except (urllib.error.URLError, TimeoutError, ConnectionError) as e:
            last = e
            if isinstance(e, urllib.error.HTTPError) and e.code == 404:
                break
            time.sleep(1.5 * attempt)
    raise RuntimeError(f"download failed: {url}: {last}")


def is_valid(dest: str, data: bytes) -> bool:
    if not data or data.startswith(LFS_PREFIX):
        return False
    if dest.endswith(".a"):
        return data[:8] == AR_MAGIC
    if dest.endswith(".h"):
        return b"\0" not in data[:4096]
    return True


def atomic_write(path: Path, data: bytes) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp = tempfile.mkstemp(dir=path.parent, prefix=path.name + ".")
    try:
        with os.fdopen(fd, "wb") as f:
            f.write(data)
        os.replace(tmp, path)
    except BaseException:
        if os.path.exists(tmp):
            os.unlink(tmp)
        raise


def fetch_prebuilt_file(dest: str, src: str) -> bytes:
    urls = [
        f"https://raw.githubusercontent.com/{PREBUILT_REPO}/{PREBUILT_SHA}/{src}",
        # Git LFS objects are only served from media.githubusercontent.com
        f"https://media.githubusercontent.com/media/{PREBUILT_REPO}/{PREBUILT_SHA}/{src}",
    ]
    for url in urls:
        try:
            data = http_get(url)
        except RuntimeError as e:
            log(f"  ! {e}")
            continue
        if is_valid(dest, data):
            return data
        kind = "Git LFS pointer" if data.startswith(LFS_PREFIX) else "invalid content"
        log(f"  ! {url} returned {kind}; trying next source")
    raise RuntimeError(f"no valid source for {src}")


def fetch_prebuilt(force: bool) -> dict:
    manifest: dict[str, dict] = {}
    for dest, src in PREBUILT_FILES.items():
        path = PREBUILT_DIR / dest
        if path.exists() and not force:
            data = path.read_bytes()
            if is_valid(dest, data):
                log(f"= {dest} (cached, {len(data)} bytes)")
                manifest[dest] = {"src": src, "size": len(data), "sha256": hashlib.sha256(data).hexdigest()}
                continue
            log(f"  ! cached {dest} is invalid, re-downloading")
        log(f"↓ {src}")
        data = fetch_prebuilt_file(dest, src)
        atomic_write(path, data)
        manifest[dest] = {"src": src, "size": len(data), "sha256": hashlib.sha256(data).hexdigest()}
        log(f"✓ {dest} ({len(data)} bytes)")
    info = {"repo": PREBUILT_REPO, "commit": PREBUILT_SHA, "abi": ABI, "files": manifest}
    atomic_write(PREBUILT_DIR / "manifest.json", (json.dumps(info, indent=2, ensure_ascii=False) + "\n").encode())
    return info


def fetch_opencc(force: bool) -> None:
    out_dir = ASSET_DIR / "opencc"
    for dest, src in OPENCC_FILES.items():
        path = out_dir / dest
        if path.exists() and not force and is_valid(dest, path.read_bytes()):
            log(f"= opencc/{dest} (cached)")
            continue
        log(f"↓ {src}")
        data = fetch_prebuilt_file(dest, src)
        if dest.endswith(".json"):
            json.loads(data.decode("utf-8"))  # must be a real OpenCC config, not an LFS pointer
        atomic_write(path, data)
        log(f"✓ opencc/{dest} ({len(data)} bytes)")


def zip_root(names: list[str]) -> str:
    """Single top-level wrapper folder shared by every entry, or '' (mirrors RimeDataManager)."""
    real = [n for n in names if n and not n.startswith("__MACOSX")]
    tops = {n.split("/", 1)[0] for n in real}
    if len(tops) == 1:
        top = next(iter(tops))
        if all(n.startswith(top + "/") for n in real):
            return top + "/"
    return ""


def check_rime_ice_zip(path: Path) -> dict:
    with zipfile.ZipFile(path) as z:
        bad = z.testzip()
        if bad is not None:
            raise RuntimeError(f"corrupt entry in zip: {bad}")
        names = z.namelist()
    root = zip_root(names)
    rel = {n[len(root):] for n in names}
    missing = [f for f in RIME_ICE_REQUIRED if f not in rel]
    if missing:
        raise RuntimeError(f"rime-ice zip lacks {missing}")
    return {"entries": len(names), "root": root}


def write_stamp(stamp: Path, meta: dict) -> None:
    atomic_write(stamp, (json.dumps(meta, indent=2) + "\n").encode())


def fetch_rime_ice(url: str, sha_pin: str | None, force: bool) -> dict:
    path = ASSET_DIR / "rime_ice.zip"
    stamp = ASSET_DIR / "rime_ice.version"
    if path.exists() and not force:
        try:
            info = check_rime_ice_zip(path)
            data = path.read_bytes()
            digest = hashlib.sha256(data).hexdigest()
            if sha_pin and digest != sha_pin.lower():
                raise RuntimeError("sha256 differs from pin")
            log(f"= rime_ice.zip (cached, {len(data)} bytes, sha256 {digest})")
            old = {}
            if stamp.exists():
                try:
                    old = json.loads(stamp.read_text())
                except ValueError:
                    old = {}
            meta = {"url": url, "size": len(data), "sha256": digest,
                    "fetched_at": old.get("fetched_at", "unknown"), **info}
            write_stamp(stamp, meta)
            return meta
        except (zipfile.BadZipFile, RuntimeError) as e:
            log(f"  ! cached rime_ice.zip unusable ({e}), re-downloading")
    log(f"↓ {url}")
    data = http_get(url, timeout=600)
    digest = hashlib.sha256(data).hexdigest()
    if sha_pin and digest != sha_pin.lower():
        raise RuntimeError(f"rime-ice sha256 mismatch: got {digest}, want {sha_pin}")
    atomic_write(path, data)
    info = check_rime_ice_zip(path)
    meta = {
        "url": url,
        "size": len(data),
        "sha256": digest,
        "fetched_at": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        **info,
    }
    write_stamp(stamp, meta)
    log(f"✓ rime_ice.zip ({len(data)} bytes, {info['entries']} entries, sha256 {digest})")
    return meta


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--force", action="store_true", help="re-download even if cached files are valid")
    ap.add_argument("--skip-rime-ice", action="store_true", help="only fetch native prebuilt libraries")
    ap.add_argument("--rime-ice-url", default=RIME_ICE_URL)
    ap.add_argument("--rime-ice-sha256", default=os.environ.get("RIME_ICE_SHA256"),
                    help="optional sha256 pin for reproducible rime-ice data")
    args = ap.parse_args()
    try:
        fetch_prebuilt(args.force)
        fetch_opencc(args.force)
        if not args.skip_rime_ice:
            fetch_rime_ice(args.rime_ice_url, args.rime_ice_sha256, args.force)
    except Exception as e:  # noqa: BLE001 - CLI boundary
        print(f"error: {e}", file=sys.stderr)
        return 1
    log("done")
    return 0


if __name__ == "__main__":
    sys.exit(main())
