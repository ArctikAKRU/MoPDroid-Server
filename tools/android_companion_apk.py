#!/usr/bin/env python3
"""Build and verify the signed ARM64 companion APK from a verified payload.

Requires the offline toolchain environment (source /tools/android34/env):
JDK 17 javac/jar/keytool, Android platform android-34 android.jar, and
build-tools 34.0.0 aapt2/d8/zipalign/apksigner/dexdump plus zip and openssl.

Keys are never generated or stored in the repository. For host verification a
disposable ephemeral key is used only when explicitly requested; it is not
suitable for distribution or upgrades.
"""
import argparse
import base64
import hashlib
import importlib.util
import json
import os
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
DEFAULT_MANIFEST = REPO / "contrib/android/app/src/main/AndroidManifest.xml"
DEFAULT_RES = REPO / "contrib/android/app/src/main/res"
DEFAULT_SOURCES = REPO / "contrib/android/app/src/main/java"
DEFAULT_QA_OVERLAY = REPO / "contrib/android/app/src/qa/java"
STAGE_QA_OVERLAY = REPO / "contrib/android/app/src/stageqa23/java"
FIRST_RUN_OVERLAY = REPO / "contrib/android/app/src/firstrun24/java"
REUSE_OVERLAY = REPO / "contrib/android/app/src/reuse24/java"
PREVIEW_OVERLAY = REPO / "contrib/android/app/src/preview25/java"
FLAVOR_SOURCE = "org/loa/companion/core/AppFlavor.java"
DEFAULT_PAYLOAD = Path("/work/build/android-app-payload")
DEFAULT_OUTPUT = Path("/work/build/loa-companion.apk")
PACKAGE = "org.loa.companion"
RELEASE = "0.1.0-beta"
QA_PACKAGE = "org.loa.companion.qa"
QA_LABEL = "MoPDroid Server QA"
QA_VERSION_NAME = RELEASE + "-qa"
STAGE_QA_PACKAGE = "org.loa.companion.stageqa23"
STAGE_QA_LABEL = "MoPDroid Server Stage QA"
STAGE_QA_VERSION_NAME = RELEASE + "-stageqa23"
FIRST_RUN_PACKAGE = "org.loa.companion.firstrun24"
FIRST_RUN_LABEL = "MoPDroid Server First Run QA"
FIRST_RUN_VERSION_NAME = RELEASE + "-firstrun24"
REUSE_PACKAGE = "org.loa.companion.reuse24"
REUSE_LABEL = "MoPDroid Server Import QA"
REUSE_VERSION_NAME = RELEASE + "-reuse24"
PREVIEW_PACKAGE = "org.loa.companion.preview25"
# The owner's name for it in the app drawer. Inside the app the badge "Beta" still
# tells it from a release, and so do the package and its signer.
PREVIEW_LABEL = "MoPDroid Server"
PREVIEW_VERSION_NAME = RELEASE
PRODUCTION_LABEL = "MoPDroid Server"
PRODUCTION_VERSION_NAME = RELEASE
MIN_SDK = "30"
TARGET_SDK = "34"
ABI = "arm64-v8a"
ANDROID_NS = "http://schemas.android.com/apk/res/android"
ANDROID = "{" + ANDROID_NS + "}"
PRODUCTION_FLAVOR_CONSTANTS = {
    "ACTION_PREFIX": "org.loa.companion.action",
    "EXTRA_PREFIX": "org.loa.companion.extra",
    "BADGE": "",
    "NOTIFICATION_ID_COMPANION": "1",
    "NOTIFICATION_ID_GAME_SERVER": "3724",
    "NOTIFICATION_ID_EXTRACTION": "18414",
    "NOTIFICATION_ID_IMPORT": "18415",
    "CHANNEL_ID_COMPANION": "companion_control",
    "CHANNEL_ID_GAME_SERVER": "local_game_server",
    "CHANNEL_ID_EXTRACTION": "game_data_extraction",
    "CHANNEL_ID_IMPORT": "game_data_import",
    "DEFAULT_AUTH_PORT": "3724",
    "DEFAULT_WORLD_PORT": "8085",
    "DEFAULT_CONTROL_PORT": "49152",
}
QA_FLAVOR_CONSTANTS = {
    "ACTION_PREFIX": "org.loa.companion.qa.action",
    "EXTRA_PREFIX": "org.loa.companion.qa.extra",
    "BADGE": "QA",
    "NOTIFICATION_ID_COMPANION": "9001",
    "NOTIFICATION_ID_GAME_SERVER": "9002",
    "NOTIFICATION_ID_EXTRACTION": "9003",
    "NOTIFICATION_ID_IMPORT": "9004",
    "CHANNEL_ID_COMPANION": "qa_companion_control",
    "CHANNEL_ID_GAME_SERVER": "qa_local_game_server",
    "CHANNEL_ID_EXTRACTION": "qa_game_data_extraction",
    "CHANNEL_ID_IMPORT": "qa_game_data_import",
    "DEFAULT_AUTH_PORT": "3724",
    "DEFAULT_WORLD_PORT": "8085",
    "DEFAULT_CONTROL_PORT": "28153",
}
STAGE_QA_FLAVOR_CONSTANTS = {
    "ACTION_PREFIX": "org.loa.companion.stageqa23.action",
    "EXTRA_PREFIX": "org.loa.companion.stageqa23.extra",
    "BADGE": "Staging QA",
    "NOTIFICATION_ID_COMPANION": "9231",
    "NOTIFICATION_ID_GAME_SERVER": "9232",
    "NOTIFICATION_ID_EXTRACTION": "9233",
    "NOTIFICATION_ID_IMPORT": "9234",
    "CHANNEL_ID_COMPANION": "stageqa23_companion_control",
    "CHANNEL_ID_GAME_SERVER": "stageqa23_local_game_server",
    "CHANNEL_ID_EXTRACTION": "stageqa23_game_data_extraction",
    "CHANNEL_ID_IMPORT": "stageqa23_game_data_import",
    "DEFAULT_AUTH_PORT": "3724",
    "DEFAULT_WORLD_PORT": "8085",
    "DEFAULT_CONTROL_PORT": "29153",
}
FIRST_RUN_FLAVOR_CONSTANTS = {
    "ACTION_PREFIX": "org.loa.companion.firstrun24.action",
    "EXTRA_PREFIX": "org.loa.companion.firstrun24.extra",
    "BADGE": "First run QA",
    "NOTIFICATION_ID_COMPANION": "9241",
    "NOTIFICATION_ID_GAME_SERVER": "9242",
    "NOTIFICATION_ID_EXTRACTION": "9243",
    "NOTIFICATION_ID_IMPORT": "9244",
    "CHANNEL_ID_COMPANION": "firstrun24_companion_control",
    "CHANNEL_ID_GAME_SERVER": "firstrun24_local_game_server",
    "CHANNEL_ID_EXTRACTION": "firstrun24_game_data_extraction",
    "CHANNEL_ID_IMPORT": "firstrun24_game_data_import",
    "DEFAULT_AUTH_PORT": "3724",
    "DEFAULT_WORLD_PORT": "8085",
    "DEFAULT_CONTROL_PORT": "30153",
}
REUSE_FLAVOR_CONSTANTS = {
    "ACTION_PREFIX": "org.loa.companion.reuse24.action",
    "EXTRA_PREFIX": "org.loa.companion.reuse24.extra",
    "BADGE": "Import QA",
    "NOTIFICATION_ID_COMPANION": "9251",
    "NOTIFICATION_ID_GAME_SERVER": "9252",
    "NOTIFICATION_ID_EXTRACTION": "9253",
    "NOTIFICATION_ID_IMPORT": "9254",
    "CHANNEL_ID_COMPANION": "reuse24_companion_control",
    "CHANNEL_ID_GAME_SERVER": "reuse24_local_game_server",
    "CHANNEL_ID_EXTRACTION": "reuse24_game_data_extraction",
    "CHANNEL_ID_IMPORT": "reuse24_game_data_import",
    "DEFAULT_AUTH_PORT": "3724",
    "DEFAULT_WORLD_PORT": "8085",
    "DEFAULT_CONTROL_PORT": "31153",
}
PREVIEW_FLAVOR_CONSTANTS = {
    "ACTION_PREFIX": "org.loa.companion.preview25.action",
    "EXTRA_PREFIX": "org.loa.companion.preview25.extra",
    "BADGE": "Beta",
    "NOTIFICATION_ID_COMPANION": "9261",
    "NOTIFICATION_ID_GAME_SERVER": "9262",
    "NOTIFICATION_ID_EXTRACTION": "9263",
    "NOTIFICATION_ID_IMPORT": "9264",
    "CHANNEL_ID_COMPANION": "preview25_companion_control",
    "CHANNEL_ID_GAME_SERVER": "preview25_local_game_server",
    "CHANNEL_ID_EXTRACTION": "preview25_game_data_extraction",
    "CHANNEL_ID_IMPORT": "preview25_game_data_import",
    "DEFAULT_AUTH_PORT": "3724",
    "DEFAULT_WORLD_PORT": "8085",
    "DEFAULT_CONTROL_PORT": "32153",
}
PRODUCTION_ACTION_STRINGS = [
    "org.loa.companion.action.STOP",
    "org.loa.companion.action.START_RUNTIME",
    "org.loa.companion.action.STOP_RUNTIME",
    "org.loa.companion.action.ATTACH_RUNTIME",
    "org.loa.companion.action.START_EXTRACTION",
    "org.loa.companion.action.CANCEL_EXTRACTION",
    "org.loa.companion.action.PAUSE_EXTRACTION",
    "org.loa.companion.extra.AUTO_RECOVERY",
    "org.loa.companion.extra.RECOVERY",
    "org.loa.companion.extra.RUN_ID",
    "local_game_server",
    "game_data_extraction",
]
QA_ACTION_STRINGS = [
    "org.loa.companion.qa.action.STOP",
    "org.loa.companion.qa.action.START_RUNTIME",
    "org.loa.companion.qa.action.STOP_RUNTIME",
    "org.loa.companion.qa.action.ATTACH_RUNTIME",
    "org.loa.companion.qa.action.START_EXTRACTION",
    "org.loa.companion.qa.action.CANCEL_EXTRACTION",
    "org.loa.companion.qa.action.PAUSE_EXTRACTION",
    "org.loa.companion.qa.extra.AUTO_RECOVERY",
    "org.loa.companion.qa.extra.RECOVERY",
    "org.loa.companion.qa.extra.RUN_ID",
    "qa_companion_control",
    "qa_local_game_server",
    "qa_game_data_extraction",
]
STAGE_QA_ACTION_STRINGS = [
    text.replace("org.loa.companion.qa.", "org.loa.companion.stageqa23.")
    if text.startswith("org.") else "stage" + text.replace("qa_", "qa23_", 1)
    for text in QA_ACTION_STRINGS
]
FIRST_RUN_ACTION_STRINGS = [
    text.replace("stageqa23", "firstrun24")
    for text in STAGE_QA_ACTION_STRINGS
]
REUSE_ACTION_STRINGS = [
    text.replace("firstrun24", "reuse24") for text in FIRST_RUN_ACTION_STRINGS
]
PREVIEW_ACTION_STRINGS = [
    text.replace("reuse24", "preview25") for text in REUSE_ACTION_STRINGS
]
FLAVORS = {
    "production": {
        "name": "production",
        "package": PACKAGE,
        "label": PRODUCTION_LABEL,
        "version_name": PRODUCTION_VERSION_NAME,
        "launch_activity": PACKAGE + ".MainActivity",
        "constants": PRODUCTION_FLAVOR_CONSTANTS,
        "required_dex_strings": PRODUCTION_ACTION_STRINGS,
        "forbidden_dex_strings": (QA_ACTION_STRINGS + STAGE_QA_ACTION_STRINGS +
                                  FIRST_RUN_ACTION_STRINGS +
                                  REUSE_ACTION_STRINGS +
                                  PREVIEW_ACTION_STRINGS),
        "overlay": None,
    },
    "qa": {
        "name": "qa",
        "package": QA_PACKAGE,
        "label": QA_LABEL,
        "version_name": QA_VERSION_NAME,
        "launch_activity": PACKAGE + ".MainActivity",
        "constants": QA_FLAVOR_CONSTANTS,
        "required_dex_strings": QA_ACTION_STRINGS,
        "forbidden_dex_strings": (PRODUCTION_ACTION_STRINGS +
                                  STAGE_QA_ACTION_STRINGS +
                                  FIRST_RUN_ACTION_STRINGS +
                                  REUSE_ACTION_STRINGS +
                                  PREVIEW_ACTION_STRINGS),
        "overlay": DEFAULT_QA_OVERLAY,
        "overlay_files": [FLAVOR_SOURCE],
    },
    "stageqa23": {
        "name": "stageqa23",
        "package": STAGE_QA_PACKAGE,
        "label": STAGE_QA_LABEL,
        "version_name": STAGE_QA_VERSION_NAME,
        "launch_activity": PACKAGE + ".StageSmokeActivity",
        "constants": STAGE_QA_FLAVOR_CONSTANTS,
        "required_dex_strings": STAGE_QA_ACTION_STRINGS,
        "forbidden_dex_strings": (PRODUCTION_ACTION_STRINGS +
                                  QA_ACTION_STRINGS +
                                  FIRST_RUN_ACTION_STRINGS +
                                  REUSE_ACTION_STRINGS +
                                  PREVIEW_ACTION_STRINGS),
        "overlay": STAGE_QA_OVERLAY,
        "overlay_files": [
            "org/loa/companion/StageSmokeActivity.java",
            FLAVOR_SOURCE,
            "org/loa/companion/core/StagingSmoke.java",
        ],
    },
    # Opens like the released app: for the one real first run on a phone.
    "firstrun24": {
        "name": "firstrun24",
        "package": FIRST_RUN_PACKAGE,
        "label": FIRST_RUN_LABEL,
        "version_name": FIRST_RUN_VERSION_NAME,
        "launch_activity": PACKAGE + ".MainActivity",
        "constants": FIRST_RUN_FLAVOR_CONSTANTS,
        "required_dex_strings": FIRST_RUN_ACTION_STRINGS,
        "forbidden_dex_strings": (PRODUCTION_ACTION_STRINGS +
                                  QA_ACTION_STRINGS +
                                  STAGE_QA_ACTION_STRINGS +
                                  REUSE_ACTION_STRINGS +
                                  PREVIEW_ACTION_STRINGS),
        "overlay": FIRST_RUN_OVERLAY,
        "overlay_files": [FLAVOR_SOURCE],
    },
    # The same app once more, empty: takes over the game data of another
    # installation while that one stays as it is.
    "reuse24": {
        "name": "reuse24",
        "package": REUSE_PACKAGE,
        "label": REUSE_LABEL,
        "version_name": REUSE_VERSION_NAME,
        "launch_activity": PACKAGE + ".MainActivity",
        "constants": REUSE_FLAVOR_CONSTANTS,
        "required_dex_strings": REUSE_ACTION_STRINGS,
        "forbidden_dex_strings": (PRODUCTION_ACTION_STRINGS +
                                  QA_ACTION_STRINGS +
                                  STAGE_QA_ACTION_STRINGS +
                                  FIRST_RUN_ACTION_STRINGS +
                                  PREVIEW_ACTION_STRINGS),
        "overlay": REUSE_OVERLAY,
        "overlay_files": [FLAVOR_SOURCE],
    },
    # For the owner's own use before a release, next to the released app.
    "preview25": {
        "name": "preview25",
        "package": PREVIEW_PACKAGE,
        "label": PREVIEW_LABEL,
        "version_name": PREVIEW_VERSION_NAME,
        "launch_activity": PACKAGE + ".MainActivity",
        "constants": PREVIEW_FLAVOR_CONSTANTS,
        "required_dex_strings": PREVIEW_ACTION_STRINGS,
        "forbidden_dex_strings": (PRODUCTION_ACTION_STRINGS +
                                  QA_ACTION_STRINGS +
                                  STAGE_QA_ACTION_STRINGS +
                                  FIRST_RUN_ACTION_STRINGS +
                                  REUSE_ACTION_STRINGS),
        "overlay": PREVIEW_OVERLAY,
        "overlay_files": [FLAVOR_SOURCE],
    },
}


