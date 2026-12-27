#!/usr/bin/env python3
"""The public documents agree with the app and with each other.

Every name in bold in the user guide is a text of the app, every code in it is one
the app knows, every link leads to a file, and the build guide names the versions
and places the scripts use.
"""
import re
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(REPO / "tools"))
import android_companion_apk as apk  # noqa: E402
import android_sources  # noqa: E402

RELEASE = REPO / "contrib/android/release"
JAVA = REPO / "contrib/android/app/src/main/java"
DOCUMENTS = ("BUILDING.md", "NOTICE.md", "RELEASE_NOTES.md", "USER_GUIDE.md")
# Emphasis, not names on the screen.
NOT_A_NAME = {"bold"}


def check(condition, message):
    if not condition:
        print(f"RELEASE_DOCS_CHECK_FAIL {message}", file=sys.stderr)
        sys.exit(1)


def java_texts():
    """The strings of the app; neighbours joined with + are one text."""
    texts = set()
    for path in JAVA.rglob("*.java"):
        source = path.read_text(encoding="utf-8")
        for part in re.findall(
                r'"(?:[^"\\\n]|\\.)*"(?:\s*\+\s*"(?:[^"\\\n]|\\.)*")*', source):
            texts.add("".join(re.findall(r'"((?:[^"\\\n]|\\.)*)"', part)))
    return texts


def find_readme():
    """In the published source the readme is the one of the repository."""
    own = RELEASE / "README.md"
    return own if own.is_file() else REPO / "README.md"


def check_names(guide, texts):
    count = 0
    for name in re.findall(r"\*\*([^*]+)\*\*", guide):
        name = " ".join(name.split())
        if name in NOT_A_NAME or name.startswith("if you uninstall"):
            continue
        check(name in texts, f"NAME_NOT_IN_APP {name!r}")
        count += 1
    everything = "\n".join(texts)
    for code in re.findall(r"`([A-Z]+(?:_[A-Z]+)+)`", guide):
        check(re.search(rf"\b{code}\b", everything), f"CODE_NOT_IN_APP {code}")
        count += 1
    return count


def check_links():
    count = 0
    for path in [find_readme()] + [RELEASE / name for name in DOCUMENTS]:
        text = path.read_text(encoding="utf-8")
        # The readme is written for the top folder, where it is published.
        folder = REPO if path.name == "README.md" else path.parent
        for link in re.findall(r"\]\(([^)]+)\)", text):
            if link.startswith("https://"):
                continue
            if link == "UPSTREAM-README.md" and path.parent == RELEASE:
                continue        # made by the export
            check((folder / link).is_file(), f"LINK {path.name} {link}")
            count += 1
        for line in text.splitlines():
            check(line == line.rstrip(), f"BLANK_AT_END {path.name}")
    return count


def check_facts(guide):
    readme = find_readme().read_text(encoding="utf-8")
    notes = (RELEASE / "RELEASE_NOTES.md").read_text(encoding="utf-8")
    building = (RELEASE / "BUILDING.md").read_text(encoding="utf-8")
    notice = (RELEASE / "NOTICE.md").read_text(encoding="utf-8")
    number = apk.RELEASE.replace("-beta", "")
    for name, text in (("README", readme), ("NOTES", notes), ("GUIDE", guide)):
        check(f"{number} Beta" in text, f"VERSION {name}")
    check(f"MoPDroid-Server-{apk.RELEASE}-FLAVOR" in building, "APK_NAME")
    check(int(apk.MIN_SDK) == 30 and "Android 11" in readme, "ANDROID_VERSION")
    for name, text in (("README", readme), ("NOTICE", notice)):
        flat = " ".join(text.split())
        check("not affiliated with" in flat and "Blizzard" in flat,
              f"NOT_AFFILIATED {name}")
    core = JAVA / "org/loa/companion/core"
    # enCN and enTW are names for the client's zhCN and zhTW in English.
    locales = set(re.findall(r'"([a-z]{2}[A-Z]{2})"', re.search(
        r"LOCALE_LIST =([^;]*);",
        (core / "SourceValidation.java").read_text()).group(1)))
    named = set(re.findall(r"\b[a-z]{2}[A-Z]{2}\b", readme))
    check(named == locales - {"enCN", "enTW"}, f"LOCALES {named ^ locales}")
    for item in android_sources.load_pins():
        check(item["sha256"] in "".join(
            (REPO / p).read_text(encoding="utf-8") for p in (
                "doc/ANDROID_ARM64_BUILD.md", "doc/ANDROID_MARIADB_BUILD.md")),
            f"ARCHIVE_NOT_IN_BUILD_GUIDE {item['path']}")


def main():
    guide = (RELEASE / "USER_GUIDE.md").read_text(encoding="utf-8")
    names = check_names(guide, java_texts())
    links = check_links()
    check_facts(guide)
    print(f"RELEASE_DOCS_CHECK_PASS names_and_codes={names} links={links}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
