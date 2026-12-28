#!/usr/bin/env python3
"""Check a provider-only replacement against the signed acd43ad baseline."""
import hashlib
import sys
import zipfile

BASE = "702094503578a5f237a687953425156c032834635542bd4dd0f93b80c6159026"
DATABASE = {"lib/arm64-v8a/lib" + target + ".so"
            for target in ("mariadbd", "mariadb_admin", "mariadb_cli")}
CHANGES = DATABASE | {"AndroidManifest.xml", "assets/runtime/manifest.json",
                      "assets/runtime/licenses/COMPONENTS.txt"}
ADDITIONS = {"assets/runtime/licenses/wolfSSL-" + suffix
             for suffix in ("COPYING", "LICENSING")}


def entries(z):
    paths = [n for n in z.namelist() if not n.startswith("META-INF/")]
    if len(paths) != len(set(paths)):
        raise ValueError("duplicate APK path")
    return set(paths)


def check(old, new):
    with open(old, "rb") as f:
        if hashlib.file_digest(f, "sha256").hexdigest() != BASE:
            raise ValueError("incorrect acd43ad reference")
    with zipfile.ZipFile(old) as a, zipfile.ZipFile(new) as b:
        before, after = entries(a), entries(b)
        if before - after or after - before != ADDITIONS:
            raise ValueError(f"unexpected entry delta {sorted((before ^ after) ^ ADDITIONS)}")
        changed = {p for p in before if a.read(p) != b.read(p)}
        if changed != CHANGES:
            raise ValueError(f"unexpected payload changes {sorted(changed ^ CHANGES)}")
        for p in sorted(before):
            if p.startswith("lib/") or p.endswith(("world-seed.zip", "classes.dex")):
                print(p, "changed" if p in changed else "unchanged",
                      hashlib.sha256(b.read(p)).hexdigest())
    print("WOLFSSL_DELTA_PASS unchanged=%d changed=%d added=%d" %
          (len(before - changed), len(changed), len(ADDITIONS)))


if __name__ == "__main__":
    check(*sys.argv[1:])