class ApkFailure(Exception):
    pass


def fail(message):
    raise ApkFailure(message)


def check(condition, message):
    if not condition:
        fail(message)


def sha256_file(path):
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        while True:
            chunk = handle.read(1024 * 1024)
            if not chunk:
                break
            digest.update(chunk)
    return digest.hexdigest()


def run(cmd, cwd=None, timeout=300, capture=True):
    try:
        proc = subprocess.run(cmd, cwd=str(cwd) if cwd else None,
                              stdout=subprocess.PIPE if capture else None,
                              stderr=subprocess.STDOUT if capture else None,
                              text=True, timeout=timeout)
    except FileNotFoundError as exc:
        fail(f"COMMAND_NOT_FOUND {cmd[0]}: {exc}")
    except subprocess.TimeoutExpired:
        fail(f"COMMAND_TIMEOUT {timeout}s tool={Path(str(cmd[0])).name}")
    if proc.returncode != 0:
        tail = (proc.stdout or "")[-1500:]
        fail(f"COMMAND_FAILED rc={proc.returncode} tool={Path(str(cmd[0])).name}\n{tail}")
    return proc.stdout or ""


def require_tool(name):
    path = shutil.which(name)
    check(path is not None, f"MISSING_TOOL {name}")
    return path


def load_payload_module():
    path = REPO / "tools/android_app_payload.py"
    spec = importlib.util.spec_from_file_location("android_app_payload", path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def android_env():
    jar = Path(os.environ.get(
        "ANDROID_JAR",
        "/tools/android34/sdk/platforms/android-34/android.jar"))
    check(jar.is_file(), f"MISSING_ANDROID_JAR {jar} (source /tools/android34/env)")
    require_tool("javac")
    require_tool("jar")
    require_tool("keytool")
    require_tool("aapt2")
    require_tool("d8")
    require_tool("zipalign")
    require_tool("apksigner")
    require_tool("dexdump")
    require_tool("zip")
    require_tool("openssl")
    lambda_stubs = Path(shutil.which("aapt2")).resolve().parent / "core-lambda-stubs.jar"
    check(lambda_stubs.is_file(), f"MISSING_LAMBDA_STUBS {lambda_stubs}")
    return jar, lambda_stubs


def java_sources(source_dir):
    sources = sorted(Path(source_dir).rglob("*.java"))
    check(sources, f"MISSING_JAVA_SOURCES {source_dir}")
    return sources


def expected_resource_entries(res_dir):
    """Each resource file of the APK and the source file it was made from."""
    res_dir = Path(res_dir)
    check(res_dir.is_dir(), f"RES_DIR_MISSING {res_dir}")
    entries = {}
    for path in sorted(res_dir.rglob("*")):
        if not path.is_file():
            continue
        rel = path.relative_to(res_dir)
        if rel.parts[0] in ("values", "xml", "raw", "anim", "animator",
                            "color", "menu", "navigation", "transition"):
            continue
        folder = rel.parts[0]
        if re.search(r"-[a-z]*dpi\b", folder) and \
                not re.search(r"-v[0-9]+$", folder):
            folder += "-v4"             # aapt2 adds what the qualifier needs
        entries["/".join(("res", folder) + rel.parts[1:])] = path
    check(entries, "RES_ENTRIES_EMPTY")
    return entries


def flavor_config(name):
    check(name in FLAVORS, f"UNKNOWN_FLAVOR {name}")
    return dict(FLAVORS[name])


def derive_flavor_manifest(source_manifest, output_path, cfg):
    tree = ET.parse(source_manifest)
    root = tree.getroot()
    check(root.tag == "manifest", "MANIFEST_ROOT_INVALID")
    check(root.get("package") == PACKAGE,
          "FLAVOR_SOURCE_MANIFEST_PACKAGE_MISMATCH")
    check(not root.get(ANDROID + "sharedUserId"),
          "QA_MANIFEST_SHARED_USER_ID")
    for tag in ("permission", "permission-group", "permission-tree"):
        check(len(list(root.iter(tag))) == 0,
              f"QA_MANIFEST_CUSTOM_PERMISSION {tag}")
    root.set("package", cfg["package"])
    root.set(ANDROID + "versionName", cfg["version_name"])
    application = root.find("application")
    check(application is not None, "MANIFEST_APPLICATION_MISSING")
    application.set(ANDROID + "label", cfg["label"])
    for tag in ("activity", "activity-alias", "service", "receiver",
                "provider"):
        for element in root.iter(tag):
            component = element.get(ANDROID + "name")
            if component and component.startswith("."):
                element.set(ANDROID + "name", PACKAGE + component)
            affinity = element.get(ANDROID + "taskAffinity")
            if affinity is not None:
                check(affinity.startswith(PACKAGE) or
                      affinity.startswith("."),
                      f"QA_MANIFEST_TASK_AFFINITY_UNRECOGNIZED {affinity}")
                if affinity.startswith("."):
                    affinity = PACKAGE + affinity
                element.set(ANDROID + "taskAffinity",
                            cfg["package"] + affinity[len(PACKAGE):])
            if (element.get(ANDROID + "exported") == "true" and
                    tag != "activity"):
                fail("QA_MANIFEST_EXPORTED_COMPONENT")
            if (tag == "activity" and
                    element.get(ANDROID + "exported") == "true"):
                launcher = False
                for intent_filter in element.findall("intent-filter"):
                    actions = {action.get(ANDROID + "name")
                               for action in intent_filter.findall("action")}
                    categories = {
                        category.get(ANDROID + "name")
                        for category in intent_filter.findall("category")}
                    if ("android.intent.action.MAIN" in actions and
                            "android.intent.category.LAUNCHER" in categories):
                        launcher = True
                check(launcher, "QA_MANIFEST_EXPORTED_NON_LAUNCHER_ACTIVITY")
    app_affinity = application.get(ANDROID + "taskAffinity")
    if app_affinity is not None:
        check(app_affinity.startswith(PACKAGE) or
              app_affinity.startswith("."),
              f"QA_MANIFEST_TASK_AFFINITY_UNRECOGNIZED {app_affinity}")
        if app_affinity.startswith("."):
            app_affinity = PACKAGE + app_affinity
        application.set(ANDROID + "taskAffinity",
                        cfg["package"] + app_affinity[len(PACKAGE):])
    for provider in root.iter("provider"):
        authorities = provider.get(ANDROID + "authorities")
        if authorities is None:
            continue
        rewritten = []
        for authority in authorities.split(";"):
            check(authority.startswith(PACKAGE + "."),
                  f"PROVIDER_AUTHORITY_UNRECOGNIZED {authority}")
            rewritten.append(cfg["package"] + authority[len(PACKAGE):])
        provider.set(ANDROID + "authorities", ";".join(rewritten))
    replace_launcher(application, cfg["launch_activity"])
    ET.register_namespace("android", ANDROID_NS)
    tree.write(output_path, encoding="utf-8", xml_declaration=True)


def replace_launcher(application, launch_activity):
    """Moves the launcher entry to the flavor's own activity, if it has one."""
    main = [activity for activity in application.findall("activity")
            if activity.get(ANDROID + "name") == PACKAGE + ".MainActivity"]
    check(len(main) == 1, "FLAVOR_MAIN_ACTIVITY_COUNT")
    if launch_activity == PACKAGE + ".MainActivity":
        return
    launcher = ET.Element("activity", {
        ANDROID + "name": launch_activity,
        ANDROID + "configChanges": "orientation|screenSize|keyboardHidden",
        ANDROID + "exported": "true",
    })
    filters = main[0].findall("intent-filter")
    check(len(filters) == 1, "FLAVOR_LAUNCHER_FILTER_COUNT")
    main[0].remove(filters[0])
    main[0].set(ANDROID + "exported", "false")
    launcher.append(filters[0])
    application.insert(0, launcher)


def overlay_sources(source_dir, overlay_dir, destination,
                    expected_files=(FLAVOR_SOURCE,)):
    source_dir = Path(source_dir)
    overlay_dir = Path(overlay_dir)
    destination = Path(destination)
    check(source_dir.is_dir(), f"MISSING_SOURCE_DIR {source_dir}")
    check(overlay_dir.is_dir(), f"MISSING_OVERLAY_DIR {overlay_dir}")
    check(not destination.exists(), f"OVERLAY_DESTINATION_EXISTS {destination}")
    overlay_files = [path.relative_to(overlay_dir).as_posix()
                     for path in sorted(overlay_dir.rglob("*.java"))]
    check(overlay_files == list(expected_files),
          f"QA_OVERLAY_UNEXPECTED_FILES {overlay_files}")
    for relative in overlay_files:
        check(relative == FLAVOR_SOURCE or
              not (source_dir / relative).exists(),
              f"QA_OVERLAY_REPLACES_PRODUCTION_SOURCE {relative}")
    shutil.copytree(source_dir, destination)
    for path in sorted(overlay_dir.rglob("*.java")):
        relative = path.relative_to(overlay_dir)
        target = destination / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(path, target)


def parse_flavor_constants(path):
    text = Path(path).read_text(encoding="utf-8")
    pattern = re.compile(
        r"public static final (?:String|int) ([A-Z0-9_]+)\s*=\s*"
        r"(?:\"([^\"]*)\"|([0-9]+));")
    values = {}
    for name, string_value, int_value in pattern.findall(text):
        check(name not in values, f"FLAVOR_CONSTANT_DUPLICATE {name}")
        values[name] = string_value if int_value == "" else int_value
    return values


def validate_flavor_sources(source_dir, cfg):
    files = sorted(Path(source_dir).rglob("AppFlavor.java"))
    check(len(files) == 1, f"FLAVOR_SOURCE_COUNT {len(files)}")
    values = parse_flavor_constants(files[0])
    check(values == cfg["constants"],
          f"FLAVOR_CONSTANTS_MISMATCH {cfg['name']} {values}")


def dex_string_literals(dex_dump):
    return set(re.findall(
        r"const-string(?:/jumbo)?[^\n]*?\"((?:[^\"\\]|\\.)*)\"",
        dex_dump))


def build_unsigned(payload_dir, info, manifest, res_dir, source_dir, workdir,
                   jar, lambda_stubs):
    res_dir = Path(res_dir)
    check(res_dir.is_dir(), f"RES_DIR_MISSING {res_dir}")
    res_zip = workdir / "res.zip"
    run(["aapt2", "compile", "--dir", str(res_dir), "-o", str(res_zip)])
    raw_apk = workdir / "raw.apk"
    run(["aapt2", "link", "-I", str(jar), "--manifest", str(manifest),
         "-o", str(raw_apk), str(res_zip)])
    check(raw_apk.is_file(), "AAPT2_LINK_NO_OUTPUT")

    classes = workdir / "classes"
    classes.mkdir()
    sources = java_sources(source_dir)
    run(["javac", "-encoding", "UTF-8", "-source", "8", "-target", "8",
         "-Xlint:-options", "-bootclasspath",
         f"{jar}:{lambda_stubs}", "-d", str(classes)]
        + [str(path) for path in sources], timeout=180)
    classes_jar = workdir / "classes.jar"
    run(["jar", "cf", str(classes_jar), "-C", str(classes), "."])
    dex_dir = workdir / "dex"
    dex_dir.mkdir()
    run(["d8", "--release", "--min-api", MIN_SDK, "--lib", str(jar), "--output",
         str(dex_dir), str(classes_jar)], timeout=180)
    dexes = sorted(dex_dir.glob("classes*.dex"))
    check((dex_dir / "classes.dex").is_file(), "D8_NO_DEX")
    for dex in dexes:
        check(dex.stat().st_size > 0, f"D8_EMPTY_DEX {dex.name}")
        run(["zip", "-q", str(raw_apk), dex.name], cwd=dex_dir)

    assets = payload_dir / "assets" / "runtime"
    check(assets.is_dir(), "PAYLOAD_ASSETS_MISSING")
    run(["zip", "-q", "-r", "-D", str(raw_apk), "assets"], cwd=payload_dir)

    lib_src = payload_dir / "jniLibs" / ABI
    lib_root = workdir / "lib" / ABI
    lib_root.mkdir(parents=True)
    expected_libs = sorted(path.name for path in lib_src.iterdir()
                           if path.is_file())
    check(expected_libs, "PAYLOAD_LIBS_MISSING")
    for name in expected_libs:
        shutil.copy2(lib_src / name, lib_root / name)
    run(["zip", "-q", "-r", "-D", str(raw_apk), "lib"], cwd=workdir)
    return without_times(raw_apk, workdir / "same.apk")


def without_times(source, output):
    """The same entries in a fixed order and with one date for all.

    Two builds of one commit then give the same file, byte for byte, and
    anybody can compare an APK with one built from the source.
    """
    first = ("AndroidManifest.xml", "resources.arsc", "classes.dex")
    with zipfile.ZipFile(source) as old, zipfile.ZipFile(output, "x") as new:
        for entry in sorted(old.infolist(), key=lambda e: (
                first.index(e.filename) if e.filename in first else len(first),
                e.filename)):
            made = zipfile.ZipInfo(entry.filename, (1980, 1, 1, 0, 0, 0))
            made.compress_type = entry.compress_type
            made.create_system = 3
            made.external_attr = 0o100644 << 16
            new.writestr(made, old.read(entry), compresslevel=9)
    return output


def generate_ephemeral_key(keys_dir):
    keys_dir = Path(keys_dir)
    pass_path = keys_dir / "pass"
    proc = subprocess.run(["openssl", "rand", "-hex", "16"],
                          stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                          text=True, timeout=60)
    check(proc.returncode == 0 and proc.stdout.strip(), "EPHEMERAL_KEY_PASS_FAILED")
    fd = os.open(pass_path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "w", encoding="ascii") as handle:
        handle.write(proc.stdout.strip())
    keystore = keys_dir / "ephemeral.p12"
    run(["keytool", "-genkeypair", "-keystore", str(keystore),
         "-storetype", "PKCS12", "-alias", "companion",
         "-storepass:file", str(pass_path), "-keyalg", "RSA",
         "-keysize", "2048", "-validity", "7",
         "-dname", "CN=Disposable Companion Fixture"])
    return keystore, pass_path, "companion"


def normalize_cert_sha256(value):
    normalized = re.sub(r"[:\s]", "", value or "").lower()
    check(re.fullmatch(r"[0-9a-f]{64}", normalized) is not None,
          "CERT_SHA256_FORMAT")
    return normalized


def cert_sha256_from_keystore(keystore, pass_file, alias):
    pem = run(["keytool", "-exportcert", "-rfc", "-keystore", str(keystore),
               "-alias", alias, "-storepass:file", str(pass_file)])
    match = re.search(r"-----BEGIN CERTIFICATE-----(.*?)-----END CERTIFICATE-----",
                      pem, re.S)
    check(match is not None, "CERT_EXPORT_FAILED")
    der = base64.b64decode("".join(match.group(1).split()))
    return hashlib.sha256(der).hexdigest()


def sign_apk(aligned, output, keystore, pass_file, alias):
    run(["apksigner", "sign", "--v4-signing-enabled", "false",
         "--ks", str(keystore), "--ks-key-alias", alias,
         "--ks-pass", f"file:{pass_file}", "--out", str(output), str(aligned)])
    os.chmod(output, 0o644)


def verify_signed(output, expected_cert_sha256):
    expected = normalize_cert_sha256(expected_cert_sha256)
    proc = run(["apksigner", "verify", "--verbose", "--print-certs",
                "--min-sdk-version", MIN_SDK, str(output)])
    check("Verifies" in proc, "APKSIGNER_VERIFY_MISSING")
    check("Number of signers: 1" in proc, "APKSIGNER_SIGNER_COUNT")
    check("Verified using v2 scheme (APK Signature Scheme v2): true" in proc
          or "Verified using v3 scheme (APK Signature Scheme v3): true" in proc,
          "APKSIGNER_SCHEME_MISSING")
    digests = re.findall(
        r"^Signer #\d+ certificate SHA-256 digest: ([0-9a-fA-F:]+)\s*$",
        proc, re.M)
    check(len(digests) == 1, "APKSIGNER_CERT_DIGEST_MISSING")
    actual = normalize_cert_sha256(digests[0])
    check(actual == expected, "APKSIGNER_CERT_DIGEST_MISMATCH")
    return proc


def local_entry_info(archive, info):
    archive.fp.seek(info.header_offset)
    header = archive.fp.read(30)
    check(len(header) == 30, "ZIP_LOCAL_HEADER_TRUNCATED")
    fields = struct.unpack("<4s5H3I2H", header)
    check(fields[0] == b"PK\x03\x04", "ZIP_LOCAL_HEADER_SIGNATURE")
    method, name_len, extra_len = fields[3], fields[9], fields[10]
    data_offset = info.header_offset + 30 + name_len + extra_len
    return method, data_offset


def manifest_component_classes(manifest_tree, package):
    classes = []
    current = ""
    for line in manifest_tree.splitlines():
        element = re.match(r"\s*E: (\S+) ", line)
        if element:
            current = element.group(1)
            continue
        if current not in ("application", "activity", "activity-alias",
                           "service", "receiver", "provider"):
            continue
        attribute = re.search(r':name\(0x01010003\)="([^"]+)"', line)
        if not attribute:
            continue
        name = attribute.group(1)
        if name.startswith("."):
            name = package + name
        elif "." not in name:
            name = package + "." + name
        classes.append(name)
    return classes


def check_launcher_label(badging, label):
    """What the app drawer shows, in every language and for every entry."""
    shown = set(re.findall(r"^application-label[^:]*:'([^']*)'", badging,
                           re.MULTILINE))
    shown |= set(re.findall(r"^(?:application|(?:leanback-)?launchable-"
                            r"activity):.* label='([^']+)'", badging,
                            re.MULTILINE))
    check(shown == {label}, f"BADGING_LABEL_MISMATCH {sorted(shown)}")


def verify_apk_contents(output, payload_dir, info, scratch_dir, res_dir,
                        cfg):
    package = cfg["package"]
    run(["zipalign", "-c", "-p", "4", str(output)])
    run(["unzip", "-tq", str(output)])
    badging = run(["aapt", "dump", "badging", str(output)])
    check(f"package: name='{package}'" in badging,
          "BADGING_PACKAGE_MISMATCH")
    check("versionCode='1'" in badging, "BADGING_VERSION_CODE_MISMATCH")
    check(f"versionName='{cfg['version_name']}'" in badging,
          "BADGING_VERSION_NAME_MISMATCH")
    check(f"sdkVersion:'{MIN_SDK}'" in badging, "BADGING_MIN_SDK_MISMATCH")
    check(f"targetSdkVersion:'{TARGET_SDK}'" in badging, "BADGING_TARGET_SDK_MISMATCH")
    check(f"native-code: '{ABI}'" in badging, "BADGING_NATIVE_CODE_MISMATCH")
    check(f"launchable-activity: name='{cfg['launch_activity']}'"
          in badging, "BADGING_LAUNCHABLE_ACTIVITY_MISMATCH")
    check_launcher_label(badging, cfg["label"])
    check("application-icon-" in badging, "BADGING_APP_ICON_MISSING")
    check("application-debuggable" not in badging, "APK_DEBUGGABLE")

    manifest_tree = run(["aapt", "dump", "xmltree", str(output),
                         "AndroidManifest.xml"])
    manifest_markers = (
        (f'package="{package}"', "MANIFEST_PACKAGE_MISSING"),
        ("android:minSdkVersion(0x0101020c)=(type 0x10)0x1e",
         "MANIFEST_MIN_SDK_MISMATCH"),
        ("android:targetSdkVersion(0x01010270)=(type 0x10)0x22",
         "MANIFEST_TARGET_SDK_MISMATCH"),
        (f'android:label(0x01010001)="{cfg["label"]}"',
         "MANIFEST_LABEL_MISMATCH"),
        ("android:allowBackup(0x01010280)=(type 0x12)0x0",
         "MANIFEST_ALLOW_BACKUP_NOT_FALSE"),
        ("android:usesCleartextTraffic(0x010104ec)=(type 0x12)0x0",
         "MANIFEST_CLEARTEXT_NOT_FALSE"),
        ("android:extractNativeLibs(0x010104ea)=(type 0x12)0xffffffff",
         "MANIFEST_EXTRACT_NATIVE_LIBS_NOT_TRUE"),
        ("android:foregroundServiceType(0x01010599)=(type 0x11)0x1",
         "MANIFEST_FOREGROUND_SERVICE_TYPE_MISMATCH"),
    )
    for marker, failure in manifest_markers:
        check(marker in manifest_tree, failure)
    check(re.search(r"android:icon\([^)]*\)=@0x", manifest_tree) is not None,
          "MANIFEST_ICON_MISSING")
    check(re.search(r"android:roundIcon\([^)]*\)=@0x", manifest_tree) is not None,
          "MANIFEST_ROUND_ICON_MISSING")
    check("android:exported(0x01010010)=(type 0x12)0xffffffff" in manifest_tree,
          "MANIFEST_ACTIVITY_EXPORTED_NOT_TRUE")
    check("android:exported(0x01010010)=(type 0x12)0x0" in manifest_tree,
          "MANIFEST_SERVICE_EXPORTED_NOT_FALSE")

    with zipfile.ZipFile(output) as archive:
        dex_names = sorted(name for name in archive.namelist()
                           if name.startswith("classes") and
                           name.endswith(".dex") and "/" not in name)
        check("classes.dex" in dex_names, "APK_DEX_MISSING")
        dex_dump = ""
        for name in dex_names:
            dex_path = Path(scratch_dir) / name
            dex_path.write_bytes(archive.read(name))
            dex_dump += run(["dexdump", "-d", str(dex_path)], timeout=180)
    for marker in ("Lorg/loa/companion/MainActivity;",
                   "Lorg/loa/companion/CompanionService;",
                   "Lorg/loa/companion/core/AppFlavor;"):
        check(marker in dex_dump, f"DEX_CLASS_MISSING {marker}")
    check(badging.count("launchable-activity:") == 1,
          "BADGING_LAUNCHABLE_ACTIVITY_COUNT")
    for component in manifest_component_classes(manifest_tree, package):
        marker = "L" + component.replace(".", "/") + ";"
        check(marker in dex_dump, f"DEX_COMPONENT_CLASS_MISSING {component}")
    literals = dex_string_literals(dex_dump)
    for marker in cfg["required_dex_strings"]:
        check(marker in literals, f"DEX_STRING_MISSING {marker}")
    for marker in cfg["forbidden_dex_strings"]:
        check(marker not in literals, f"DEX_STRING_FORBIDDEN {marker}")

    runtime = info["runtime_files"]
    assets_dir = payload_dir / "assets" / "runtime"
    expected_assets = {
        f"assets/runtime/{path.relative_to(assets_dir).as_posix()}": path
        for path in assets_dir.rglob("*") if path.is_file()
    }
    check(len(expected_assets) == runtime + 1,
          f"PAYLOAD_ASSET_COUNT_MISMATCH {len(expected_assets)}")
    expected_assets.update({
        f"assets/world/{name}": payload_dir / "assets" / "world" / name
        for name in info.get("world_seed", {})
    })
    libs_dir = payload_dir / "jniLibs" / ABI
    expected_libs = {
        f"lib/{ABI}/{path.name}": path
        for path in libs_dir.iterdir() if path.is_file()
    }
    check(len(expected_libs) == len(info["native_libs"]),
          "PAYLOAD_LIB_COUNT_MISMATCH")

    with zipfile.ZipFile(output) as archive:
        names_list = archive.namelist()
        check(len(names_list) == len(set(names_list)), "APK_DUPLICATE_ENTRIES")
        names = set(names_list)
        for name in names_list:
            check(name and not name.startswith("/") and "\\" not in name
                  and "\x00" not in name and not name.endswith("/")
                  and ".." not in name.split("/"),
                  f"APK_UNSAFE_ENTRY {name!r}")
            info_entry = archive.getinfo(name)
            file_type = (info_entry.external_attr >> 16) & 0o170000
            check(file_type in (0, 0o100000), f"APK_SPECIAL_ENTRY {name!r}")
        expected_res = expected_resource_entries(res_dir)
        required_top = {"AndroidManifest.xml", "resources.arsc", "classes.dex"}
        check(required_top <= names, "APK_REQUIRED_ENTRY_MISSING")
        allowed = (required_top | set(expected_assets) | set(expected_libs)
                   | set(expected_res))
        unexpected = sorted(name for name in names
                            if name not in allowed
                            and not name.startswith("META-INF/")
                            and not (name.startswith("classes") and
                                     name.endswith(".dex") and "/" not in name))
        check(not unexpected, f"APK_UNEXPECTED_ENTRIES {unexpected[:5]}")
        missing_res = sorted(set(expected_res) - names)
        check(not missing_res, f"APK_RESOURCES_MISSING {missing_res[:5]}")
        for name, source in sorted(expected_res.items()):
            data = archive.read(name)
            check(len(data) <= 1024 * 1024, f"APK_RESOURCE_TOO_LARGE {name}")
            if source.suffix == ".png":     # pictures go in as they are
                check(data == source.read_bytes(),
                      f"APK_PICTURE_CHANGED {name}")
            check(not data.startswith(b"\x7fELF"),
                  f"APK_RESOURCE_ELF {name}")
        missing_assets = sorted(set(expected_assets) - names)
        check(not missing_assets, f"APK_ASSETS_MISSING {missing_assets[:5]}")
        missing_libs = sorted(set(expected_libs) - names)
        check(not missing_libs, f"APK_LIBS_MISSING {missing_libs[:5]}")
        dex_all = sorted(name for name in names
                         if name.startswith("classes") and
                         name.endswith(".dex") and "/" not in name)
        expected_dex = ["classes.dex"] + [
            f"classes{i}.dex" for i in range(2, len(dex_all) + 1)]
        check(set(dex_all) == set(expected_dex), "APK_DEX_NUMBERING")
        arsc_info = archive.getinfo("resources.arsc")
        arsc_method, arsc_offset = local_entry_info(archive, arsc_info)
        check(arsc_method == zipfile.ZIP_STORED and arsc_offset % 4 == 0,
              "APK_RESOURCES_ARSC_UNALIGNED_OR_COMPRESSED")
        for apk_name in expected_libs:
            lib_info = archive.getinfo(apk_name)
            lib_method, lib_offset = local_entry_info(archive, lib_info)
            if lib_method == zipfile.ZIP_STORED:
                check(lib_offset % 4096 == 0,
                      f"APK_STORED_LIB_NOT_PAGE_ALIGNED {apk_name}")
        for apk_name, source in expected_assets.items():
            digest = hashlib.sha256()
            with archive.open(apk_name) as handle:
                for chunk in iter(lambda: handle.read(1024 * 1024), b""):
                    digest.update(chunk)
            check(digest.hexdigest() == sha256_file(source),
                  f"APK_ASSET_HASH_MISMATCH {apk_name}")
            with archive.open(apk_name) as handle:
                head = handle.read(4)
            check(head != b"\x7fELF", f"APK_ASSET_ELF {apk_name}")
        for apk_name, source in expected_libs.items():
            check(archive.getinfo(apk_name).file_size == source.stat().st_size,
                  f"APK_LIB_SIZE_MISMATCH {apk_name}")
            digest = hashlib.sha256()
            with archive.open(apk_name) as handle:
                for chunk in iter(lambda: handle.read(1024 * 1024), b""):
                    digest.update(chunk)
            check(digest.hexdigest() == sha256_file(source),
                  f"APK_LIB_HASH_MISMATCH {apk_name}")
        dex_info = archive.getinfo("classes.dex")
        check(dex_info.file_size > 0, "APK_DEX_EMPTY")
    return badging



def world_label(info, cfg, private_test):
    """The production app never carries content that may not be distributed."""
    if "world_seed" not in info:
        return "none"
    if not private_test:
        return "distributable"
    check(cfg["name"] != "production", "PRIVATE_TEST_WITH_PRODUCTION_FLAVOR")
    return "private_test_only"


def audit_companion_apk(path, private_test):
    audit_path = REPO / "tools/android_distribution_audit.py"
    spec = importlib.util.spec_from_file_location(
        "android_distribution_audit_for_apk", audit_path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    try:
        module.audit_apk(path, private_test)
    except module.AuditFailure as exc:
        fail(str(exc))

def verify_tamper_rejected(output, workdir):
    invalid = workdir / "tampered.apk"
    shutil.copy2(output, invalid)
    run(["zip", "-qd", str(invalid), "classes.dex"])
    proc = subprocess.run(["apksigner", "verify", str(invalid)],
                          stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                          text=True, timeout=120)
    check(proc.returncode != 0, "TAMPERED_APK_ACCEPTED")


def publish_output(built, output):
    os.replace(built, output)
    os.chmod(output, 0o644)
    for path in (output, output.parent):
        fd = os.open(path, os.O_RDONLY)
        try:
            os.fsync(fd)
        finally:
            os.close(fd)


def main():
    parser = argparse.ArgumentParser(
        description="Build and verify the ARM64 companion APK")
    parser.add_argument("--payload", default=str(DEFAULT_PAYLOAD))
    parser.add_argument("--output", default=str(DEFAULT_OUTPUT))
    parser.add_argument("--manifest", default=str(DEFAULT_MANIFEST))
    parser.add_argument("--res-dir", default=str(DEFAULT_RES))
    parser.add_argument("--source-dir", default=str(DEFAULT_SOURCES))
    parser.add_argument("--flavor", choices=sorted(FLAVORS),
                        help="application flavor; required with --verify-only, "
                             "defaults to production for builds")
    parser.add_argument("--keystore",
                        help="PKCS12/JKS signing keystore (production key)")
    parser.add_argument("--ks-pass-file", help="file containing keystore password")
    parser.add_argument("--ks-alias", default="companion")
    parser.add_argument("--ephemeral-key", action="store_true",
                        help="use a disposable temporary key (not for distribution)")
    parser.add_argument("--unsigned", action="store_true",
                        help="write an aligned, checked, unsigned APK for "
                             "signing elsewhere; it cannot be installed as is")
    parser.add_argument("--expected-cert-sha256",
                        help="required signer certificate SHA-256 pin for verification")
    parser.add_argument("--expected-source-revision",
                        help="optional source commit pin for payload provenance")
    parser.add_argument("--private-test", action="store_true",
                        help="allow a test flavor to carry server database "
                             "content that must not be distributed")
    parser.add_argument("--verify-only", action="store_true",
                        help="verify an existing signed APK against the payload")
    args = parser.parse_args()

    try:
        jar, lambda_stubs = android_env()
        payload_dir = Path(args.payload).resolve()
        raw_output = Path(args.output)
        check(not raw_output.is_symlink(), "OUTPUT_IS_SYMLINK")
        output = raw_output.resolve()
        manifest = Path(args.manifest).resolve()
        source_dir = Path(args.source_dir).resolve()
        payload_mod = load_payload_module()
        info = payload_mod.verify_payload(payload_dir)
        if args.expected_source_revision:
            check(info.get("source_revision") == args.expected_source_revision,
                  "APK_SOURCE_REVISION_PIN_MISMATCH")
        if args.verify_only:
            check(args.expected_cert_sha256,
                  "VERIFY_REQUIRES_EXPECTED_CERT_SHA256")
            check(args.flavor, "VERIFY_REQUIRES_EXPECTED_FLAVOR")
        cfg = flavor_config(args.flavor if args.flavor is not None
                            else "production")

        world = world_label(info, cfg, args.private_test)

        if args.verify_only:
            check(output.is_file(), f"MISSING_APK {output}")
            expected_cert = normalize_cert_sha256(args.expected_cert_sha256)
            workdir = Path(tempfile.mkdtemp(prefix="companion-apk-verify."))
            try:
                verify_signed(output, expected_cert)
                verify_apk_contents(output, payload_dir, info, workdir,
                                    args.res_dir, cfg)
                audit_companion_apk(output, args.private_test)
                verify_tamper_rejected(output, workdir)
            finally:
                shutil.rmtree(workdir, ignore_errors=True)
            sha = sha256_file(output)
            print(f"ANDROID_COMPANION_APK_VERIFY_PASS output={output} "
                  f"flavor={cfg['name']} package={cfg['package']} "
                  f"bytes={output.stat().st_size} sha256={sha} "
                  f"cert_sha256={expected_cert} "
                  f"source_revision={info['source_revision']} "
                  f"provenance_sha256={info['provenance_sha256']} "
                  f"payload_info_sha256="
                  f"{sha256_file(payload_dir / 'payload.json')} "
                  f"payload_stage={info['stage_manifest_sha256']} "
                  f"native_libs={len(info['native_libs'])} "
                  f"runtime_files={info['runtime_files']} "
                  f"world_content={world} signed=yes "
                  f"tamper_rejected=yes host_only=yes")
            return 0

        check(manifest.is_file(), f"MISSING_MANIFEST {manifest}")
        check(source_dir.is_dir(), f"MISSING_SOURCE_DIR {source_dir}")
        payload_mod.check_payload_source_current(payload_dir, info)
        supplied_key = bool(args.keystore or args.ks_pass_file)
        if args.unsigned:
            check(not supplied_key and not args.ephemeral_key and
                  not args.expected_cert_sha256, "UNSIGNED_WITH_KEY_ARGUMENTS")
        elif supplied_key:
            check(args.keystore and args.ks_pass_file,
                  "KEY_ARGUMENTS_INCOMPLETE")
            keystore = Path(args.keystore).resolve()
            pass_file = Path(args.ks_pass_file).resolve()
            check(keystore.is_file(), f"MISSING_KEYSTORE {keystore}")
            check(pass_file.is_file(), f"MISSING_KS_PASS_FILE {pass_file}")
            check((pass_file.stat().st_mode & 0o077) == 0,
                  "KS_PASS_FILE_PERMISSIONS")
            alias = args.ks_alias
            key_label = "keystore_supplied"
        elif args.ephemeral_key:
            keystore = pass_file = alias = None
            key_label = "ephemeral_key=yes_not_for_distribution"
        else:
            fail("SIGNING_KEY_REQUIRED use --keystore/--ks-pass-file or --ephemeral-key")
        output.parent.mkdir(parents=True, exist_ok=True)
        workdir = Path(tempfile.mkdtemp(prefix=".companion-apk-", dir=str(output.parent)))
        keys_dir = None
        try:
            build_manifest = manifest
            build_sources = source_dir
            if cfg["overlay"] is not None:
                build_manifest = workdir / "AndroidManifest.xml"
                derive_flavor_manifest(manifest, build_manifest, cfg)
                build_sources = workdir / "sources"
                overlay_sources(source_dir, cfg["overlay"],
                                build_sources, cfg["overlay_files"])
            validate_flavor_sources(build_sources, cfg)
            raw_apk = build_unsigned(payload_dir, info, build_manifest,
                                     args.res_dir, build_sources, workdir,
                                     jar, lambda_stubs)
            aligned = workdir / "aligned.apk"
            run(["zipalign", "-f", "-p", "4", str(raw_apk), str(aligned)])
            if args.unsigned:
                verify_apk_contents(aligned, payload_dir, info, workdir,
                                    args.res_dir, cfg)
                audit_companion_apk(aligned, args.private_test)
                publish_output(aligned, output)
                print(f"ANDROID_COMPANION_APK_UNSIGNED_PASS output={output} "
                      f"flavor={cfg['name']} package={cfg['package']} "
                      f"bytes={output.stat().st_size} "
                      f"sha256={sha256_file(output)} "
                      f"source_revision={info['source_revision']} "
                      f"provenance_sha256={info['provenance_sha256']} "
                      f"payload_info_sha256="
                      f"{sha256_file(payload_dir / 'payload.json')} "
                      f"payload_stage={info['stage_manifest_sha256']} "
                      f"native_libs={len(info['native_libs'])} "
                      f"runtime_files={info['runtime_files']} "
                      f"world_content={world} signed=no "
                      f"installable=no host_only=yes")
                return 0
            if not supplied_key:
                keys_dir = Path(tempfile.mkdtemp(prefix="companion-keys.", dir="/tmp"))
                keystore, pass_file, alias = generate_ephemeral_key(keys_dir)
            expected_cert = cert_sha256_from_keystore(keystore, pass_file, alias)
            if args.expected_cert_sha256:
                pinned_cert = normalize_cert_sha256(args.expected_cert_sha256)
                check(pinned_cert == expected_cert, "CERT_DIGEST_MISMATCH")
            signed = workdir / "signed.apk"
            sign_apk(aligned, signed, keystore, pass_file, alias)
            verify_signed(signed, expected_cert)
            verify_apk_contents(signed, payload_dir, info, workdir,
                                args.res_dir, cfg)
            audit_companion_apk(signed, args.private_test)
            verify_tamper_rejected(signed, workdir)
            publish_output(signed, output)
            sha = sha256_file(output)
            print(f"ANDROID_COMPANION_APK_PASS output={output} "
                  f"flavor={cfg['name']} package={cfg['package']} "
                  f"bytes={output.stat().st_size} sha256={sha} "
                  f"cert_sha256={expected_cert} "
                  f"source_revision={info['source_revision']} "
                  f"provenance_sha256={info['provenance_sha256']} "
                  f"payload_info_sha256="
                  f"{sha256_file(payload_dir / 'payload.json')} "
                  f"payload_stage={info['stage_manifest_sha256']} "
                  f"native_libs={len(info['native_libs'])} "
                  f"runtime_files={info['runtime_files']} "
                  f"world_content={world} signed=yes "
                  f"verified=yes tamper_rejected=yes {key_label} "
                  f"host_only=yes")
            return 0
        finally:
            shutil.rmtree(workdir, ignore_errors=True)
            if keys_dir is not None:
                shutil.rmtree(keys_dir, ignore_errors=True)
    except ApkFailure as exc:
        print(f"ANDROID_COMPANION_APK_FAIL: {exc}")
        return 1
    except Exception as exc:
        print(f"ANDROID_COMPANION_APK_FAIL: {type(exc).__name__}: {exc}")
        return 1


if __name__ == "__main__":
    sys.exit(main())
