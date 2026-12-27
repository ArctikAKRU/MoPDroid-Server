#!/usr/bin/env python3
"""Compare the source archives of the libraries and of MariaDB with their pins.

contrib/android/sources.json names every archive that belongs to the binaries of
an APK. Whoever passes the APK on passes these archives on or offers them.
"""
import argparse
import hashlib
import json
import re
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
PINS = REPO / "contrib/android/sources.json"


def load_pins(path=PINS):
    data = json.loads(Path(path).read_text(encoding="utf-8"))
    if data.get("schema") != "mopdroid-sources/v1":
        raise ValueError("SOURCES_SCHEMA")
    seen = set()
    for item in data["archives"]:
        name = item["path"]
        if not re.fullmatch(r"[A-Za-z0-9_.-]+(/[A-Za-z0-9_.-]+)*", name) or \
                ".." in name.split("/") or name in seen:
            raise ValueError(f"SOURCES_PATH {name}")
        seen.add(name)
        if not re.fullmatch(r"[0-9a-f]{64}", item["sha256"]):
            raise ValueError(f"SOURCES_SHA256 {name}")
        if not item["url"].startswith("https://") or not item["license"]:
            raise ValueError(f"SOURCES_ENTRY {name}")
    return data["archives"]


def sha256_file(path):
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def problems(root, archives):
    """Every archive that is missing or not the pinned one."""
    found = []
    for item in archives:
        path = Path(root) / item["path"]
        if path.is_symlink() or not path.is_file():
            found.append(f"MISSING {item['path']} from {item['url']}")
        elif sha256_file(path) != item["sha256"]:
            found.append(f"DIFFERENT {item['path']}")
    return found


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--root", default="/packages/verified",
                        help="folder the paths of the list start from")
    args = parser.parse_args()
    archives = load_pins()
    found = problems(args.root, archives)
    for line in found:
        print(line)
    print(f"ANDROID_SOURCES_{'FAIL' if found else 'PASS'} "
          f"archives={len(archives)} wrong={len(found)}")
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main())
