#!/usr/bin/env python3
"""Verify readiness_check resolves its sibling coverage module deterministically.

Runs the readiness module from unrelated working directories, through a symlink,
and from a staged package layout, with a decoy module earlier in PYTHONPATH.
Also rejects a tools directory whose Python basenames shadow standard modules.
"""
import os
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
TOOLS = REPO / "tools"
MODULE = "mmap_coverage_receipt.py"
READINESS = TOOLS / "readiness_check.py"
PROBE = """
import importlib.util as u, sys
s = u.spec_from_file_location("readiness_probe", sys.argv[1])
m = u.module_from_spec(s)
sys.modules["readiness_probe"] = m
s.loader.exec_module(m)
print(m.coverage_receipt.__file__)
"""


class CheckFailure(Exception):
    pass


def check(condition, message):
    if not condition:
        raise CheckFailure(message)


def resolve(script, cwd, search=()):
    env = dict(os.environ)
    env.pop("PYTHONPATH", None)
    env.pop("PYTHONDONTWRITEBYTECODE", None)
    if search:
        env["PYTHONPATH"] = os.pathsep.join(map(str, search))
    proc = subprocess.run(
        [sys.executable, "-B", "-c", PROBE, str(script)],
        cwd=str(cwd), env=env, capture_output=True, text=True, timeout=30)
    check(proc.returncode == 0,
          f"PROBE_FAILED rc={proc.returncode} err={proc.stderr[-800:]!r}")
    return Path(proc.stdout.strip()).resolve()


def main():
    check(READINESS.is_file(), "READINESS_MISSING")
    check((TOOLS / MODULE).is_file(), "COVERAGE_MODULE_MISSING")
    shadowed = sorted(
        path.stem for path in TOOLS.glob("*.py")
        if path.stem in getattr(sys, "stdlib_module_names", ()))
    check(not shadowed, f"TOOLS_SHADOW_STDLIB {shadowed}")

    with tempfile.TemporaryDirectory(prefix="readiness-import-") as tmp_name:
        tmp = Path(tmp_name)
        cwd = tmp / "unrelated"
        cwd.mkdir()
        decoy = tmp / "decoy"
        decoy.mkdir()
        (decoy / MODULE).write_text("DECOY = True\n", encoding="utf-8")

        expected = (TOOLS / MODULE).resolve()
        check(resolve(READINESS, cwd) == expected, "FOREIGN_CWD_WRONG_MODULE")
        print("ASSERT_OK: IMPORT_FOREIGN_CWD", flush=True)

        check(resolve(READINESS, cwd, (decoy, TOOLS)) == expected,
              "DECOY_BEFORE_TOOLS_WON")
        check(resolve(READINESS, cwd, (decoy,)) == expected,
              "DECOY_ONLY_PYTHONPATH_WON")
        print("ASSERT_OK: IMPORT_DECOY_REJECTED", flush=True)

        link_dir = tmp / "link"
        link_dir.mkdir()
        link = link_dir / "readiness_check.py"
        link.symlink_to(READINESS)
        check(resolve(link, cwd, (decoy,)) == expected,
              "SYMLINK_INVOCATION_WRONG_MODULE")
        print("ASSERT_OK: IMPORT_SYMLINK", flush=True)

        staged_tools = tmp / "package" / "tools"
        shutil.copytree(TOOLS, staged_tools,
                        ignore=shutil.ignore_patterns("__pycache__"))
        staged_expected = (staged_tools / MODULE).resolve()
        staged = staged_tools / "readiness_check.py"
        check(resolve(staged, cwd, (decoy, TOOLS)) == staged_expected,
              "STAGED_LAYOUT_WRONG_MODULE")
        print("ASSERT_OK: IMPORT_STAGED_LAYOUT", flush=True)

        direct = subprocess.run(
            [sys.executable, str(staged), "--help"],
            cwd=str(cwd), capture_output=True, text=True, timeout=30)
        check(direct.returncode == 0,
              f"DIRECT_HELP_FAILED rc={direct.returncode} "
              f"err={direct.stderr[-500:]!r}")
        print("ASSERT_OK: IMPORT_DIRECT_INVOCATION", flush=True)

    print("READINESS_IMPORT_CHECK_PASS", flush=True)
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except CheckFailure as exc:
        print(f"READINESS_IMPORT_CHECK_FAIL {exc}", file=sys.stderr)
        sys.exit(1)
