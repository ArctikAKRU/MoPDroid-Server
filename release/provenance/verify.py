"""Recompute the original source tree ID without copying omitted files into Git."""
import csv
import hashlib
import json
from pathlib import Path
import subprocess
import sys

HERE = Path(__file__).resolve().parent
INFO = json.loads((HERE / "source.json").read_text(encoding="utf-8"))


def check(condition, message):
    if not condition:
        raise SystemExit(message)


def tree_id(node):
    # Git sorts directory names as though followed by a slash.
    def key(name):
        return name + (b"/" if isinstance(node[name], dict) or
                       node[name][1] == "tree" else b"")

    entries = bytearray()
    for name in sorted(node, key=key):
        value = node[name]
        mode, _, oid = ("40000", "tree", tree_id(value)) if isinstance(value, dict) else value
        entries.extend(mode.lstrip("0").encode() + b" " + name + b"\0" + bytes.fromhex(oid))
    return hashlib.sha1(b"tree %d\0" % len(entries) + entries).hexdigest()


def main():
    rows = subprocess.check_output(
        ["git", "ls-tree", "-rz", "--full-tree", INFO["source_commit"]], cwd=HERE)
    files = {}
    for row in rows.rstrip(b"\0").split(b"\0"):
        metadata, name = row.split(b"\t", 1)
        files[name.decode()] = metadata.decode().split()
    count = len(files)
    del files["UPSTREAM-BASE.txt"]
    files["contrib/android/release/README.md"] = files.pop("README.md")
    files["README.md"] = files.pop("UPSTREAM-README.md")
    check(not set(files).intersection(INFO["omitted"]), "unexpected omitted path")
    files.update(INFO["omitted"])
    root = {}
    for path, metadata in files.items():
        node = root
        *parents, name = path.encode().split(b"/")
        for parent in parents:
            node = node.setdefault(parent, {})
        check(name not in node, "duplicate tree node")
        node[name] = metadata
    result = tree_id(root)
    check(result == INFO["original_tree"], "tree mismatch")
    seen = set()
    with (HERE / "history.tsv").open(encoding="utf-8") as history:
        for rev, tree, parents, _ in list(csv.reader(history, delimiter="\t"))[1:]:
            check(set(parents.split()) <= seen, "missing parent")
            check(parents or rev == INFO["upstream"], "unknown root")
            seen.add(rev)
    check((rev, tree) == (INFO["embedded_revision"], result), "revision mismatch")
    print(f"Matched {count} exported files, {len(seen)} history records and tree {result}")
    if len(sys.argv) == 2:
        with open(sys.argv[1], "rb") as apk:
            digest = hashlib.sha256()
            for block in iter(lambda: apk.read(1048576), b""):
                digest.update(block)
        check(digest.hexdigest() == INFO["signed_apk_sha256"], "APK hash mismatch")
        print("Matched the physically tested APK")


if __name__ == "__main__":
    main()
