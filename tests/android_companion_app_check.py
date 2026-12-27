#!/usr/bin/env python3
"""Host-side compile/behavior checks for the Android companion core source.

Compiles the pure-Java core with the host JDK, runs its self-test, and checks
generated game-data manifests are byte-identical in canonical form to
tools/game_data_manifest.py on synthetic fixtures. This is source/behavior
evidence only, not Android SDK/APK/device evidence.
"""
import argparse
import json
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
FIRST_START_TEST = (
    REPO / "contrib/android/app/src/test/java/org/loa/companion"
    / "FirstStartSelfTest.java")
PERSISTENCE_TEST = FIRST_START_TEST.with_name("ServicePersistenceSelfTest.java")
EDITOR_TEST = FIRST_START_TEST.with_name("ConfigEditorSelfTest.java")
NETWORK_TEST = FIRST_START_TEST.with_name("NetworkSettingsSelfTest.java")
DATABASE_TEST = FIRST_START_TEST.with_name("DatabasePageSelfTest.java")
CHARACTER_TEST = FIRST_START_TEST.with_name("CharacterPageSelfTest.java")
ACCOUNT_TEST = FIRST_START_TEST.with_name("AccountPageSelfTest.java")
EXTRACTION_TEST = FIRST_START_TEST.with_name("ExtractionPageSelfTest.java")
PICKER_TEST = FIRST_START_TEST.with_name("PickerReturnSelfTest.java")
APP_MAIN = REPO / "contrib/android/app/src/main/java/org/loa/companion"
CORE_MAIN = APP_MAIN / "core"
CORE_TEST = REPO / "contrib/android/app/src/test/java/org/loa/companion/core"
STAGE_QA_ROOT = REPO / "contrib/android/app/src/stageqa23/java"
STAGE_QA_CORE = STAGE_QA_ROOT / "org/loa/companion/core"
ANDROID_NS = "http://schemas.android.com/apk/res/android"
ANDROID = "{" + ANDROID_NS + "}"
sys.path.insert(0, str(REPO / "tools"))
import game_data_manifest as manifest_tool  # noqa: E402


class CheckFailure(Exception):
    pass


def check(condition, message):
    if not condition:
        raise CheckFailure(message)


def run(cmd, timeout=120):
    proc = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
    check(proc.returncode == 0,
          f"COMMAND_FAILED rc={proc.returncode} cmd={cmd!r}\n"
          f"out={proc.stdout[-1000:]!r}\nerr={proc.stderr[-1500:]!r}")
    return proc


def jdk_tools(tmp):
    javac = shutil.which("javac")
    java = shutil.which("java")
    check(javac and java, "JDK_TOOLS_MISSING")
    if subprocess.run([javac, "-version"], capture_output=True,
                      text=True).returncode == 0:
        return javac, java, []
    java_home = Path(javac).resolve().parent.parent
    fake = tmp / "fake-jdk"
    (fake / "conf/security/policy").mkdir(parents=True)
    for name in ("lib", "bin", "jmods", "legal", "include", "release"):
        source = java_home / name
        if source.exists():
            (fake / name).symlink_to(source)
    (fake / "conf/security/java.security").write_text(
        "security.provider.1=sun.security.provider.Sun\n"
        "security.provider.2=sun.security.rsa.SunRsaSign\n"
        "security.provider.3=sun.security.ssl.SunJSSE\n"
        "security.provider.4=com.sun.crypto.provider.SunJCE\n"
        "securerandom.source=file:/dev/urandom\n", encoding="utf-8")
    for name in ("limited", "unlimited"):
        policy = java_home / "conf/security/policy" / name
        if policy.exists():
            (fake / "conf/security/policy" / name).symlink_to(policy)
    policy_file = java_home / "conf/security/java.policy"
    if policy_file.exists():
        (fake / "conf/security/java.policy").symlink_to(policy_file)
    javac_check = subprocess.run(
        [javac, f"-J-Djava.home={fake}", "-version"],
        capture_output=True, text=True)
    check(javac_check.returncode == 0,
          f"JAVAC_UNUSABLE err={javac_check.stderr[-500:]!r}")
    return javac, java, [f"-Djava.home={fake}"]


def dbc_bytes():
    return struct.pack("<4sIIII", b"WDBC", 1, 4, 4, 1) + b"1234\0"


def db2_bytes(build, min_index=0, max_index=0):
    header_size = 48 if build > 12880 else 32
    index_size = 0 if max_index == 0 else (max_index - min_index + 1) * 6
    body = b"\0" * 4 + b"\0"
    header = struct.pack("<4sIIIIIII", b"WDB2", 1, 4, 4, 1, 0, build, 0)
    if build > 12880:
        header += struct.pack("<IIII", min_index, max_index, 0, 0)
        header += b"\0" * index_size
    return header + body


def make_fixture(root, db2_variant=False):
    for name in manifest_tool.REQUIRED_ROOTS:
        (root / name).mkdir(parents=True, exist_ok=True)
    (root / "dbc/Test.dbc").write_bytes(dbc_bytes())
    (root / "dbc/Empty.dbc").write_bytes(b"")
    if db2_variant:
        (root / "dbc/Legacy.db2").write_bytes(db2_bytes(18414))
        (root / "dbc/Modern.db2").write_bytes(db2_bytes(18415, 1, 3))
    (root / "dbc/sub").mkdir()
    (root / "dbc/sub/Nested.dbc").write_bytes(dbc_bytes())
    (root / "maps/0001_01_02.map").write_bytes(b"\x01\x02\x03")
    (root / "maps/0001_01_03.map").write_bytes(b"\x04\x05")
    (root / "vmaps/0001_01_02.vmtile").write_bytes(b"\x06")
    (root / "mmaps/0001_01_02.mmtile").write_bytes(b"\x07")
    (root / "cameras/0001.cam").write_bytes(b"\x08")
    (root / "cameras/caf\u00e9.cam").write_bytes(b"\x09")


def parse_flavor(path):
    text = Path(path).read_text(encoding="utf-8")
    values = {}
    pattern = re.compile(
        r"public static final (?:String|int) ([A-Z0-9_]+)\s*=\s*"
        r"(?:\"([^\"]*)\"|([0-9]+));")
    for name, string_value, int_value in pattern.findall(text):
        values[name] = string_value if int_value == "" else int_value
    check(len(values) == 14, f"FLAVOR_PARSE_FAILED {path.name}")
    return values


GAME_PORTS = ("DEFAULT_AUTH_PORT", "DEFAULT_WORLD_PORT")


def validate_app_wiring():
    manifest_path = REPO / "contrib/android/app/src/main/AndroidManifest.xml"
    check(manifest_path.is_file(), "ANDROID_MANIFEST_MISSING")
    root = ET.parse(manifest_path).getroot()
    check(root.tag == "manifest", "MANIFEST_TAG")
    check(root.get("package") == "org.loa.companion", "MANIFEST_PACKAGE")
    check(not root.get(ANDROID + "debuggable"), "MANIFEST_DEBUGGABLE")
    uses_sdk = root.find("uses-sdk")
    check(uses_sdk is not None, "USES_SDK_MISSING")
    check(uses_sdk.get(ANDROID + "minSdkVersion") == "30",
          "USES_SDK_MIN")
    check(uses_sdk.get(ANDROID + "targetSdkVersion") == "34",
          "USES_SDK_TARGET")
    permissions = {
        elem.get(ANDROID + "name") for elem in root.findall("uses-permission")
    }
    expected_permissions = {
        "android.permission.INTERNET",
        "android.permission.FOREGROUND_SERVICE",
        "android.permission.FOREGROUND_SERVICE_DATA_SYNC",
        "android.permission.FOREGROUND_SERVICE_SPECIAL_USE",
        "android.permission.POST_NOTIFICATIONS",
        "android.permission.WAKE_LOCK",
    }
    check(permissions == expected_permissions,
          f"MANIFEST_PERMISSIONS {sorted(permissions)}")
    app = root.find("application")
    check(app is not None, "APPLICATION_MISSING")
    check(app.get(ANDROID + "allowBackup") == "false",
          "APPLICATION_ALLOW_BACKUP")
    check(app.get(ANDROID + "fullBackupContent") == "false",
          "APPLICATION_FULL_BACKUP")
    check(app.get(ANDROID + "extractNativeLibs") == "true",
          "APPLICATION_EXTRACT_NATIVE_LIBS")
    check(app.get(ANDROID + "usesCleartextTraffic") == "false",
          "APPLICATION_CLEARTEXT")
    check(app.get(ANDROID + "label") == "MoPDroid Server",
          "APPLICATION_LABEL")
    check(app.get(ANDROID + "icon") == "@mipmap/ic_launcher",
          "APPLICATION_ICON")
    check(app.get(ANDROID + "roundIcon") == "@mipmap/ic_launcher",
          "APPLICATION_ROUND_ICON")
    res_dir = manifest_path.parent / "res"
    icon_path = res_dir / "mipmap-anydpi-v26/ic_launcher.xml"
    foreground_path = res_dir / "drawable/ic_launcher_foreground.xml"
    colors_path = res_dir / "values/colors.xml"
    for resource in (icon_path, foreground_path, colors_path):
        check(resource.is_file(), f"APP_RESOURCE_MISSING {resource.name}")
        try:
            resource_root = ET.parse(resource).getroot()
        except ET.ParseError as exc:
            raise CheckFailure(f"APP_RESOURCE_INVALID {resource.name}: {exc}")
        check(resource_root is not None, f"APP_RESOURCE_INVALID {resource.name}")
    adaptive = ET.parse(icon_path).getroot()
    check(adaptive.tag == "adaptive-icon", "ADAPTIVE_ICON_TAG")
    check(adaptive.find("background") is not None and
          adaptive.find("foreground") is not None,
          "ADAPTIVE_ICON_PARTS")
    # Shape and picture: tests/android_icon_mask_check.py
    check(ET.parse(foreground_path).getroot().tag == "inset" and
          (res_dir / "drawable-nodpi/mopdroid_server.png").is_file(),
          "FOREGROUND_ARTWORK")
    identity = (CORE_MAIN / "AppIdentity.java").read_text(encoding="utf-8")
    check(f'NAME = "{app.get(ANDROID + "label")}"' in identity and
          f'VERSION = "{root.get(ANDROID + "versionName")}"' in identity,
          "NAME_OR_VERSION_DIFFERS")
    check(not app.get(ANDROID + "networkSecurityConfig"),
          "APPLICATION_NETWORK_CONFIG_UNEXPECTED")
    activities = app.findall("activity")
    check(len(activities) == 1, "ACTIVITY_COUNT")
    activity = activities[0]
    check(activity.get(ANDROID + "name") == ".MainActivity",
          "ACTIVITY_NAME")
    check(activity.get(ANDROID + "exported") == "true",
          "ACTIVITY_EXPORTED")
    actions = [el.get(ANDROID + "name")
               for el in activity.findall("intent-filter/action")]
    categories = [el.get(ANDROID + "name")
                  for el in activity.findall("intent-filter/category")]
    check("android.intent.action.MAIN" in actions, "ACTIVITY_MAIN_ACTION")
    check("android.intent.category.LAUNCHER" in categories,
          "ACTIVITY_LAUNCHER_CATEGORY")
    services = {el.get(ANDROID + "name"): el for el in app.findall("service")}
    check(len(services) == 4, "SERVICE_COUNT")
    check(set(services) == {".CompanionService", ".GameServerService",
                            ".ExtractionService", ".ImportService"},
          "SERVICE_NAME")
    import_service = services[".ImportService"]
    check(import_service.get(ANDROID + "exported") == "false" and
          import_service.get(ANDROID + "stopWithTask") == "false" and
          import_service.get(ANDROID + "foregroundServiceType") ==
          "dataSync", "IMPORT_SERVICE_ATTRIBUTES")
    service = services[".CompanionService"]
    check(service.get(ANDROID + "exported") == "false",
          "SERVICE_EXPORTED")
    check(service.get(ANDROID + "foregroundServiceType") == "dataSync",
          "SERVICE_FOREGROUND_TYPE")
    game_service = services[".GameServerService"]
    check(game_service.get(ANDROID + "exported") == "false",
          "GAME_SERVICE_EXPORTED")
    check(game_service.get(ANDROID + "stopWithTask") == "false",
          "GAME_SERVICE_STOP_WITH_TASK")
    check(game_service.get(ANDROID + "foregroundServiceType") ==
          "specialUse", "GAME_SERVICE_FOREGROUND_TYPE")
    subtype = [prop for prop in game_service.findall("property")
               if prop.get(ANDROID + "name") ==
               "android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE"]
    check(len(subtype) == 1 and bool(subtype[0].get(ANDROID + "value")),
          "GAME_SERVICE_SUBTYPE")
    extraction_service = services[".ExtractionService"]
    check(extraction_service.get(ANDROID + "exported") == "false",
          "EXTRACTION_SERVICE_EXPORTED")
    check(extraction_service.get(ANDROID + "stopWithTask") == "false",
          "EXTRACTION_SERVICE_STOP_WITH_TASK")
    check(extraction_service.get(ANDROID + "foregroundServiceType") ==
          "specialUse", "EXTRACTION_SERVICE_FOREGROUND_TYPE")
    extraction_subtype = [prop for prop in extraction_service.findall("property")
                          if prop.get(ANDROID + "name") ==
                          "android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE"]
    check(len(extraction_subtype) == 1 and
          bool(extraction_subtype[0].get(ANDROID + "value")),
          "EXTRACTION_SERVICE_SUBTYPE")
    check(not app.findall("provider"), "PROVIDER_UNEXPECTED")
    check(not app.findall("receiver"), "RECEIVER_UNEXPECTED")

    expected_core = {
        "FileModes.java", "CompanionLayout.java", "CompanionSettings.java",
        "AppFlavor.java",
        "BackendConfig.java", "HelperRunner.java", "ControlHelper.java",
        "PowerState.java", "GameDataManifest.java", "Json.java",
        "GameDataInspection.java", "GameDataRepair.java",
        "CompanionOperations.java", "SafImport.java", "RuntimeAssets.java",
        "FailureHints.java", "FailureRecord.java", "PlayerbotConfig.java",
        "BackupCatalog.java", "BackupExporter.java",
        "BackupGuard.java", "StatusSummary.java", "AccountAdmin.java",
        "ServerLifecycle.java", "SetupState.java", "WorldContent.java", "ImportFeedback.java", "ImportSession.java", "ActionNote.java", "StagingProgress.java", "PortSync.java", "LocalNetwork.java", "DatabasePackage.java",
        "BundledWorld.java", "WorldSetup.java",
        "DashboardTheme.java", "DashboardState.java",
        "ExtractionAvailability.java", "ExtractionState.java",
        "ExtractionAttempt.java", "TerrainCoverage.java",
        "ExtractionEngine.java", "SourceValidation.java",
        "ExtractionProcessExecutor.java", "ExtractionStatusStore.java",
        "ExtractionProgress.java", "ExtractionRunStore.java",
        "AccountGuide.java", "OfflineSetup.java",
        "ExtractionStop.java", "ExtractionThermal.java",
        "ExtractionLock.java", "RefreshSession.java", "ReadinessCache.java",
        "BackendActionGate.java", "TimedWakeLease.java",
    }
    actual_core = {p.name for p in CORE_MAIN.glob("*.java")}
    check(expected_core <= actual_core,
          f"CORE_SOURCES_MISSING {sorted(expected_core - actual_core)}")
    production_flavor = parse_flavor(CORE_MAIN / "AppFlavor.java")
    qa_flavor_path = (REPO / "contrib/android/app/src/qa/java/org/loa/"
                      "companion/core/AppFlavor.java")
    check(qa_flavor_path.is_file(), "QA_FLAVOR_SOURCE_MISSING")
    qa_flavor = parse_flavor(qa_flavor_path)
    expected_production = {
        "ACTION_PREFIX": "org.loa.companion.action",
        "BADGE": "",
        "EXTRA_PREFIX": "org.loa.companion.extra",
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
    check(production_flavor == expected_production,
          f"PRODUCTION_FLAVOR_CHANGED {production_flavor}")
    check(set(qa_flavor) == set(expected_production),
          "QA_FLAVOR_KEYS")
    # Each uses the address a game client expects, so only one of them can
    # serve at a time; everything else has to be its own.
    taken = {value for key, value in production_flavor.items()
             if key not in GAME_PORTS}
    for name in ("qa", "stageqa23", "firstrun24", "reuse24", "preview25"):
        flavor = parse_flavor(REPO / "contrib/android/app/src" / name /
                              "java/org/loa/companion/core/AppFlavor.java")
        check(set(flavor) == set(expected_production),
              f"FLAVOR_KEYS {name}")
        check([flavor[key] for key in GAME_PORTS] == ["3724", "8085"],
              f"FLAVOR_GAME_PORTS {name} {flavor}")
        own = {value for key, value in flavor.items()
               if key not in GAME_PORTS}
        check(len(own) == len(flavor) - 2 and not taken & own and
              1024 <= int(flavor["DEFAULT_CONTROL_PORT"]) < 32768,
              f"FLAVOR_NOT_DISTINCT {name} {flavor}")
        for prefix in ("ACTION_PREFIX", "EXTRA_PREFIX"):
            check(flavor[prefix].startswith(f"org.loa.companion.{name}."),
                  f"FLAVOR_PREFIX {name} {prefix}")
        check(flavor["BADGE"].strip(), f"FLAVOR_WITHOUT_BADGE {name}")
        taken |= own
    for name in ("StagingSmoke.java", "StageSmokeActivity.java"):
        check(not (CORE_MAIN / name).exists() and
              not (APP_MAIN / name).exists(),
              f"STAGE_QA_SOURCE_IN_PRODUCTION {name}")
    for name in ("MainActivity.java", "CompanionService.java",
                 "GameServerService.java", "ExtractionService.java",
                 "ImportService.java", "AndroidAssetSource.java",
                 "AndroidAppEnds.java", "AndroidWakeLock.java",
                 "AndroidWorldSeed.java", "BatteryNotice.java",
                 "ConfigEditor.java", "NetworkSettings.java",
                 "DatabasePage.java", "CharacterPage.java"):
        check((APP_MAIN / name).is_file(), f"APP_SOURCE_MISSING {name}")

    main_sources = list(CORE_MAIN.glob("*.java")) + [
        APP_MAIN / "MainActivity.java", APP_MAIN / "CompanionService.java",
        APP_MAIN / "GameServerService.java",
        APP_MAIN / "ExtractionService.java",
        APP_MAIN / "ImportService.java",
        APP_MAIN / "AndroidAssetSource.java",
        APP_MAIN / "AndroidAppEnds.java",
        APP_MAIN / "AndroidWakeLock.java",
        APP_MAIN / "AndroidWorldSeed.java", APP_MAIN / "BatteryNotice.java",
        APP_MAIN / "ConfigEditor.java", APP_MAIN / "NetworkSettings.java",
        APP_MAIN / "DatabasePage.java", APP_MAIN / "CharacterPage.java"]
    for source in main_sources:
        text = source.read_text(encoding="utf-8")
        if source.name != "AppFlavor.java":
            check(re.search(r"\b(3724|8085|49152)\b", text) is None,
                  f"PRODUCTION_PORT_LITERAL_OUTSIDE_FLAVOR {source.name}")
            check("local_game_server" not in text and
                  "game_data_extraction" not in text,
                  f"PRODUCTION_CHANNEL_LITERAL_OUTSIDE_FLAVOR {source.name}")
            check("/data/data/org.loa.companion" not in text,
                  f"HARDCODED_DATA_ROOT {source.name}")
    banned_apis = [
        r"\bFiles\.readString\(", r"\bFiles\.writeString\(",
        r"\bList\.of\(", r"\bMap\.of\(", r"\bSet\.of\(", r"\bPath\.of\(",
        r"\.isBlank\(", r"\.repeat\(", r"\.strip\(",
        r"\b\w+\.readAllBytes\(\)",
    ]
    forbidden_android = [
        "android.webkit.WebView", "setJavaScriptEnabled",
        "addJavascriptInterface", "MODE_WORLD_READABLE",
        "MODE_WORLD_WRITEABLE", "System.exit(",
    ]
    for source in main_sources:
        text = source.read_text(encoding="utf-8")
        for pattern in banned_apis:
            check(re.search(pattern, text) is None,
                  f"MAIN_API_TOO_NEW {source.name} {pattern}")
        for token in forbidden_android:
            check(token not in text,
                  f"MAIN_FORBIDDEN_TOKEN {source.name} {token}")
        check("http://" not in text and "https://" not in text,
              f"MAIN_RAW_URL {source.name}")
        check("ACCESS_FINE_LOCATION" not in text and
              "ACCESS_COARSE_LOCATION" not in text,
              f"MAIN_LOCATION_TOKEN {source.name}")
        if source.name != "AppFlavor.java":
            check('"org.loa.companion.action' not in text and
                  '"org.loa.companion.extra' not in text,
                  f"MAIN_HARDCODED_ACTION_ID {source.name}")

    activity_text = (APP_MAIN / "MainActivity.java").read_text(
        encoding="utf-8")
    activity_required = [
        "Intent.ACTION_OPEN_DOCUMENT_TREE",
        "Intent.ACTION_OPEN_DOCUMENT",
        "DatabasePackage.extractWorldSql",
        "WorldSetup.fill(", "WorldSetup.end(", "WorldSetup.bundled(",
        "AndroidWorldSeed.load(getAssets())",
        "CompanionOperations.hasCompletedDbInit",
        "Import server database package (.zip)",
        "REQUEST_DB_ZIP", "confirmDatabasePackage",
        "chooseDatabasePackage", "unpackDatabasePackage",
        "takePersistableUriPermission",
        "DocumentsContract.buildChildDocumentsUriUsingTree",
        "GameDataManifest.generate",
        "CompanionOperations.verifyGameData",
        "GameDataManifest.read",
        "GameDataInspection.inspect",
        "GameDataInspection.findDataRoot",
        "GameDataRepair.plan", "GameDataRepair.repair",
        "CompanionOperations.verifyGameDataForRepair",
        "Check game data", "Repair missing items",
        "REQUEST_REPAIR_TREE", "chooseRepairSource",
        "prepareRepairSource", "confirmGameDataRepair",
        "startGameDataRepair", "repairGameData",
        "GAME_DATA_ROOT_AMBIGUOUS", "GAME_DATA_ROOT_MISSING",
        "hasGameRepairJournal", "Interrupted repair journal present",
        "SafImport.prepareRoot", "SafImport.copyTree", "SafImport.cleanup",
        "OfflineSetup.ensureDatabase", "OfflineSetup.Result",
        "CompanionOperations.backup",
        "CompanionOperations.restore", "CompanionOperations.listBackups",
        "ControlHelper.pair", "ControlHelper.revoke",
        "BackendConfig.create", "PowerState.writeActivity",
        "startForegroundService", "RuntimeAssets.extract",
        "new AndroidAssetSource(getAssets())",
        "FailureHints.hint", "FailureHints.hintFromMessage",
        "FailureHints.userMessage", "FailureHints.historicalMessage",
        "FailureHints.recoveryMessage",
        "FailureHints.RECOVERY_CHECKING_MESSAGE",
        "StatusSummary.evaluate", "StatusSummary.stale",
        "ScheduledExecutorService", "staleTicker.shutdownNow",
        "refreshStaleIndicator",
        "Intent.ACTION_CREATE_DOCUMENT", "BackupExporter.export",
        "BackupGuard.requireStopped", "requireStoppedForBackup",
        "Export latest backup", "openOutputStream", "\"wt\"",
        "EXPORT_PICKER_UNAVAILABLE", "Backup export already in progress",
        "Start here", "settingsSetupCard", "settingsSetupMessageView",
        "Refresh backup list", "formatBackupList",
        "Resume previous import", "resumePreviousImport",
        "folder checked. Nothing has been copied yet.",
        " game files verified.",
        "openPlayerbotsTarget", "playerbotsInput.requestFocus();",
        "openSettingsSetupAction", "Open setup reset",
        "Game-data tools", "Reload saved values",
        "Saved. Applies next time the server starts ",
        "Restore this backup", "Initialize database",
        "initDatabaseButton.setVisibility(View.GONE);",
        "SetupState.showInitDatabaseAction(snapshot)",
        "SetupState.showHomeSetupCard(snapshot)",
        "SetupState.showSettingsSetupRow(snapshot)",
        "background.setStroke(dp(1), DashboardTheme.SECONDARY);",
        "SafImport.pendingSource", "onRequestPermissionsResult",
        "Notification permission not granted", "startControlService",
        "CompanionSettings.backendChanged", "requireStoppedRuntime",
        "private String saveSettings(String authText",
        "private EditText playerbotsInput;",
        "Playerbots target (0 disables)",
        "settings.playerbotsBots",
        "final String auth = authPortInput.getText().toString();",
        "Settings saved (no changes)",
        "private int parseSetting(String name, String raw)",
        "void postUi(final Runnable action)",
        "diagnosticsSummary()", "settings=unavailable",
        "CompanionOperations.createAccount", "AccountAdmin.createdSummary",
        "AccountAdmin.parseAccountCount",
        "CompanionOperations.accountCount",
        "AccountGuide", "loadAccountGuidePreference",
        "invalidateAccountGuideAfterAccountChange",
        "ExtractionService.EXTRA_RUN_ID",
        "ExtractionAvailability.ACTION_CHOOSE_SOURCE",
        "ExtractionAvailability.ACTION_REPAIR",
        "onExtractionAction", "chooseGameDataRepair",
        "failedDelta", "updateAccountGuidance", "requestAccountCount",
        "retryAccountCount", "skipAccountGuide", "renderAccountGuide",
        "Create your first game account", "Create first account",
        "Check again", "Skip tips", "connectionCardView",
        "Create game account",
        "final String username = accountUsernameInput.getText().toString();",
        "createGameAccount(username, password, gameMaster)",
        "Make this a GM account", "accountGmCheck.setChecked(false);",
        "final boolean gameMaster = accountGmCheck.isChecked();",
        "Without this mark the account is a normal player, ",
        "accountPasswordInput.setText(\"\")",
        "TYPE_TEXT_VARIATION_PASSWORD",
        "Account username (1-16 letters/digits/underscore)",
        "Account password (1-16 printable ASCII, spaces allowed)",
        "Original client limit: 1-16 single-line printable",
        "refuseAccountInput(accountUsernameInput, ",
        "refuseAccountInput(accountPasswordInput, ",
        "input.setError(reason);",
        'runTask("Creating game account", ',
        "GameServerService.START", "GameServerService.STOP",
        "GameServerService.ATTACH", "GameServerService.EXTRA_AUTO_RECOVERY",
        "GameServerService.EXTRA_RECOVERY",
        "GameServerService.isActive", "attachRunningServer",
        "GameServerService.isRecoveryPending",
        "GameServerService.recoveryDataCheckRunning",
        "GameServerService.recoveryMessage",
        "GameServerService.lastFailure",
        "ACTION_RECOVER",
        "SetupState.evaluate", "SetupState.markOnboardingSkipped",
        "SetupState.repairCorruptState", "confirmRepairSetupState",
        "repairSetupState", "Reset setup preferences",
        "setupStateRepairButton", "SetupState.KIND_NEWER",
        "SetupState.KIND_CORRUPT", "SETUP_STATE_FOREIGN_FORMAT",
        "repairErrorText", "Saves a private copy of the unreadable",
        "GameServerService.setListener(this)",
        "onServerServiceResult", "Executors.newSingleThreadExecutor",
        "serverAction(true", "serverAction(false",
        "maybeAttachRunningService", "ServerLifecycle.manualStopRequested",
        "Close screen, keep server running", "finishAndRemoveTask",
        "DashboardTheme.BACKGROUND", "DashboardTheme.CARD",
        "DashboardState", "HelperRunner.metrics",
        "SystemClock.elapsedRealtime", "SensorManager",
        "TYPE_AMBIENT_TEMPERATURE", "ACTION_BATTERY_CHANGED",
        "onConfigurationChanged", "onSaveInstanceState",
        "setFitsSystemWindows", "applyResponsiveLayout",
        "AppIdentity.title()", "Legends of Azeroth", "Local realm",
        "Server uptime", "Start server", "Stop server safely",
        "Connection address", "Copy address", "Latest result",
        "Home", "Accounts", "Playerbots", "Settings",
        "Server configuration", "Game data", "Backups",
        "Diagnostics", "Advanced", "ACTION_RECHECK",
        "dashboardActionButton", "playerbotsLiveView",
        "playerbotsTargetView", "tickDashboard",
        "requestDashboardRefresh", "readTemperature",
        "copyConnectionAddress", "updateStaleView",
        "SourceValidation.requireSpace(pre, freeBytes, presentBytes)",
        "DashboardState.ageNote(true, ageSeconds,\n"
        "                    dashboardRefreshing)",
        "confirmStopServer", "serverActionPending", "Loopback only",
        "Measured", "On-phone DBC/maps/VMaps/MMaps extraction",
        "ExtractionAvailability", "applyExtractionAvailability",
        "ExtractionStatusStore", "ExtractionProgress", "startExtraction",
        "onExtractionProgress", "applyExtractionProgressView",
        "pauseExtraction", "confirmCancelExtraction", "ExtractionService.PAUSE",
        "chooseGameDataFolderForRoute", "Import existing server data",
        "Generate from MoP 5.4.8 folder", "ensurePrivateDatabaseForSetup",
        "extractionPauseButton", "extractionProgressView",
        "extractionCancelButton", "extractionProgressBar",
        "Pausing stops the current map or stage",
        "Cancel on-phone extraction and remove the ",
        "private source copy and partial extraction ",
        "existing initialized databases are not",
        "ExtractionThermal.tooHotToStart",
        "sourceCheckView", "sourceCheckRetryButton",
        "retryOriginalSourceCheck", "Game data check failed",
        "Check failed: ", "original_source_failure",
        "getPersistedUriPermissions",
        "isOriginalMpqImport", "SourceValidation.scanTree",
        "SourceValidation.preflight", "SafImport.copySelection",
        "GameDataInspection.TreeRootSearch",
        "GameDataInspection.findDataRoot(treeSource, rootDocId)",
        "SafImport.pendingRoot(layout.stateDir())",
        "treeRoot.rootHasData",
        "SafImport.copyRoots(\n                treeSource, treeRoot.docId",
        "SafImport.pruneSelection", "SourceValidation.verifyPrivateSource",
        "SourceValidation.selectionUnchanged", "sourceChanged(exc)",
        "SafImport.isSourceChanged", "COLUMN_LAST_MODIFIED",
        "SourceValidation.persist", "EXTRACTION_SOURCE_ROUTE_REQUIRED",
        "Folder layout checked: client target ",
        "CompanionOperations.stageVerifiedGameData",
        "ImportProgress", "ImportRunStore", "ImportRecovery", "ROUTE_DATA",
        "ROUTE_ORIGINAL", "STAGE_PREFLIGHT", "STAGE_COPY",
        "STAGE_MANIFEST", "STAGE_STAGE", "STAGE_CLEANUP",
        "STAGE_DATABASE", "STAGE_RECHECK", "STAGE_VERIFY",
        "STAGE_PERSIST", "importRun.close()", "dataStagesReady",
        "hasStagedGameDataMarker", "hasValidStagedMarker",
        "ExtractionService.setListener(this)",
        "ExtractionService.removeListener(this)", "ExtractionService.isRunning",
        "ExtractionService.currentAvailability",
        "ExtractionService.START", "ExtractionService.CANCEL",
        "onExtractionUpdate", "startService", "ExtractionService.class",
        "RefreshSession", "serverActionStartedMillis",
        "atElapsedRealtime", "connectionAddress = realmlist;",
        "current.atElapsedRealtime(nowElapsed)",
        "current.atElapsedRealtime(\n                SystemClock.elapsedRealtime())",
        "applyDashboardState(refreshed)",
        "lastRefreshDoneElapsed",
        "nowElapsed - done >= DASHBOARD_POLL_MILLIS",
        "DashboardState now = current.atElapsedRealtime(",
        "statusCheckedElapsedMillis",
        "valueView.setAlpha(reading.stale",
        "DashboardState.coverageFromReadiness",
        "resolveDataCoverage", "dataCoverageFingerprint",
        "invalidateDataCoverage",
        "onBackPressed", "handleBack", "NavigationBack",
        "registerOnBackInvokedCallback",
        "DashboardCache", "dashboardCache", "GameServerService.isActionPending",
        "ReadinessCache", "readinessCache", "readinessExecutor",
        "requestStatusRefresh", "startReadinessCheck", "readinessPending",
        "Readiness: checking", "Readiness: last result stale",
        "runtime_generation", "parsedGeneration",
        "Overall: Readiness unknown",
        "Overall: Verifying readiness", "Checking status...",
        r"Starting\u2026", r"Stopping\u2026",
    ]
    for token in activity_required:
        check(token in activity_text,
              f"ACTIVITY_WIRING_MISSING {token}")
    flat = re.sub(r"\s+", " ", activity_text)
    # Only a folder that passed the check gets to the copy dialog, and no
    # button goes on with an incomplete one.
    asked = [flat[flat.index(f"private String {name}("):] for name in (
        "prepareOriginalGameSource", "checkOriginalGameSource")]
    asked = [text[:text.index("return \"" + end)] for text, end in zip(
        asked, ("Folder layout checked", "Ready to copy"))]
    refusal = ("if (!SourceValidation.OK.equals(pre.code)) { "
               "throw sourceFailure(pre); }")
    check(flat.count("confirmOriginalGameSource(treeUri, ") == 1 and
          flat.count("showCheckedSource(treeUri, ") == 2 and
          all(text.count("showCheckedSource(treeUri, ") == 1 and
              text.index(passed) < text.index("showCheckedSource(")
              for text, passed in zip(asked, (
                  "requireSpace(pre, freeBytes, presentBytes); " + refusal,
                  "pre = checkOriginalPreflight("))) and
          "requireSpace(pre, freeBytes, presentBytes); " + refusal +
          " return pre;" in flat and
          '.setTitle("Prepare original game data?")' in flat and
          '.setPositiveButton("Copy and validate",' in flat and
          "Use it anyway" not in flat and "missingUpdates" not in flat,
          "INCOMPLETE_FOLDER_DIALOG")
    check(re.search(
        r'extractionButton = styledButton\("Extract game data on phone",\s*'
        r'true,', activity_text) is not None,
        "ACTIVITY_EXTRACTION_PRIMARY_ACTION")
    check(activity_text.count('"Select game-data folder"') == 1,
        "ACTIVITY_DUPLICATE_GAME_FOLDER_BUTTON")
    check("dashboardObservedWallMillis" not in activity_text and
          "statusCheckedMillis" not in activity_text,
          "ACTIVITY_WALL_CLOCK_STALENESS")
    refresh_index = activity_text.find(
        "private String refreshDashboard(boolean fullReadiness)")
    stamp_index = activity_text.find(
        "long observedElapsed = SystemClock.elapsedRealtime();",
        refresh_index)
    status_index = activity_text.find(
        "HelperRunner.Result status = HelperRunner.status",
        refresh_index)
    metrics_index = activity_text.find(
        "HelperRunner.Result metricsResult = HelperRunner.metrics",
        refresh_index)
    readiness_index = activity_text.find(
        "HelperRunner.readiness(backend, config)", metrics_index)
    check(0 <= refresh_index < stamp_index < status_index < metrics_index
          < readiness_index,
          "ACTIVITY_STATUS_FIRST_DEFERRED_READINESS")
    check("readinessExecutor.execute" in activity_text and
          "readinessCache.decide" in activity_text and
          "readinessCache.isCurrent" in activity_text and
          "readinessCache.abandon" in activity_text and
          "readinessCache.commit" in activity_text,
          "ACTIVITY_READINESS_CACHE_AND_EXECUTOR")
    result_index = activity_text.find("public void onServerServiceResult")
    result_end = activity_text.find("public void onExtractionUpdate",
                                    result_index)
    result_section = activity_text[result_index:result_end]
    check(result_index >= 0 and result_end > result_index and
          "requestStatusRefresh();" in result_section and
          "readinessCache.invalidate" not in result_section,
          "ACTIVITY_SERVICE_RESULT_READINESS_CHURN")
    check("force refresh does not bypass" in
          (REPO / "contrib/android/app/src/test/java/org/loa/companion/"
                  "core/CoreSelfTest.java").read_text(encoding="utf-8") or
          "does not bypass liveness eligibility" in
          (REPO / "contrib/android/app/src/test/java/org/loa/companion/"
                  "core/CoreSelfTest.java").read_text(encoding="utf-8"),
          "READINESS_FORCE_LIVENESS_TEST_MISSING")
    check("tickDashboard" in activity_text and
          "requestStatusRefresh();" in activity_text and
          "requestDashboardRefresh(false)" in activity_text,
          "ACTIVITY_LIGHTWEIGHT_ROUTINE_POLL")
    resume_index = activity_text.find("protected void onResume()")
    resume_end = activity_text.find("private void syncServiceActionState",
                                    resume_index)
    resume_text = activity_text[resume_index:resume_end]
    check(resume_index >= 0 and resume_end > resume_index and
          "if (resumedOnce) {" in resume_text and
          "nowElapsed - done >= DASHBOARD_POLL_MILLIS" in resume_text and
          "requestStatusRefresh();" in resume_text and
          "requestDashboardRefresh();" not in resume_text,
          "ACTIVITY_RESUME_FULL_READINESS_CHURN")
    local_index = activity_text.find(
        "final String backupsText = backupsFinal;", refresh_index)
    local_scan_index = activity_text.find(
        "localFinal = localStateSummary(layout);", refresh_index)
    full_scan_index = activity_text.rfind(
        "if (fullReadiness) {", refresh_index, local_scan_index)
    check(full_scan_index >= 0 and full_scan_index < local_scan_index and
          "if (fullReadiness) {\n"
          "            try {\n"
          "                localFinal = localStateSummary(layout);"
          in activity_text,
          "ACTIVITY_ROUTINE_POLL_SKIPS_BACKUP_SCAN")
    post_index = activity_text.find("postUi(() -> {", local_index)
    superseded_index = activity_text.find(
        "if (!refreshSession.isCurrent(refreshToken))", post_index)
    base_index = activity_text.find("statusBaseText = statusFinal;",
                                    post_index)
    check(0 <= local_index < post_index < superseded_index < base_index,
          "ACTIVITY_SUPERSEDED_REFRESH_UI_GUARD")
    check("gameDataVerified" not in activity_text,
          "ACTIVITY_EPHEMERAL_DATA_VERIFY_FLAG")
    check("not started" not in activity_text and
          "ap Extract game" not in activity_text,
          "ACTIVITY_START_PROMPT_OUTLIVES_THE_START")
    check(not [path.name for path in APP_MAIN.rglob("*.java")
               if "getFileStore(" in path.read_text(encoding="utf-8")],
          "ANDROID_REFUSES_GET_FILE_STORE")
    check("ProcessBuilder" not in activity_text and
          "Runtime.getRuntime" not in activity_text,
          "ACTIVITY_DIRECT_PROCESS")
    check("ExtractionEngine" not in activity_text and
          "ExtractionProcessExecutor" not in activity_text,
          "ACTIVITY_OWNS_EXTRACTION_EXECUTION")
    operations_text = (CORE_MAIN / "CompanionOperations.java").read_text(
        encoding="utf-8")
    next_write = operations_text.find("manifest.write(next)")
    stage_call = operations_text.find(
        "stageGameData(dataHelper, layout,", next_write)
    verify_call = operations_text.find(
        "verifyGameDataDirectory(", stage_call)
    final_check = operations_text.find("checkCancelled(finalCheck)",
                                       verify_call)
    post_final_cancel = operations_text.find(
        "checkCancelled(cancellation)", final_check)
    live_branch = operations_text.find("if (alreadyLive) {", post_final_cancel)
    final_write = operations_text.find("manifest.write(finalManifest)")
    publish_call = operations_text.find('"publish", next')
    check(0 <= next_write < stage_call < verify_call < final_check
          < post_final_cancel < live_branch < final_write < publish_call,
          "OPERATIONS_GAME_MANIFEST_PUBLISH_ORDER")
    check(operations_text.count("manifest.write(") == 2 and
          "gameManifestPending()" not in operations_text[next_write:publish_call],
          "OPERATIONS_PUBLISHES_ONLY_THROUGH_HELPER")
    extraction_service_text = (
        APP_MAIN / "ExtractionService.java").read_text(encoding="utf-8")
    finalization_text = (
        CORE_MAIN / "ExtractionFinalization.java").read_text(encoding="utf-8")
    availability_text = (
        CORE_MAIN / "ExtractionAvailability.java").read_text(encoding="utf-8")
    hints_text = (
        CORE_MAIN / "FailureHints.java").read_text(encoding="utf-8")
    check(operations_text.count('"--anchor"') >= 1 and
          "requireStagingPreflight" in operations_text and
          "COMPANION_DATA_PREFLIGHT_OK" in operations_text and
          "verifyGameDataDirectory" in operations_text,
          "OPERATIONS_ANCHOR_PREFLIGHT_MISSING")
    check(extraction_service_text.count("requireStagingPreflight") >= 1 and
          activity_text.count("requireStagingPreflight") >= 2 and
          "ExtractionFinalization.write" in extraction_service_text and
          "ExtractionFinalization.openRetained" in extraction_service_text and
          "ExtractionFinalization.clear" in extraction_service_text and
          "ExtractionEngine.producerIdentity(config)" in
          extraction_service_text and
          "FINALIZATION_RETAINED" in extraction_service_text and
          "requireUnchangedSource" in extraction_service_text,
          "FINALIZATION_ONLY_RESUME_MISSING")
    retained_text = finalization_text[
        finalization_text.index("public static Retained openRetained("):
        finalization_text.index("return new Retained(stored, manifest);")]
    retained_steps = [retained_text.find(step) for step in (
        "stored = read(work)", "ExtractionEngine.producerIdentity(config)",
        "ExtractionEngine.requireUnchangedSource(",
        "loadManifest(work, stored)",
        "CompanionOperations.retainedOutputIntact(")]
    check(retained_steps[0] >= 0 and
          retained_steps == sorted(set(retained_steps)),
          "FINALIZATION_RETAINED_CHECK_ORDER")
    check(0 <= extraction_service_text.find(
              "ExtractionFinalization.openRetained(") <
          extraction_service_text.find("engine.runLeased(resume, lease)"),
          "FINALIZATION_RETAINED_BEFORE_ENGINE")
    committed_text = extraction_service_text[
        extraction_service_text.index("String summary = extractGameData("):]
    committed_text = committed_text[
        :committed_text.index("ExtractionRunStore.completeCommitted(")]
    check("EXTRACTION_CANCELLED" not in committed_text and
          "isStopRequested" not in committed_text,
          "COMMITTED_PUBLICATION_REPORTED_CANCELLED")
    check("loa-extraction-finalization/v2" in finalization_text and
          "producer_sha256" in finalization_text and
          "finalization-summary.json" in finalization_text and
          "finalization-manifest.json" in finalization_text and
          "FINALIZATION_CHECKPOINT_INVALID" in finalization_text and
          "FileModes.requireNotSymlink" in finalization_text,
          "FINALIZATION_CHECKPOINT_STRICT_MISSING")
    check("Retry final staging" in availability_text and
          "isRetainedFailure" in availability_text and
          "Retry final staging" in hints_text and
          "FINALIZATION_RETAINED" in hints_text and
          "retained" in hints_text,
          "FINALIZATION_RETRY_UX_MISSING")
    check(not re.search(r"Files\.deleteIfExists\(\s*finalManifest\s*\)",
                        operations_text),
          "FINAL_MANIFEST_PRE_DELETE")
    check("parseField(" not in activity_text,
          "ACTIVITY_SETTINGS_UI_THREAD_READ")
    for token in ("metricsByCard.put(card, new MetricViews(value, unit, detail, label))",
                  "metricsByCard.get(cardView).label",
                  "private final java.util.Map<LinearLayout, MetricViews> metricsByCard"):
        check(token in activity_text,
              f"ACTIVITY_METRIC_TAG_MAP_MISSING {token}")
    check(not re.search(r"\.(?:setTag|getTag)\(\s*[0-9]", activity_text),
          "ACTIVITY_NUMERIC_VIEW_TAG_KEY")
    check(activity_text.count("runOnUiThread(") == 2,
          "ACTIVITY_UI_POST_GUARD_COVERAGE")
    check(activity_text.index("if (changed) {\n"
                               "            requireStoppedRuntime();") <
          activity_text.index("saved.save(layout.settingsFile())"),
          "ACTIVITY_SETTINGS_STOPPED_GATE_ORDER")
    for token in ("PortSync.apply", "PortSync.hasPending",
                  "PortSync.recover",
                  "CompanionOperations.realmUpdater("):
        check(token in activity_text,
              f"ACTIVITY_PORT_SYNC_MISSING {token}")
    check("void postUi(final Runnable action) {\n"
          "        runOnUiThread(() -> {\n"
          "            if (!destroyed) {\n"
          "                action.run();" in activity_text,
          "ACTIVITY_POSTUI_THREAD_UNSAFE")
    # Workers call these four, so views change only inside postUi.
    for name in ("showUi(String text)",
                 "showProblemAt(Button control, String text)",
                 "showStatus(ActionNote note, View home)",
                 "logResult(String text)"):
        start = activity_text.index(" void " + name)
        body = activity_text[start:activity_text.index("\n    }\n", start)]
        check("postUi(() -> " in body and not re.search(
            r"setText|noteAction|answer\(|statusSlot",
            body[:body.index("postUi(")]),
              f"ACTIVITY_SHOWUI_THREAD_UNSAFE {name}")
    check("CompanionService" in activity_text,
          "ACTIVITY_SERVICE_START_MISSING")
    check("PAIRING_CODE" not in activity_text and
          "pairing.code" in activity_text,
          "ACTIVITY_PAIRING_DISPLAY")

    service_text = (APP_MAIN / "CompanionService.java").read_text(
        encoding="utf-8")
    service_required = [
        "startForeground(", "ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC",
        "ACTION_STOP", "ControlHelper.serveArgv", "BackendConfig.create",
        "PowerState.write", "destroy()", "STOP_FOREGROUND_REMOVE",
        "START_STICKY", "START_NOT_STICKY", "RuntimeAssets.extract",
        "new AndroidAssetSource(getAssets())",
        "PendingIntent.getService", "addAction(",
        "Notification.Action.Builder", '"Stop control service"',
    ]
    for token in service_required:
        check(token in service_text,
              f"SERVICE_WIRING_MISSING {token}")
    check("stopDefault" not in service_text and
          "CompanionOperations" not in service_text and
          "libcompanion_backend.so" in service_text,
          "SERVICE_STOP_SCOPE_INVALID")
    check("libcompanion_control.so" in service_text,
          "SERVICE_CONTROL_HELPER_MISSING")
    check("stopForeground" in service_text and
          "stopSelf" in service_text and
          "startForegroundService" not in service_text,
          "SERVICE_LIFECYCLE_INVALID")
    game_text = (APP_MAIN / "GameServerService.java").read_text(
        encoding="utf-8")
    game_required = [
        "startForeground(", "ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE",
        "START", "STOP", "HelperRunner.start", "HelperRunner.prepare",
        "HelperRunner.stopDefault",
        "BackendConfig.create", "CompanionOperations.rebaseClient",
        "PowerState.writeActivity", "RuntimeAssets.extract",
        "new AndroidAssetSource(getAssets())",
        "PendingIntent.getService", "addAction(",
        "Notification.Action.Builder", '"Stop safely"',
        "setOnlyAlertOnce(true)", "START_NOT_STICKY",
        "stopForeground(STOP_FOREGROUND_REMOVE)", "stopSelf(startId)",
        "ServerLifecycle.clearManualStop",
        "ServerLifecycle.markManualStop",
        "GAME_DATA_NOT_READY", "hasStagedGameDataMarker",
        "hasValidStagedMarker", "CompanionOperations.recoverPublication",
        "ServerLifecycle.MAX_RECOVERY_ATTEMPTS",
        "ServerLifecycle.recoveryDelayMillis", "onServerServiceResult",
        "Executors.newSingleThreadExecutor", "PortSync.recover",
        "CompanionOperations.realmUpdater(", "BackendActionGate",
        "actionGate.requestStop()", "actionGate.stopped(",
        "actionGate.stopFailed(", "actionGate.runtimeFailed(",
        "latestStartId", "EXTRACTION_RUNNING", "ExtractionService.isRunning",
        "CompanionOperations.hasRunningExtraction",
        "AndroidWakeLock.create", "wakeLease.renew()", "wakeLease.release()",
        "PlayerbotConfig.sync",
        "identity_verified", "recovery_safe", "failure_class",
        "statusJson", "isActionPending",
        "pendingActionLabel", "clearPendingAction",
        "actionStillValid", "beginRecovery", "runtime_generation",
        "RECOVERY_NOT_SAFE", "RECOVERY_GENERATION_CHANGED",
        "RECOVERY_STOP_FAILED", "RECOVERY_STOP_UNCONFIRMED",
        "RECOVERY_BLOCKED_MANUAL_STOP", "ATTACH", "EXTRA_AUTO_RECOVERY",
        "EXTRA_RECOVERY", "isActive()", "executeAttach", "serviceActive",
        "attaching", "publishRecoveryPhase", "setRecoveryPhase",
        "pendingRecovery", "pendingRecoveryDataCheck",
        "recoveryDataCheckRunning", "FailureRecord",
        "lastServiceFailure", "FailureHints.userMessage",
        "FailureHints.RECOVERY_CHECKING_MESSAGE",
        "FailureHints.RECOVERY_RESTARTING_MESSAGE",
        "FailureHints.recoveryMessage",
        "FailureHints.startRetryNotice", "prepared.safeStage()",
        "executeStart(startId, operation, recovery, autoRecovery,",
        "boolean autoRecovery, boolean unexpectedStop",
        "if (unexpectedStop) {",
        "boolean allowPending = !recovery && !autoRecovery",
        "STOP_UNVERIFIED", "RUNTIME_STOP_PENDING",
        "if (actionToken == 0L) {",
    ]
    for token in game_required:
        check(token in game_text,
              f"GAME_SERVICE_WIRING_MISSING {token}")
    start_index = game_text.find("private String startServer(")
    start_end = game_text.find("private String stopServer(", start_index)
    check(start_index >= 0 and start_end > start_index,
          "GAME_SERVICE_START_PATH_MISSING")
    start_text = game_text[start_index:start_end]
    recovery_index = start_text.find("if (recovery) {")
    prepare_index = start_text.find("HelperRunner.prepare(")
    port_index = start_text.find("PortSync.recover(")
    rebase_index = start_text.find("CompanionOperations.rebaseClient(")
    start_call_index = start_text.find("HelperRunner.start(")
    check(0 <= recovery_index < prepare_index < port_index <
          rebase_index < start_call_index,
          "GAME_SERVICE_RECOVERY_PREPARE_ORDER_INVALID")
    check(start_text.find("PlayerbotConfig.sync(") > prepare_index,
          "GAME_SERVICE_SYNC_BEFORE_PREPARE")
    settings_index = start_text.find(
        "CompanionSettings settings = loadSettings(layout);")
    sync_index = start_text.find("PlayerbotConfig.sync(")
    backend_start_index = start_text.find("HelperRunner.start(", sync_index)
    check(0 <= settings_index < sync_index < backend_start_index,
          "GAME_SERVICE_PLAYERBOTS_FRESH_SETTINGS_ORDER")
    check("COMPANION_PREPARE_RUNNING" in start_text,
          "GAME_SERVICE_PREPARE_RUNNING_MARKER_MISSING")
    port_text = (CORE_MAIN / "PortSync.java").read_text(encoding="utf-8")
    check(port_text.count(
              "!Files.notExists(layout.socketPath(), "
              "LinkOption.NOFOLLOW_LINKS)") == 2,
          "PORT_SYNC_SOCKET_CHECK_NOT_FAIL_CLOSED")
    operations_text = (CORE_MAIN / "CompanionOperations.java").read_text(
        encoding="utf-8")
    check("!Files.notExists(layout.socketPath(), "
          "LinkOption.NOFOLLOW_LINKS)" in operations_text,
          "REBASE_SOCKET_CHECK_NOT_FAIL_CLOSED")
    hints_text = (CORE_MAIN / "FailureHints.java").read_text(
        encoding="utf-8")
    for token in ("SOCKET_ACCESS_DENIED", "SOCKET_STATE_AMBIGUOUS",
                  "SOCKET_CHANGED", "SOCKET_TYPE_UNSAFE",
                  "SOCKET_OWNER_UNSAFE", "SOCKET_PARENT_UNSAFE",
                  "SOCKET_CLEANUP_FAILED", "RECOVERY_BUSY",
                  "RUNTIME_STARTING"):
        check(token in hints_text,
              f"FAILURE_HINT_WIRING_MISSING {token}")
    for token in ("RECOVERY_CHECKING_MESSAGE", "RECOVERY_RESTARTING_MESSAGE",
                  "RECOVERY_TAP_MESSAGE", "RECOVERY_INTERRUPTED_MESSAGE",
                  "recoveryMessage", "userMessage", "historicalMessage",
                  "The server stopped unexpectedly. Checking your data and",
                  "The server stopped unexpectedly. Restarting the server",
                  "Tap Recover server to restart it."):
        check(token in hints_text,
              f"RECOVERY_MESSAGE_WIRING_MISSING {token}")
    check('"SUPERVISOR_IDENTITY_DEAD", "SUPERVISOR_IDENTITY_MISMATCH",\n'
          '                "SUPERVISOR_IDENTITY_ZOMBIE"}) {\n'
          '            EXACT.put(code, RECOVERY_TAP_MESSAGE);' in hints_text,
          "LOST_SERVER_HINT_NOT_RECOVERY_TAP")
    check('"Last issue: " + state.lastError' not in activity_text and
          "FailureHints.userMessage(state.lastError)" in activity_text and
          "FailureHints.historicalMessage(state.lastError)" in activity_text and
          "state.recoveryMessage" in activity_text,
          "ACTIVITY_LAST_ERROR_NOT_CONSISTENT")
    check("FailureHints.RECOVERY_CHECKING_MESSAGE" in activity_text and
          "GameServerService.EXTRA_RECOVERY" in activity_text,
          "ACTIVITY_RECOVERY_MESSAGE_NOT_SHARED")
    check("ACTION_RECOVER.equals(now.actionKind)" in activity_text and
          "serverAction(true, false, !ServerLifecycle\n"
          "                    .isPendingPersistedState(now.persistedState));"
          in activity_text,
          "ACTIVITY_MANUAL_RECOVERY_NOT_MARKED")
    check("serverActionRecovery && !GameServerService.isActionPending()"
          in activity_text,
          "ACTIVITY_RECOVERY_NOT_CLEARED_DURING_OTHER_ACTION")
    check('"Stop the server cleanly before backup or restore."' not in
          hints_text,
          "RUNTIME_NOT_STOPPED_HINT_STILL_BACKUP")
    check('EXACT.put("RUNTIME_NOT_STOPPED",\n'
          '                "The local server is still running' in hints_text,
          "RUNTIME_NOT_STOPPED_HINT_NOT_ACTIONABLE")
    recovery_text = game_text[game_text.find(
        "private void handleRecoveryFailure"):
        game_text.find("private void finishService")]
    check("isDeterministicFailure" in game_text and
          "Automatic recovery stopped" in recovery_text and
          "mainHandler.post(() -> finishService(startId));" in recovery_text,
          "GAME_SERVICE_RECOVERY_CLASSIFICATION_EXHAUSTION")
    check("String code = failureCode(message);" in recovery_text and
          "FailureHints.RECOVERY_RESTARTING_MESSAGE" in recovery_text and
          "setRecoveryPhase(false);" in recovery_text and
          "updateNotification(phaseMessage);" in recovery_text and
          "notifyUi(human + suffix);" in recovery_text,
          "GAME_SERVICE_RECOVERY_MESSAGE_POLICY")
    catch_text = game_text[game_text.find("private void executeStart("):
                           game_text.find("private void executeAttach(")]
    check('"Start failed", exc, firstFailure);' in catch_text and
          "unexpectedStop, retryPossible());" in catch_text and
          "startSucceeded();" in catch_text,
          "GAME_SERVICE_RETRY_MASKS_FIRST_FAILURE")
    check("deterministic || !retryPossible ||" in recovery_text and
          "firstFailure.followedBy(latest)" in recovery_text and
          "ServerLifecycle.automaticRetryPossible(state())" in game_text,
          "GAME_SERVICE_POINTLESS_RETRY_SCHEDULED")
    check("cause.followedBy(known).withOpen(true)" in game_text and
          "last.withOpen(false)" in game_text and
          game_text.count("firstFailure = FailureRecord.empty();") >= 2,
          "GAME_SERVICE_FAILURE_CHAIN_NOT_KEPT")
    check("startFailureNotice = loadStartFailureNotice(layout);" in
          activity_text and "record.isOpen()" in activity_text and
          "FailureHints.failureReport(record)" in activity_text and
          'showFailure ? startFailureNotice + "\\n" + idleNote' in
          activity_text and
          "\n                state.actionNote;\n" in activity_text,
          "ACTIVITY_START_FAILURE_NOT_KEPT_AT_CONTROL")
    shown_text = activity_text[
        activity_text.find("boolean databaseFirst = "):
        activity_text.index("connectionAddressView.setText(connectionAddress);")]
    check("!recoveryRunning() &&\n                "
          "SetupState.needsWorldPackage(setupSnapshot);" in shown_text and
          'databaseFirst ? "" : state.recoveryMessage;' in shown_text and
          "if (!databaseFirst && errorNotice.isEmpty()" in shown_text and
          'idleNote = databaseFirst ? "The server can start' in shown_text,
          "ACTIVITY_RECOVER_ADVICE_WITHOUT_DATABASE")
    check("if (pending && !state.loadingNote.isEmpty()) {" in shown_text and
          'pendingNote + "\\n" + state.loadingNote;' in shown_text and
          'service.optString("loading", "");' in activity_text,
          "ACTIVITY_LOADING_STEP_HIDDEN")
    check(game_text.index("WorldContent.startBlocker(layout)") <
          game_text.index("HelperRunner.prepare("),
          "GAME_SERVICE_WORLD_CONTENT_GATE_ORDER")
    package_text = activity_text[
        activity_text.index("private String importWorldDatabase("):
        activity_text.index("private String createGameAccount(")]
    check(package_text.index("requireEndedRuntime(layout);") <
          package_text.index("WorldSetup.fill(") <
          package_text.index(
              "GameServerService.closeStartFailure(layout.stateDir());"),
          "ACTIVITY_DATABASE_PACKAGE_ENDED_RUNTIME")
    ended_text = activity_text[
        activity_text.index("private void requireEndedRuntime("):
        activity_text.index("private void requireStoppedRuntime(")]
    check(ended_text.index("GameServerService.isActionPending()") <
          ended_text.index("ServerLifecycle.isConfirmedLost(") <
          ended_text.index("requireStoppedRuntime();") <
          ended_text.index("HelperRunner.prepare(") <
          ended_text.index("COMPANION_PREPARE_STOPPED"),
          "ACTIVITY_ENDED_RUNTIME_PROOF_ORDER")
    check(activity_text.count("requireEndedRuntime(") == 4,
          "ACTIVITY_ENDED_RUNTIME_SCOPE")
    check("this::openHomeSetupAction" in activity_text and
          activity_text.count(
              "runImportCardAction(databaseStep(") == 2 and
          "One step left: set up the server database" in activity_text and
          "One step left: add the server database" in activity_text,
          "ACTIVITY_WORLD_PACKAGE_STEP_MISSING")
    game_screen = activity_text[
        activity_text.index("private ScrollView buildGameDataScreen()"):
        activity_text.index("private ScrollView buildBackupsScreen()")]
    check(game_screen.index("gameImportCard = new ImportCard(true)") <
          game_screen.index("Choose how to prepare game data") and
          game_screen.count("importStartButtons.add(") == 3,
          "ACTIVITY_IMPORT_CARD_NOT_FIRST")
    launch_text = activity_text[
        activity_text.index("private void launchImport("):
        activity_text.index("private void startResumeImport()")]
    check(launch_text.index("beginImportCard();") <
          launch_text.index("runImport(") and "showUi(" not in launch_text and
          launch_text.count("withImportCard(") == 2 and
          activity_text.count("withImportCard(() ->") == 4 and
          activity_text.count("        beginImportCard();") == 3,
          "ACTIVITY_IMPORT_CARD_NOT_IMMEDIATE")
    check('dataView.setText("Importing' not in activity_text and
          '"backups" : "game");' in activity_text and
          "transfer ? backupsScreen : gameDataScreen;" in activity_text and
          "            screen.smoothScrollTo(0, 0);" in activity_text and
          activity_text.index("transferImportCard = new ImportCard(true)") <
          activity_text.index('textView("Move from another device"') and
          "homeImportCard = new ImportCard(false)" in activity_text,
          "ACTIVITY_IMPORT_CARD_VISIBILITY")
    check("ResultView" not in activity_text and "Toast" not in activity_text,
          "ACTIVITY_RESULT_ONLY_AT_PAGE_END")
    click_text = activity_text[
        activity_text.index("    Button styledButton("):
        activity_text.index("private void addActionButton(")]
    check(click_text.index("slot.busy()") <
          click_text.index("lastControl = button;") <
          click_text.index("action.run();"),
          "ACTIVITY_DOUBLE_TAP_NOT_IGNORED")
    # Tabs, gear and strip aside, every button goes through that listener;
    # it is what keeps a second tap from creating a second account.
    check(activity_text.count(".setOnClickListener(") == 4,
          "ACTIVITY_BUTTON_BYPASSES_SHARED_FEEDBACK")
    below_text = activity_text[
        activity_text.index("private TextView insertBelow("):
        activity_text.index("private void noteAction(")]
    check("ACCESSIBILITY_LIVE_REGION_POLITE" in below_text,
          "ACTIVITY_ACTION_NOTE_NOT_READ_OUT")
    task_text = activity_text[
        activity_text.index("void runTask("):
        activity_text.index("private String safeMessage(")]
    check(task_text.index("final Button control = lastControl;") <
          task_text.index("taskNote(control, queued") <
          task_text.index("executor.execute(") <
          task_text.index("endTask(control, end)"),
          "ACTIVITY_ACTION_NOT_SHOWN_AT_CONTROL")
    # An answer during a task must neither unblock its button nor get lost.
    answer_text = activity_text[
        activity_text.index("private void answer("):
        activity_text.index("private void showStatus(")]
    check(answer_text.index("slot.held = note;") <
          answer_text.index("return;") <
          answer_text.index("taskNote(control, note") and
          "end : held" in task_text,
          "ACTIVITY_ANSWER_ENDS_RUNNING_TASK")
    check(activity_text.index("root.addView(buildStrip());") <
          activity_text.index("root.addView(contentHost);") and
          activity_text.count("contentHost.post(this::renderStrip);") == 3,
          "ACTIVITY_STRIP_NOT_ON_EVERY_SCREEN")
    # News from the services belongs to no tapped button.
    for name, end in (("onServerServiceResult(", "onExtractionUpdate("),
                      ("onExtractionUpdate(", "onExtractionProgress(")):
        body = activity_text[activity_text.index("public void " + name):
                             activity_text.index("public void " + end)]
        check("showUi(" not in body and "showStatus(" in body,
              f"ACTIVITY_SERVICE_NEWS_AT_WRONG_CONTROL {name}")
    meter_text = activity_text[
        activity_text.index("GameDataManifest.Listener importCheckMeter("):
        activity_text.index("private final class ImportSaveMonitor")]
    monitor_text = activity_text[
        activity_text.index("private final class ImportSaveMonitor"):
        activity_text.index("private void failIfImportCancelled()")]
    check(0 < meter_text.find("failIfImportCancelled();") <
          meter_text.rfind("importSession.check(") and
          activity_text.count("importCheckMeter(copied)") == 1,
          "ACTIVITY_IMPORT_CHECK_NOT_CANCELLABLE")
    # Cancel must be refused from the moment the new set starts to go live.
    save_text = activity_text[
        activity_text.index("private void stageVerifiedGameData("):
        activity_text.index("private String verifyStagedData()")]
    check(0 < save_text.find("new ImportSaveMonitor(), () -> {") <
          save_text.find("failIfImportCancelled();") <
          save_text.find(
              "importSession.check(ImportFeedback.Copy.switching());") and
          "failIfImportCancelled();" in monitor_text and
          "importCheckMeter(null)" in activity_text,
          "ACTIVITY_IMPORT_SAVE_NOT_CANCELLABLE")
    # The import belongs to the process, not to the screen that started it.
    def method(name, end):
        start = activity_text.index(name)
        return activity_text[start:activity_text.index(end, start)]
    # The server's own files: proven ended, an interrupted change finished,
    # then the locks are held by the helper while anything is written.
    hold_text = method("StoppedHold holdStopped(", "\n    }\n")
    check(hold_text.index("requireEndedRuntime(layout);") <
          hold_text.index("PortSync.recover(") <
          hold_text.index("StoppedHold.acquire("),
          "ACTIVITY_HOLD_STOPPED_ORDER")
    # Who can reach the server: one place changes it, only while the server is
    # held stopped, only after the question, and without starting anything.
    network_text = (APP_MAIN / "NetworkSettings.java").read_text(
        encoding="utf-8")
    flat_network = " ".join(network_text.split())
    check(flat_network.count("PortSync.moveTo(") == 1 and
          "try (StoppedHold hold = screen.holdStopped(layout)) {" in
          flat_network[:flat_network.index("PortSync.moveTo(")][-520:],
          "NETWORK_CHANGE_WITHOUT_HOLD")
    check(0 < flat_network.index("LocalNetwork.refusal(addresses.call(),") <
          flat_network.index("PortSync.moveTo("),
          "NETWORK_ADDRESS_NOT_CHECKED_AGAIN")
    check(flat_network.count("apply(") == 3 and
          "apply(local, CompanionSettings.MODE_LOCAL, "
          "LocalNetwork.THIS_DEVICE)" in flat_network and
          '.setPositiveButton("Offer in this network", (dialog, which) -> '
          "apply(control, mode, to))" in flat_network,
          "NETWORK_OFFERED_WITHOUT_QUESTION")
    check(not re.search(r"startForegroundService|startService|"
                        r"HelperRunner\.start|serverAction", network_text),
          "NETWORK_SETTINGS_START_SOMETHING")
    # The database page only tells. It reads no login, changes and starts
    # nothing, and offers nothing to copy or to type.
    database_text = (APP_MAIN / "DatabasePage.java").read_text(
        encoding="utf-8") + (CORE_MAIN / "DatabaseAccess.java").read_text(
        encoding="utf-8")
    check(not re.search(r"db-credentials|DB_PASSWORD|DB_USER|copyText|"
                        r"Clipboard|EditText|Files\.write|startForeground"
                        r"Service|serverAction|holdStopped|3306",
                        database_text), "DATABASE_PAGE_DOES_MORE_THAN_TELL")
    lan_text = (CORE_MAIN / "LocalNetwork.java").read_text(encoding="utf-8")
    native_text = (REPO / "contrib/android/companion/companion_lan.hpp"
                   ).read_text(encoding="utf-8")
    names = [re.findall(r'"([a-z-]+)"', text[text.index(start):].split(
        "};", 1)[0]) for text, start in (
            (lan_text, "NAMES = {"), (native_text, "kKnown[] = {"))]
    check(len(names[0]) == 11 and names[0] == names[1],
          f"NETWORK_INTERFACE_RULES_DIFFER {names}")
    # A host has no such interfaces to try this with; the helper's own check
    # of the same is tried in companion_runtime_check.py.
    check("item.isUp() && !item.isLoopback() && !item.isPointToPoint() && "
          "!stem(item.getName()).isEmpty();" in " ".join(lan_text.split()),
          "NETWORK_INTERFACE_STATE_IGNORED")
    check("0.0.0.0" not in network_text + lan_text and
          'networkMode = MODE_LOCAL;' in (
              CORE_MAIN / "CompanionSettings.java").read_text(
                  encoding="utf-8"), "NETWORK_NOT_LOCAL_BY_DEFAULT")
    editor_text = (APP_MAIN / "ConfigEditor.java").read_text(encoding="utf-8")
    for name in ("ConfigFiles.save(", "ConfigFiles.restore("):
        check(editor_text.count(name) == 1 and
              "try (StoppedHold hold = screen.holdStopped(layout)) {" in
              editor_text[:editor_text.index(name)][-160:],
              f"CONFIG_EDITOR_WRITES_WITHOUT_HOLD {name}")
    check("startForegroundService" not in editor_text and
          "GameServerService.START" not in editor_text and
          "Log." not in editor_text, "CONFIG_EDITOR_STARTS_OR_LOGS")
    # A server that Android ended together with the app: the mark is set before
    # the start, removed when the end was seen, and the loss is shown once.
    start_text = game_text[game_text.index("private void executeStart("):]
    check(start_text.index("AppEnd.serverStarts(") <
          start_text.index("startServer(startId"), "SERVER_MARK_AFTER_START")
    finish_text = game_text[game_text.index("private void finishService("):]
    finish_text = finish_text[:finish_text.index("\n    }\n")]
    check("AppEnd.serverEnded(layout());" in finish_text and
          game_text.count("AppEnd.serverStarts(") == 2 and
          game_text.count("AppEnd.serverEnded(") == 1, "SERVER_MARK_STAYS")
    body = method("private String noteServerLoss(", "\n    }\n")
    check(body.index("!GameServerService.isActive()") <
          body.index("!GameServerService.isActionPending()") <
          body.index("if (confirmedLost &&") <
          body.index("!ServerLifecycle.manualStopRequested(layout)") <
          body.index("GameServerService.rememberLoss(") <
          body.index("AppEnd.serverEnded(layout);"), "SERVER_LOSS_RULES")
    check(activity_text.index("= noteServerLoss(layout, status") <
          activity_text.index(
              "startFailureNotice = loadStartFailureNotice(layout);") and
          "problemView.setText(problemText);" in activity_text and
          activity_text.count("AppEnd.report(") == 2, "SERVER_LOSS_HIDDEN")
    # A status without a supervisor says only that it is gone. What the server
    # recorded before it ended is kept as the first cause and shown.
    monitor_text = game_text[game_text.index("private void monitor("):]
    monitor_text = monitor_text[:monitor_text.index("\n    }\n")]
    check(monitor_text.index("firstFailure = recorded;") <
          monitor_text.index("rememberFailure(recorded.withOpen(true));") <
          monitor_text.index("handleRecoveryFailure(") and
          activity_text.count("GameServerService.recordedFailure(root)") == 2 and
          "newestFailure(layout), recorded," in body, "RECORDED_FAILURE_LOST")
    check(activity_text.count('optString("last_error"') == 1 and
          activity_text.count("shownError(root)") == 3, "GENERIC_ERROR_SHOWN")
    # A backup from another device replaces the live data only on a stopped
    # server, after a question, and its session always ends with a card.
    for name in ("chooseTransferBackup()", "startTransfer(final Uri file)",
                 "confirmTransferInstall()", "startTransferInstall()"):
        body = method("private void " + name, "\n    }\n")
        check(body.index("= transferBlocker();") <
              body.index("showProblem(blocker);") < body.index("return;"),
              f"TRANSFER_START_UNCHECKED {name}")
    body = method("private String transferBlocker()", "\n    }\n")
    check("extractionBusy()" in body and
          "!setupSnapshot.dbValid" in body and
          "return databaseImportBlocker();" in body, "TRANSFER_BLOCKER")
    # Copying game data out: finished data only, never beside other work, and
    # the picker's answer is checked again.
    for name in ("chooseCopyFolder()", "startGameDataCopy(Uri folder)"):
        body = method("private void " + name, "\n    }\n")
        check(body.index("= gameDataCopyBlocker();") <
              body.index("showProblem(blocker);") < body.index("return;"),
              f"COPY_START_UNCHECKED {name}")
    body = method("private String gameDataCopyBlocker()", "\n    }\n")
    check("importBlocker()" in body and "!setupSnapshot.gameDataValid" in body,
          "COPY_BLOCKER")
    # An import: finished copies only, enough space before the first file, and
    # the same files as in the list before anything is published.
    order = [activity_text.find(step) for step in (
        "GameDataExport.requireFinished(treeSource, treeRoot.docId);",
        "importRoot = SafImport.prepareRoot(layout.gameImportDir(),",
        "ExtractionStorage.requireImport(usableFreeBytes(layout),",
        "copied = SafImport.copyRoots(", "GameDataExport.keepList(treeSource,",
        "GameDataExport.requireSame(layout.gameImportList(), manifest);",
        "stageVerifiedGameData(layout, importRoot, manifest);",
        "Files.deleteIfExists(layout.gameImportList());")]
    check(-1 not in order and order == sorted(order),
          f"IMPORT_COMPARISON_ORDER {order}")
    for name, work in (("startTransfer(final Uri file)",
                        "BackupTransfer.prepare("),
                       ("startTransferInstall()", "BackupTransfer.install(")):
        body = method("private void " + name, "\n    }\n")
        check(body.index("importSession.beginTransfer(") <
              body.index("runImport(() -> callTask(() -> withTransferCard(") <
              body.index("requireStoppedForBackup();") < body.index(work) <
              body.index("importSession.end("), f"TRANSFER_ORDER {name}")
    body = method("private void startTransferInstall()", "\n    }\n")
    check(body.index("importSession.end(ImportFeedback.transferDone(") <
          body.index("closeStartFailure("), "TRANSFER_DONE_REPORTED_AS_FAILED")
    body = method("private String withTransferCard(", "\n    }\n")
    check("catch (Exception exc)" in body and body.index("importSession.end(") <
          body.index("throw exc;"), "TRANSFER_SESSION_STAYS_OPEN")
    check(activity_text.count("startTransferInstall()") == 2 and
          "startTransferInstall())" in method(
              "private void confirmTransferInstall()", "\n    }\n") and
          activity_text.count("BackupTransfer.install(") == 1,
          "TRANSFER_WITHOUT_QUESTION")
    body = method("private String discardTransfer()", "\n    }\n")
    check(body.index('IOException("IMPORT_RUNNING")') <
          body.index("BackupTransfer.discard("), "TRANSFER_DISCARD_RUNNING")
    # A restored backup has the ports it was made with, and a restore the
    # system ended is finished or undone when the app opens.
    body = method("private String restoreBackup(", "\n    }\n")
    check(body.index("COMPANION_RESTORE_OK") <
          body.index("PortSync.adoptRestored("), "RESTORE_PORTS_KEPT")
    check(game_text.index("PortSync.recover(layout, settings") <
          game_text.find("PortSync.adoptRestored("),
          "SERVICE_RESTORED_PORTS")
    body = method("private void requestSetupStateRefresh()", "\n    }\n")
    check(body.index("synchronized (recoveryLock)") <
          body.index("recoverInterruptedRestore(layout);") <
          body.index("SetupState.evaluate(layout)") <
          body.index("importSession.reopenTransfer(transfer);"),
          "INTERRUPTED_RESTORE_NOT_RECOVERED")
    for name in ("private void launchImport(", "private void startResumeImport(",
                 "private void startOriginalSourceCopy("):
        body = method(name, "\n    }\n")
        check(body.index("importBlocker();") <
              body.index("refuseImport(blocker);") <
              body.index("beginImportCard();"),
              f"ACTIVITY_IMPORT_START_UNCHECKED {name}")
    blocker_text = method("private String importBlocker()", "\n    }\n")
    for token in ("extractionBusy()", "repairing",
                  "hasGameRepairJournal()"):
        check(token in blocker_text,
              f"ACTIVITY_IMPORT_BLOCKER_INCOMPLETE {token}")
    shared_text = method("private String databaseImportBlocker()",
                         "\n    }\n")
    for token in ("importBusy()", "isActionPending()",
                  "pendingTasks.get() > 0"):
        check(token in shared_text,
              f"ACTIVITY_IMPORT_BLOCKER_INCOMPLETE {token}")
    destroy_text = method("protected void onDestroy()", "\n    }\n")
    check("if (!importSession.kept()) {" in destroy_text and
          destroy_text.count("importSession.cancel();") == 1 and
          destroy_text.index("importSession.kept()") <
          destroy_text.index("importSession.cancel();") <
          destroy_text.index("importSession.unlisten(this);"),
          "ACTIVITY_CLOSE_ENDS_KEPT_IMPORT")
    # Publication recovery takes the helper's lock, which does not wait.
    refresh_text = method("private void requestSetupStateRefresh()",
                          "\n    }\n")
    run_text = method("private void runImport(", "\n    }\n")
    check(refresh_text.index("synchronized (recoveryLock)") <
          refresh_text.index("!importSession.running()") <
          refresh_text.index("recoverInterruptedPublication(layout)") and
          activity_text.count("recoverInterruptedPublication(layout)") == 1 and
          run_text.index("synchronized (recoveryLock)") <
          run_text.index("work.run();") and
          " startService(" in run_text and
          " startForegroundService(new" not in run_text,
          "ACTIVITY_RECOVERY_MEETS_IMPORT")
    run_task = method("void runTask(", "\n    }\n")
    check(run_task.index("importSession.running()") <
          run_task.index("return;") < run_task.index("runSideTask(label") and
          activity_text.count("runSideTask(") == 14,
          "ACTIVITY_TASK_MEETS_IMPORT")
    # The database package import runs in the same session and service.
    zip_text = method("requestCode == REQUEST_DB_ZIP",
                      "requestCode == REQUEST_EXPORT")
    start_text = method("private void startDatabaseImport(", "\n    }\n")
    confirm_text = method("private void confirmDatabasePackage()",
                          "\n    }\n")
    end_text = method("private String fillWorldDatabase(", "\n    }\n")
    check("startDatabaseImport(layout -> unpackDatabasePackage(" in
          zip_text and
          start_text.index("databaseImportBlocker();") <
          start_text.index("showProblem(blocker);") <
          start_text.index("return;") <
          start_text.index("importSession.beginDatabase(") <
          start_text.index("showImportStart();") <
          start_text.index("runImport(") <
          start_text.index("fillWorldDatabase(file, startOver)") and
          end_text.index("importWorldDatabase(layout, file, startOver)") <
          end_text.index("} finally {") < end_text.index("WorldSetup.end(") and
          confirm_text.index("databaseImportBlocker();") <
          confirm_text.index("new AlertDialog"),
          "ACTIVITY_DATABASE_IMPORT_START")
    check("databaseImportBlocker();" in blocker_text,
          "ACTIVITY_IMPORT_BLOCKER_INCOMPLETE database")
    # Only the confirmed restart may discard the unfinished import.
    card_text = method("private void runImportCardAction(", "\n    }\n")
    restart_text = method("private void confirmDatabaseRestart()",
                          "\n    }\n")
    check(card_text.index("case WORLD_BUNDLED:") <
          card_text.index("startDatabaseImport(bundledSql(), false);") <
          card_text.index("case WORLD_CONTINUE:") <
          card_text.index("startDatabaseImport(WorldSetup.UNPACKED, false);") <
          card_text.index("case WORLD_RESTART:") <
          card_text.index("confirmDatabaseRestart();") and
          activity_text.count(
              "startDatabaseImport(WorldSetup.UNPACKED, true)") == 1 and
          0 < restart_text.find('setPositiveButton("Start over"') <
          restart_text.find("startDatabaseImport(WorldSetup.UNPACKED, true)")
          and activity_text.count("startOver") == 6,
          "ACTIVITY_DATABASE_RESTART_UNCONFIRMED")
    # One way for the owner's package and for the content inside the app.
    setup_core = (CORE_MAIN / "WorldSetup.java").read_text(encoding="utf-8")
    fill_text = setup_core[setup_core.index("public static String fill("):
                           setup_core.index("public static void end(")]
    check(fill_text.index("hasCompletedDbInit(layout)") <
          fill_text.index("WorldContent.removeUnneededSql(layout);") <
          fill_text.index("file.get(layout)") <
          fill_text.index("Files.deleteIfExists(sql);") <
          fill_text.rindex("WorldContent.removeUnneededSql(layout);") <
          fill_text.index("throw exc;"),
          "WORLD_SETUP_FILE_LEFT")
    # Cancel ends with the unpacking; the running helper is never stopped.
    meter_text = setup_core[setup_core.index("class HelperMeter"):]
    unpack_text = method("private Path unpackDatabasePackage(", "\n    }\n")
    check("session.cancelled()" in setup_core[
              setup_core.index("Listener unpacking("):
              setup_core.index("public static String fill(")] and
          "WorldSetup.unpacking(importSession," in unpack_text and
          fill_text.index("file.get(layout)") <
          fill_text.index("session.cancelled()") <
          fill_text.index("ImportFeedback.Copy.startingDatabase()") <
          fill_text.index("CompanionOperations.importWorldDatabase(") <
          fill_text.index("new HelperMeter(") <
          fill_text.index('"COMPANION_DB_WORLD_IMPORT_OK"') and
          "public void check() {\n        }\n" in meter_text and
          "throw" not in meter_text and "cancel" not in meter_text,
          "WORLD_SETUP_CANCEL")
    # Both setup routes fill the server database by themselves, and only after
    # the game data is recorded as complete.
    card_run = method("private String withImportCard(", "\n    }\n")
    card_end = method("private boolean endImportCard(", "\n    }\n")
    check(card_run.index("databaseFollows = endImportCard(failure);") <
          card_run.index("if (!databaseFollows) {") <
          card_run.index("fillWorldDatabase(bundledSql(), false)") and
          card_end.index("ImportProgress.STATE_COMPLETED") <
          card_end.index("world.fits(snapshot)") <
          card_end.index("SetupState.needsWorldPackage(snapshot)") <
          card_end.index("importSession.continueWithDatabase(") <
          card_end.index("return true;") and
          card_end.count("return true;") == 1,
          "ACTIVITY_IMPORT_WITHOUT_SERVER_DATABASE")
    service_text = (APP_MAIN / "ExtractionService.java").read_text(
        encoding="utf-8")
    owned_text = service_text[
        service_text.index("private void runOwned("):
        service_text.index("private void fillServerDatabase(")]
    seed_text = service_text[
        service_text.index("private void fillServerDatabase("):
        service_text.index("private void databaseAlive(")]
    check(owned_text.index("completeCommitted(") <
          owned_text.index("if (cleanCompleted) {") <
          owned_text.index("cleanupExtraction(layout);") <
          owned_text.index("fillServerDatabase(layout);") and
          service_text.count("fillServerDatabase(layout);") == 1 and
          seed_text.index("world.fits(SetupState.evaluate(layout))") <
          seed_text.index("session.beginDatabase(") <
          seed_text.index("session.keep(true);") <
          seed_text.index("ExtractionThermal.tooHotToStart(") <
          seed_text.index("WorldSetup.fill(") <
          seed_text.index("} finally {") <
          seed_text.index("WorldSetup.end(") and
          "if (!terminalPublished &&\n                "
          "ExtractionStatusStore.validRunId(latestRunId)) {\n"
          "            Intent cancelIntent" in service_text,
          "EXTRACTION_WITHOUT_SERVER_DATABASE")
    seed_source = (CORE_MAIN / "BundledWorld.java").read_text(
        encoding="utf-8")
    check(seed_source.index("requireSpace(ExtractionStorage.usableSpace(") <
          seed_source.index("source.open(ARCHIVE_NAME)") <
          seed_source.index("listener, worldSha256)") and
          'private static final String ROOT = "world/";' in
          (APP_MAIN / "AndroidWorldSeed.java").read_text(encoding="utf-8"),
          "BUNDLED_WORLD_UNCHECKED")
    setup_text = method("private void applySetupState(", "\n    }\n")
    check(setup_text.count("!importSession.running() &&") == 3,
          "ACTIVITY_SETUP_FAULT_DURING_IMPORT")
    check("IMPORT_RUNNING" in game_text and
          "ImportSession.shared().running()" in game_text,
          "GAME_SERVICE_START_DURING_IMPORT")
    import_text = (APP_MAIN / "ImportService.java").read_text(encoding="utf-8")
    for token in ("ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC",
                  "return START_NOT_STICKY;", "wakeLease.renew()",
                  "wakeLease.release()", "session.keep(true);",
                  "session.keep(false);", "setOnlyAlertOnce(true)",
                  "STOP_FOREGROUND_DETACH", '"Cancel import"',
                  "getLongExtra(EXTRA_ID, -1L) == session.id()"):
        check(token in import_text, f"IMPORT_SERVICE_TOKEN_MISSING {token}")
    check("START_STICKY" not in import_text and
          "HelperRunner" not in import_text and
          "session.begin(" not in import_text and
          import_text.index("latestStartId = startId;") <
          import_text.index("CANCEL.equals(intent.getAction())") and
          import_text.index("startForeground(NOTIFICATION_ID") <
          import_text.index("session.keep(true);"),
          "IMPORT_SERVICE_LIFECYCLE")
    # A count that reaches its total marks the stage as done for a resume.
    check(activity_text.count("importFiles(files), -1") == 2,
          "ACTIVITY_IMPORT_LIVE_TOTAL_IN_DURABLE_RECORD")
    describe_index = game_text.find("static String describeFailure")
    describe_text = game_text[describe_index:]
    check(describe_index >= 0 and
          "FailureRecord.fromMessage(message," in describe_text and
          "record.hasFailure()" in describe_text and
          "record.code()" in describe_text and
          "record.detail()" in describe_text and
          "record.store(store)" in describe_text and
          "prefix + \": UNKNOWN\" + detail" in describe_text and
          "prefix + \": \" + code + detail" in describe_text and
          "lastServiceFailureDetail =" not in describe_text,
          "GAME_SERVICE_DIAGNOSTIC_STAGE_NOT_PRESERVED")
    check("clearPendingAction();\n        setPendingAction(stop ? " in
          game_text[game_text.find("public int onStartCommand"):
                    game_text.find("public void onDestroy")],
          "GAME_SERVICE_RECOVERY_STALE_ON_STOP")
    check("publishRecoveryPhase(true)" in game_text and
          "publishRecoveryPhase(false)" in game_text and
          "notifyUi(message);" in game_text[
              game_text.find("private void publishRecoveryPhase"):
              game_text.find("private void executeStart")] and
          "updateNotification(message);" in game_text[
              game_text.find("private void publishRecoveryPhase"):
              game_text.find("private void executeStart")] and
          "if (unexpectedStop) {" in game_text[
              game_text.find("private void handleRecoveryFailure"):
              game_text.find("private void finishService")],
          "GAME_SERVICE_RECOVERY_PHASE_NOT_PUBLISHED")
    record_text = (CORE_MAIN / "FailureRecord.java").read_text(
        encoding="utf-8")
    report_text = (CORE_MAIN / "AppEnd.java").read_text(encoding="utf-8")
    report_text = report_text[report_text.index("public static String report("):]
    copy_text = activity_text[
        activity_text.index("private String copyDiagnostics()"):
        activity_text.index("void runTask(")]
    check("Last error: " in activity_text and
          "AppEnd.report(newestFailure(layout), recorded," in copy_text and
          "last_service_failure=" in report_text and
          "last_service_failure_time_utc=" in report_text and
          "last_service_failure_history=" in report_text and
          "FailureRecord.load(" in activity_text and
          "GameServerService.lastFailure()" in activity_text and
          "lastServiceFailureDetail =" not in game_text and
          "FailureRecord" in game_text and
          "FailureHistory" not in game_text and
          "sensitive" not in record_text.lower() and
          "MAX_DETAIL_LENGTH" in record_text and
          "previous failure at " in record_text and
          "recorded_at_millis=" in record_text,
          "DIAGNOSTICS_RAW_FAILURE_MISSING")
    for service_name in ("GameServerService.java", "ExtractionService.java",
                         "CompanionService.java", "MainActivity.java"):
        service_source = (APP_MAIN / service_name).read_text(encoding="utf-8")
        check("getApplicationInfo().nativeLibraryDir" in service_source,
              f"NATIVE_LIBRARY_DIR_NOT_RESOLVED_FRESH {service_name}")
        check("static volatile String nativeLib" not in service_source and
              "static String nativeLibraryDir" not in service_source,
              f"NATIVE_LIBRARY_DIR_CACHED {service_name}")
    check("native_lib_dir" in
          (CORE_MAIN / "BackendConfig.java").read_text(encoding="utf-8") and
          "nativeLibraryDir" in game_text and
          "--native-lib-dir" in
          (CORE_MAIN / "CompanionOperations.java").read_text(encoding="utf-8") and
          "android:extractNativeLibs" in
          (REPO / "contrib/android/app/src/main/AndroidManifest.xml").read_text(encoding="utf-8"),
          "NATIVE_LIBRARY_DIR_CONFIG_WIRING")
    # A refused command carries the newest start ID. It must not end a service
    # that works; the service uses that ID once its own work has ended.
    refused = game_text[game_text.index("notifyUi(rejected);") - 400:
                        game_text.index("notifyUi(rejected);") + 60]
    finish = game_text[game_text.index("private void finishService("):]
    check("stopSelf" not in refused and "return answer();" in refused and
          finish.index("if (startId != activeStartId)") <
          finish.index("actionGate.stopped(token)") <
          finish.index("stopId = latestStartId;") <
          finish.index("stopSelf(stopId);"),
          "GAME_SERVICE_REJECTED_INTENT_STOPS_SERVICE")
    check("ServerLifecycle.clearManualStop(layout);\n"
          "            }\n"
          "            if (!actionStillValid(startId, actionToken))" in
          game_text,
          "GAME_SERVICE_MANUAL_STOP_CLEAR_UNSYNCHRONIZED")
    attach_index = game_text.find("private void executeAttach")
    attach_end = game_text.find("private void failStart", attach_index)
    check(attach_index >= 0 and attach_end > attach_index,
          "GAME_SERVICE_ATTACH_PATH_MISSING")
    attach_text = game_text[attach_index:attach_end]
    check("HelperRunner.start" not in attach_text and
          "stopDefault" not in attach_text and
          "startServer" not in attach_text and
          "statusJson" in attach_text and
          "ServerLifecycle.manualStopRequested" in attach_text,
          "GAME_SERVICE_ATTACH_RESTARTS_OR_SKIPS_STATUS")
    extraction_text = (APP_MAIN / "ExtractionService.java").read_text(
        encoding="utf-8")
    extraction_required = [
        "extends Service", "ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE",
        "START", "CANCEL", "START_NOT_STICKY", "startForeground(",
        "stopForeground(STOP_FOREGROUND_REMOVE)",
        "stopSelf(latestStartId)", "finishWorker", "pendingStartId",
        "ExtractionEngine", "ExtractionProcessExecutor",
        "libmapextractor.so", "libvmap4extractor.so",
        "libvmap4assembler.so", "libmmaps_generator.so",
        "android-companion-extraction",
        "CompanionOperations.stageVerifiedGameData",
        "ExtractionStorage.treeBytes", "ExtractionStorage.requireSpace",
        "ExtractionRunStore.start", "ExtractionRunStore.pause",
        "ExtractionRunStore.cancel", "ExtractionRunStore.finish",
        "ExtractionStatusStore.validRunId",
        "ExtractionAvailability.RUNNING", "ExtractionAvailability.FAILED",
        "ExtractionAvailability.COMPLETED",
        "GameServerService.queue",
        "BackupGuard.requireStopped", "SafImport.cleanup",
        "ExtractionEngine.cleanup", "setListener(",
        "Notification.Action.Builder", '"Cancel extraction"',
        "PendingIntent.getService", "addAction(",
        "onStartCommand", "onDestroy", "onBind",
        "setOnlyAlertOnce(true)", "latestStartId",
        "EXTRACTION_CANCELLED", "FOREGROUND_SERVICE_START_FAILED",
        "sourceReady", "requireStoppedRuntime", "markActivity",
        "ExtractionLock.acquire", "runLeased",
        "PAUSE", "stageProgress", "mapProgressStage", "reportPaused",
        "OfflineSetup.ensureDatabase", "preparePrivateDatabase",
        "STAGE_DATABASE", "cancelPausedExtraction", "terminalPublished",
        "ExtractionStop", "EXTRA_RUN_ID", "isCancelRequested",
        "isPauseRequested", "publishLock",
        "ExtractionProgress", "ExtractionProgress.write",
        "currentProgress", "freeBytes",
        "batteryTemperatureDeciC", "onExtractionProgress", "notifyProgress",
        "ExtractionEngine.requireUnchangedSource", "sourceFingerprint",
        "SourceValidation.verifyForExtraction",
        "ExtractionEngine.TARGET_BUILD, true",
        "AndroidWakeLock.create", "wakeLease.renew()", "wakeLease.release()",
        "onTimeout", "stop.pauseRequested()",
        "ExtractionThermal", "checkThermalPause", "thermal.reset()",
        "thermal.observe", "pauseDetail", "pauseThermal",
        "ExtractionThermal.tooHotToStart", "hotStartReason",
        "run.workers(),", "ExtractionAvailability.PAUSED",
        "recoverable pause",
        "completeCommitted", "signalControlPersistenceFailure",
        "SystemClock.elapsedRealtime", "consumeProgressDelta",
        "advanceDelta", "activityDelta", "reused",
        "ExtractionProgress.recheckMessage", "run.priorPercent",
        "mmapProgress",
    ]
    for token in extraction_required:
        check(token in extraction_text,
              f"EXTRACTION_SERVICE_WIRING_MISSING {token}")
    verify_index = extraction_text.find(
        "SourceValidation.verifyForExtraction(")
    config_index = extraction_text.find(
        "ExtractionEngine.Config config = new ExtractionEngine.Config(",
        verify_index)
    check(0 <= verify_index < config_index,
          "EXTRACTION_SERVICE_VALIDATES_IMMEDIATELY_BEFORE_ENGINE")
    start_index = activity_text.find("private void startExtraction()")
    start_end = activity_text.find("private void stageVerifiedGameData",
            start_index)
    check(start_index >= 0 and start_end > start_index,
          "ACTIVITY_START_EXTRACTION_MISSING")
    start_text = activity_text[start_index:start_end]
    expected_index = start_text.find("String expectedRunId")
    clear_index = start_text.find("extractionRunId = \"\";",
            expected_index)
    check(0 <= expected_index < clear_index and
          ".putExtra(ExtractionService.EXTRA_RUN_ID," in start_text and
          "expectedRunId));" in start_text and
          "extractionRunId == null ? \"\" :" in start_text,
          "ACTIVITY_START_EXTRACTION_EXPECTED_RUN_ORDER")
    def body(signature, until="\n    }\n"):
        begin = activity_text.find(signature)
        check(begin >= 0, f"ACTIVITY_METHOD_MISSING {signature}")
        return " ".join(activity_text[begin:activity_text.find(
            until, begin)].split())

    # Other ports are only changed on request, in a server that is stopped,
    # and never as part of a start.
    check(activity_text.count("useStandardPorts") == 2 and
          activity_text.count("confirmStandardPorts") == 2,
          "STANDARD_PORTS_ONLY_ON_REQUEST")
    asked = body("private void confirmStandardPorts()")
    check(0 < asked.find(".setPositiveButton(") <
          asked.find("this::useStandardPorts") <
          asked.find('.setNegativeButton("Cancel", null)'),
          "STANDARD_PORTS_NOT_CONFIRMED")
    applied = body("private boolean applySettings(")
    order = [applied.find(token) for token in (
        "CompanionSettings.backendChanged(existing, settings)",
        "if (changed) { requireStoppedRuntime(); }",
        "PortSync.hasPending(layout)", "PortSync.apply(layout, existing,")]
    check(-1 not in order and order == sorted(order),
          f"SETTINGS_ORDER {order}")
    restored = body("private String restoreBackup(")
    check(0 < restored.find("settings = loadSettings()") <
          restored.find("CompanionOperations.restore(") <
          restored.find("PortSync.adoptRestored(layout, settings,"),
          "RESTORE_TAKES_PORTS_OF_THE_BACKUP")
    for name in ("GameServerService", "ExtractionService", "ImportService",
                 "CompanionService"):
        check("AppIdentity.title(" in (APP_MAIN / f"{name}.java").read_text(),
              f"NOTIFICATION_WITHOUT_IDENTITY {name}")

    # The guidance comes after every blocker and before anything changes;
    # only Continue goes on, and nothing is asked of Android.
    start_flat = " ".join(start_text.split())
    order = [start_flat.find(token) for token in (
        "extractionBusy()", "if (repairing)", "importBusy()",
        "hasGameRepairJournal()", "ExtractionThermal.tooHotToStart(",
        "if (askBatteryGuide(run != null && run.interrupted(), "
        "this::startExtraction)) { return; }", "String expectedRunId",
        "extractionGate.asked(", "startForegroundService(",
        "showUi(ExtractionNote.STARTING);", "catch (RuntimeException exc)")]
    check(-1 not in order and order == sorted(order),
          "EXTRACTION_BATTERY_GUIDE_ORDER")
    guide = body("private boolean askBatteryGuide(boolean interrupted, "
                 "Runnable next)")
    for token in (
            "if (batteryGuideShown) { return false; }",
            "if (batteryNotice != null && batteryNotice.open()) "
            "{ return true; }",
            "if (!BatteryGuide.offer(mode, seen, interrupted)) "
            "{ return false; }",
            "batteryGuideShown = true; executor.execute(",
            "BatteryGuide.saveSeen(layout());",
            "next.run(); }); return true;"):
        check(token in guide, f"EXTRACTION_BATTERY_GUIDE_WIRING {token}")
    # Both routes ask before the route is stored and before the folder.
    route = body("private void chooseGameDataFolderForRoute(String route)")
    picker = body("private void openTreePicker(String route)")
    again = body("private void startResumeImport()")
    check(0 <= route.find("askBatteryGuide(false,") <
          route.find("SetupState.setRoute(") and
          0 <= picker.find("askBatteryGuide(false,") <
          picker.find("chooseGameDataFolder(SetupState.ROUTE_EXTRACT"
                      ".equals(route) ? REQUEST_GENERATE_TREE : "
                      "REQUEST_IMPORT_TREE);") and
          0 <= again.find("askBatteryGuide(true, this::startResumeImport)") <
          again.find("beginImportCard();"), "BATTERY_NOTICE_BEFORE_ROUTES")
    page = body("boolean openAppSettings()")
    check("Settings.ACTION_APPLICATION_DETAILS_SETTINGS) .setData("
          "Uri.parse(\"package:\" + getPackageName()))" in page and
          "if (!openAppSettings()) { showProblem(" in
          body("private void openBatterySettings()"),
          "BATTERY_SETTINGS_PAGE_WIRING")
    check("REQUEST_IGNORE_BATTERY_OPTIMIZATIONS" not in activity_text,
          "BATTERY_EXEMPTION_NOT_REQUESTED")
    check("addNavButton(battery, BatteryGuide.OPEN, "
          "this::openBatterySettings);" in
          body("private ScrollView buildSettingsScreen()") and
          "renderBatteryGuide();" in body("protected void onResume()"),
          "BATTERY_SETTINGS_CARD_WIRING")

    # One line below the button follows the run, whoever reports it.
    note = body("private void updateExtractionNote(")
    check("ExtractionNote.next(slot == null || slot.note == null ? \"\" : "
          "slot.note.text, availability.state, "
          "ExtractionService.isRunning());" in note and
          "if (next == null) { return; }" in note and
          "if (next.isEmpty()) { slot.clear(); return; }" in note and
          "slot.show(ActionNote.done(next));" in note and
          "noteAction(" not in note and "latestSlot" not in note,
          "EXTRACTION_NOTE_WIRING")
    check("updateExtractionNote(availability);" in
          body("private void applyExtractionAvailability("),
          "EXTRACTION_NOTE_FOLLOWS_STATE")
    check("Starting extraction in background" not in activity_text,
          "EXTRACTION_NOTE_SINGLE_SOURCE")
    refresh = body("private void requestExtractionStateRefresh()")
    check("reason = ExtractionAvailability.INTERRUPTED + \": \" + "
          "ExtractionNote.interruption( AndroidAppEnds.read(this), "
          "progress == null ? 0L : progress.updatedAtMillis);" in refresh and
          0 <= refresh.find("progress.updatedAtMillis") <
          refresh.find("progress = progress.failedDelta("),
          "EXTRACTION_INTERRUPTION_REASON_WIRING")
    check("} else if (availability.interrupted() || "
          "ExtractionFinalization.isRetainedFailure( finish.status.reason)) "
          "{ message = availability.statusText;" in
          " ".join(extraction_text.split()), "EXTRACTION_TOOL_ENDED_MESSAGE")
    store_text = " ".join((CORE_MAIN / "ExtractionRunStore.java").read_text(
        encoding="utf-8").split())
    check("return workersFor(thermalResume);" in store_text and
          "return thermalResume ? 1 : 2;" in store_text,
          "EXTRACTION_THERMAL_WORKERS")
    check("onTimeout" in extraction_text and
          "stop.pauseRequested()" in extraction_text,
          "EXTRACTION_TIMEOUT_PRESERVES_PAUSE")
    check("ProcessBuilder" not in extraction_text and
          "Runtime.getRuntime" not in extraction_text,
          "EXTRACTION_SERVICE_DIRECT_PROCESS")
    check("MainActivity.executor" not in extraction_text,
          "EXTRACTION_SERVICE_THREAD_SCOPE")
    ops_required = [
        "manifest.write(next)", "manifest.write(finalManifest)",
        "recoverPublication", "discardStaging",
        "stageGameData(dataHelper, layout,",
        "verifyGameData(dataHelper, layout,",
        "gameManifestPending", "GAME_MANIFEST_UNSAFE",
        "hasRunningExtraction", "ExtractionStatusStore.read",
        "ExtractionAvailability.RUNNING", "CancellationCheck",
        "checkCancelled", "gameManifestPending", "finalCheck",
    ]
    for token in ops_required:
        check(token in operations_text,
              f"OPERATIONS_EXTRACTION_MISSING {token}")
    attempt_text = (CORE_MAIN / "ExtractionAttempt.java").read_text(
        encoding="utf-8")
    for token in ("READY_SCHEMA", "ATOMIC_MOVE",
                  "EXTRACTION_ATTEMPT_ATOMIC_MOVE_UNSUPPORTED",
                  "EXTRACTION_ATTEMPT_UNSAFE", "promoteDirectories",
                  "findReadyValidated", "promoteFlat", "flat_file",
                  "flat_between", "flat_stale", "Unpromotable", "syncTree",
                  "before_ready", "after_ready",
                  "receipt_removed", "inventoried", "committed",
                  "NOFOLLOW_LINKS", "validRelativePath", "writePartial",
                  "findPartial", "PARTIAL_SCHEMA"):
        check(token in attempt_text,
              f"EXTRACTION_ATTEMPT_WIRING_MISSING {token}")
    check("REPLACE_EXISTING" not in attempt_text and
          "StandardCopyOption" in attempt_text,
          "EXTRACTION_ATTEMPT_NONATOMIC_MOVE")
    engine_text = (CORE_MAIN / "ExtractionEngine.java").read_text(
        encoding="utf-8")
    for token in ("ExtractionAttempt.create", "ExtractionAttempt.findReady",
                  "ExtractionAttempt.findReadyValidated",
                  "promoteDirectories", "promoteFlat", "--output",
                  "raw/skip-report.txt", "mapInventoryBytes",
                  "attempt.collectOutputRecords", "attempt.writeReady",
                  "stageProgress", "mmapTileProgress", "runMmapTracked",
                  "runMmap", "attempt.writePartial",
                  "ExtractionAttempt.findPartial"):
        check(token in engine_text,
              f"EXTRACTION_ENGINE_ATTEMPT_MISSING {token}")
    executor_text = (CORE_MAIN / "ExtractionProcessExecutor.java").read_text(
        encoding="utf-8")
    for token in ("COMPANION_MMAP_PROGRESS", "mmapTileProgress",
                  "scanProgressLine", "512"):
        check(token in executor_text,
              f"EXTRACTION_PROGRESS_MARKER_MISSING {token}")
    lock_text = (CORE_MAIN / "ExtractionLock.java").read_text(
        encoding="utf-8")
    for token in ("tryLock", "OverlappingFileLockException",
                  "EXTRACTION_ALREADY_RUNNING", "EXTRACTION_CHILD_NOT_REAPED",
                  "EXTRACTION_LOCK_UNSAFE",
                  "NOFOLLOW_LINKS", "requireNotSymlink", "implements AutoCloseable",
                  "lock.release()", "channel.close()", "retainUntilExited",
                  "HELD", "extraction-lease-reaper", "waitFor(",
                  "destroyForcibly", "finishRetained", "busyError",
                  "releaseInternal"):
        check(token in lock_text,
              f"EXTRACTION_LOCK_WIRING_MISSING {token}")
    check("MainActivity.executor" not in activity_text and
          "shutdownNow" not in activity_text.replace(
              "staleTicker.shutdownNow", ""),
          "ACTIVITY_EXECUTOR_SHUTDOWN")
    check("private void finishService" in game_text and
          "stopSelf(startId)" in game_text,
          "GAME_SERVICE_FINISH_MISSING")


ANDROID_STUBS = {
    "android/R.java": """
package android;
public final class R {
    public static final class attr {
        public static final int progressBarStyleHorizontal = 1;
    }
    public static final class drawable {
        public static final int ic_menu_manage = 1;
        public static final int ic_menu_close_clear_cancel = 2;
        public static final int stat_notify_sync = 3;
    }
}
""",
    "android/Manifest.java": """
package android;
public final class Manifest {
    public static final class permission {
        public static final String POST_NOTIFICATIONS = "notification";
    }
}
""",
    "android/content/Context.java": """
package android.content;
import android.content.pm.ApplicationInfo;
import android.content.res.AssetManager;
public class Context {
    public static java.io.File files;
    public static String nativeDir = "/nonexistent/native";
    public static final java.util.Map<Class<?>, Object> services =
            new java.util.HashMap<>();
    private static final ContentResolver RESOLVER = new ContentResolver();
    public ContentResolver getContentResolver() { return RESOLVER; }
    public Object getSystemService(String name) { return null; }
    public Intent registerReceiver(BroadcastReceiver receiver,
                                   IntentFilter filter) { return null; }
    public <T> T getSystemService(Class<T> type) {
        return type.cast(services.get(type));
    }
    public java.io.File getFilesDir() { return files; }
    public ApplicationInfo getApplicationInfo() {
        ApplicationInfo info = new ApplicationInfo();
        info.nativeLibraryDir = nativeDir;
        return info;
    }
    public String getPackageName() { return ""; }
    public void startActivity(Intent intent) {}
    public AssetManager getAssets() { return new AssetManager(); }
    public Object startService(Intent intent) { return null; }
    public boolean stopService(Intent intent) { return true; }
}
""",
    "android/content/res/AssetManager.java": """
package android.content.res;
import java.io.IOException;
import java.io.InputStream;
public final class AssetManager {
    public static final java.util.Map<String, byte[]> files =
            new java.util.TreeMap<>();
    public String[] list(String path) throws IOException {
        java.util.Set<String> names = new java.util.TreeSet<>();
        for (String file : files.keySet()) {
            if (file.startsWith(path + "/")) {
                names.add(file.substring(path.length() + 1).split("/")[0]);
            }
        }
        return names.toArray(new String[0]);
    }
    public InputStream open(String fileName) throws IOException {
        byte[] content = files.get(fileName);
        return content == null ? null :
                new java.io.ByteArrayInputStream(content);
    }
}
""",
    "android/content/UriPermission.java": """
package android.content;
import android.net.Uri;
public final class UriPermission {
    public Uri getUri() { return null; }
    public boolean isReadPermission() { return false; }
}
""",
    "android/content/ContentResolver.java": """
package android.content;
import android.database.Cursor;
import android.net.Uri;
import java.io.FileNotFoundException;
import java.io.InputStream;
import java.util.Collections;
import java.util.List;
public class ContentResolver {
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        return null;
    }
    /** What a test lets be read; else what was written to the same place. */
    public static final java.util.Map<String, java.util.function.Supplier<
            InputStream>> sources =
            new java.util.concurrent.ConcurrentHashMap<>();
    public InputStream openInputStream(Uri uri)
            throws FileNotFoundException {
        if (sources.containsKey(uri.toString())) {
            return sources.get(uri.toString()).get();
        }
        java.io.OutputStream written = documents.get(uri.toString());
        return written instanceof java.io.ByteArrayOutputStream ?
                new java.io.ByteArrayInputStream(
                        ((java.io.ByteArrayOutputStream) written)
                                .toByteArray()) : null;
    }
    public android.content.res.AssetFileDescriptor openAssetFileDescriptor(
            Uri uri, String mode) throws FileNotFoundException {
        return null;
    }
    /** Where a test lets the chosen documents go; none by itself. */
    public static final java.util.Map<String, java.io.OutputStream> documents =
            new java.util.concurrent.ConcurrentHashMap<>();
    public java.io.OutputStream openOutputStream(Uri uri, String mode)
            throws FileNotFoundException {
        return documents.get(uri.toString());
    }
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }
    public android.os.ParcelFileDescriptor openFileDescriptor(Uri uri,
            String mode) throws FileNotFoundException {
        return null;
    }
    public void takePersistableUriPermission(Uri uri, int modeFlags) {}
    public List<UriPermission> getPersistedUriPermissions() {
        return Collections.emptyList();
    }
}
""",
    "android/content/Intent.java": """
package android.content;
import android.net.Uri;
public class Intent {
    public static final int FLAG_ACTIVITY_SINGLE_TOP = 1;
    public static final int FLAG_ACTIVITY_CLEAR_TOP = 2;
    public static final String ACTION_OPEN_DOCUMENT_TREE =
            "android.intent.action.OPEN_DOCUMENT_TREE";
    public static final String ACTION_OPEN_DOCUMENT =
            "android.intent.action.OPEN_DOCUMENT";
    public static final String ACTION_CREATE_DOCUMENT =
            "android.intent.action.CREATE_DOCUMENT";
    public static final String ACTION_BATTERY_CHANGED =
            "android.intent.action.BATTERY_CHANGED";
    public static final String EXTRA_TEMPERATURE =
            "android.intent.extra.TEMPERATURE";
    public static final String CATEGORY_OPENABLE =
            "android.intent.category.OPENABLE";
    public static final String EXTRA_TITLE =
            "android.intent.extra.TITLE";
    public static final int FLAG_GRANT_READ_URI_PERMISSION = 1;
    public static final int FLAG_GRANT_WRITE_URI_PERMISSION = 2;
    public static final int FLAG_GRANT_PERSISTABLE_URI_PERMISSION = 64;
    private Uri data = null;
    private String action = null;
    private final java.util.Map<String, Boolean> flags =
            new java.util.HashMap<>();
    public Class<?> type = null;
    public Intent() {}
    public Intent(String action) { this.action = action; }
    public Intent(Context context, Class<?> type) { this.type = type; }
    public Intent addFlags(int flags) { return this; }
    public Intent setAction(String action) {
        this.action = action;
        return this;
    }
    public Intent addCategory(String category) { return this; }
    public final java.util.Map<String, String> texts =
            new java.util.HashMap<>();
    public Intent setType(String type) {
        texts.put("type", type);
        return this;
    }
    public Intent putExtra(String name, String value) {
        texts.put(name, value);
        return this;
    }
    public Intent putExtra(String name, boolean value) {
        flags.put(name, value);
        return this;
    }
    public Intent putExtra(String name, long value) { return this; }
    public long getLongExtra(String name, long fallback) { return fallback; }
    public Intent setData(Uri uri) { this.data = uri; return this; }
    public Uri getData() { return data; }
    public String getAction() { return action; }
    public int getIntExtra(String name, int defaultValue) {
        return defaultValue;
    }
    public String getStringExtra(String name) { return null; }
    public boolean getBooleanExtra(String name, boolean defaultValue) {
        return flags.getOrDefault(name, defaultValue);
    }
}
""",
    "android/content/BroadcastReceiver.java": """
package android.content;
public abstract class BroadcastReceiver {
    public abstract void onReceive(Context context, Intent intent);
}
""",
    "android/content/IntentFilter.java": """
package android.content;
public class IntentFilter {
    public IntentFilter(String action) {}
}
""",
    "android/hardware/Sensor.java": """
package android.hardware;
public class Sensor {
    public static final int TYPE_AMBIENT_TEMPERATURE = 13;
    public String getName() { return "Ambient temperature"; }
}
""",
    "android/hardware/SensorEvent.java": """
package android.hardware;
public class SensorEvent {
    public float[] values = new float[0];
}
""",
    "android/hardware/SensorEventListener.java": """
package android.hardware;
public interface SensorEventListener {
    void onSensorChanged(SensorEvent event);
    void onAccuracyChanged(Sensor sensor, int accuracy);
}
""",
    "android/hardware/SensorManager.java": """
package android.hardware;
public class SensorManager {
    public static final int SENSOR_DELAY_NORMAL = 3;
    public Sensor getDefaultSensor(int type) { return null; }
    public boolean registerListener(SensorEventListener listener,
                                    Sensor sensor, int samplingPeriodUs) {
        return false;
    }
    public void unregisterListener(SensorEventListener listener) {}
}
""",
    "android/content/res/Configuration.java": """
package android.content.res;
public class Configuration {
    public int screenWidthDp = 400;
    public float fontScale = 1.0f;
    public int orientation = 1;
}
""",
    "android/graphics/Typeface.java": """
package android.graphics;
public class Typeface {
    public static final int NORMAL = 0;
    public static final int BOLD = 1;
    public static final Typeface DEFAULT = new Typeface();
    public static final Typeface DEFAULT_BOLD = new Typeface();
    public static final Typeface MONOSPACE = new Typeface();
}
""",
    "android/graphics/drawable/GradientDrawable.java": """
package android.graphics.drawable;
public class GradientDrawable {
    public void setColor(int color) {}
    public void setCornerRadius(float radius) {}
    public void setStroke(int width, int color) {}
}
""",
    "android/view/ViewGroup.java": """
package android.view;
public class ViewGroup {
    public static class LayoutParams {
        public static final int MATCH_PARENT = -1;
        public static final int WRAP_CONTENT = -2;
        public int width;
        public int height;
        public LayoutParams(int width, int height) {}
    }
}
""",
    "android/view/Gravity.java": """
package android.view;
public final class Gravity {
    public static final int CENTER = 17;
    public static final int CENTER_VERTICAL = 16;
    public static final int TOP = 48;
    public static final int START = 8388611;
    public static final int BOTTOM = 80;
}
""",
    "android/content/ClipData.java": """
package android.content;
public final class ClipData {
    public static ClipData newPlainText(CharSequence label,
                                        CharSequence text) {
        return null;
    }
}
""",
    "android/content/ClipboardManager.java": """
package android.content;
public class ClipboardManager {
    public void setPrimaryClip(ClipData clip) {}
}
""",
    "android/content/DialogInterface.java": """
package android.content;
public interface DialogInterface {
    interface OnClickListener {
        void onClick(DialogInterface dialog, int which);
    }
    interface OnCancelListener {
        void onCancel(DialogInterface dialog);
    }
}
""",
    "android/content/pm/ApplicationInfo.java": """
package android.content.pm;
public class ApplicationInfo {
    public String nativeLibraryDir;
}
""",
    "android/content/pm/PackageManager.java": """
package android.content.pm;
public final class PackageManager {
    public static final int PERMISSION_GRANTED = 0;
}
""",
    "android/content/pm/ServiceInfo.java": """
package android.content.pm;
public final class ServiceInfo {
    public static final int FOREGROUND_SERVICE_TYPE_DATA_SYNC = 1;
    public static final int FOREGROUND_SERVICE_TYPE_SPECIAL_USE = 1073741824;
}
""",
    "android/content/res/Resources.java": """
package android.content.res;
import android.util.DisplayMetrics;
public class Resources {
    public DisplayMetrics getDisplayMetrics() { return new DisplayMetrics(); }
    public android.content.res.Configuration getConfiguration() {
        return new android.content.res.Configuration();
    }
}
""",
    "android/util/Log.java": """
package android.util;
public final class Log {
    public static int i(String tag, String message) { return 0; }
}
""",
    "android/util/DisplayMetrics.java": """
package android.util;
public class DisplayMetrics {
    public float density = 1.0f;
}
""",
    "android/database/Cursor.java": """
package android.database;
public interface Cursor extends AutoCloseable {
    int getColumnIndex(String name);
    boolean moveToNext();
    String getString(int index);
    boolean isNull(int index);
    long getLong(int index);
    void close();
}
""",
    "android/net/Uri.java": """
package android.net;
public class Uri {
    private final String text;
    private Uri(String text) { this.text = text; }
    public static Uri parse(String value) {
        if (value == null) throw new NullPointerException("uri");
        return new Uri(value);
    }
    public String getLastPathSegment() {
        int slash = text.lastIndexOf('/');
        return slash >= 0 ? text.substring(slash + 1) : text;
    }
    public String toString() { return text; }
}
""",
    "android/os/Bundle.java": """
package android.os;
public class Bundle {
    private final java.util.Map<String, String> held =
            new java.util.HashMap<>();
    public void putString(String key, String value) { held.put(key, value); }
    public String getString(String key) { return held.get(key); }
}
""",
    "android/os/SystemClock.java": """
package android.os;
public final class SystemClock {
    public static long elapsedRealtime() {
        return System.nanoTime() / 1_000_000L;
    }
}
""",
    "android/os/Build.java": """
package android.os;
public final class Build {
    public static final class VERSION {
        public static final int SDK_INT = 34;
    }
}

""",
    "android/os/Handler.java": """
package android.os;
public class Handler {
    /** Off, nothing posted ever runs; on, only what is delayed waits. */
    public static volatile boolean direct = false;
    public static final java.util.List<Runnable> delayed =
            new java.util.concurrent.CopyOnWriteArrayList<>();
    public Handler(Looper looper) {}
    public boolean post(Runnable action) {
        if (direct) {
            action.run();
        }
        return true;
    }
    public boolean postDelayed(Runnable action, long delayMillis) {
        if (direct) {
            delayed.add(action);
        }
        return true;
    }
    public void removeCallbacksAndMessages(Object token) { delayed.clear(); }
}
""",
    "android/os/Looper.java": """
package android.os;
public final class Looper {
    public static Looper getMainLooper() { return new Looper(); }
}
""",
    "android/os/IBinder.java": """
package android.os;
public interface IBinder {}
""",
    "android/os/BatteryManager.java": """
package android.os;
public final class BatteryManager {
    public static final int BATTERY_PROPERTY_CAPACITY = 4;
    public static final String EXTRA_TEMPERATURE = "temperature";
    public int getIntProperty(int id) { return 50; }
    public boolean isCharging() { return false; }
}
""",
    "android/app/ApplicationExitInfo.java": """
package android.app;
public final class ApplicationExitInfo {
    private final long time;
    private final int reason;
    public ApplicationExitInfo(long time, int reason) {
        this.time = time;
        this.reason = reason;
    }
    public String getProcessName() { return ""; }
    public long getTimestamp() { return time; }
    public int getReason() { return reason; }
    public int getStatus() { return 0; }
    public int getImportance() { return 0; }
    public long getRss() { return 0L; }
    public String getDescription() { return null; }
}
""",
    "android/app/ActivityManager.java": """
package android.app;
public class ActivityManager {
    public static final java.util.List<ApplicationExitInfo> ends =
            new java.util.concurrent.CopyOnWriteArrayList<>();
    public static class RunningAppProcessInfo {
        public int importance = 125;
        public int lastTrimLevel = 0;
    }
    public static class MemoryInfo {
        public long availMem = 3L << 30;
        public long threshold = 1L << 30;
        public boolean lowMemory = false;
    }
    public static void getMyMemoryState(RunningAppProcessInfo info) {}
    public static boolean isLowMemoryKillReportSupported() { return true; }
    public void getMemoryInfo(MemoryInfo info) {}
    public static volatile boolean restricted = false;
    public boolean isBackgroundRestricted() { return restricted; }
    public java.util.List<ApplicationExitInfo> getHistoricalProcessExitReasons(
            String packageName, int pid, int maxNum) {
        return new java.util.ArrayList<>(ends);
    }
}
""",
    "android/os/PowerManager.java": """
package android.os;
public final class PowerManager {
    public static final int PARTIAL_WAKE_LOCK = 1;
    public static volatile boolean exempt = false;
    public boolean isPowerSaveMode() { return false; }
    public boolean isIgnoringBatteryOptimizations(String packageName) {
        return exempt;
    }
    public WakeLock newWakeLock(int levelAndFlags, String tag) {
        return new WakeLock();
    }
    public static final class WakeLock {
        public void setReferenceCounted(boolean value) {}
        public boolean isHeld() { return false; }
        public void acquire(long timeout) {}
        public void release() {}
    }
}
""",
    "android/provider/Settings.java": """
package android.provider;
public final class Settings {
    public static final String ACTION_APPLICATION_DETAILS_SETTINGS =
            "android.settings.APPLICATION_DETAILS_SETTINGS";
}
""",
    "android/provider/DocumentsContract.java": """
package android.provider;
import android.net.Uri;
public final class DocumentsContract {
    public static final class Document {
        public static final String COLUMN_DOCUMENT_ID = "document_id";
        public static final String COLUMN_DISPLAY_NAME = "display_name";
        public static final String COLUMN_MIME_TYPE = "mime_type";
        public static final String COLUMN_SIZE = "size";
        public static final String COLUMN_LAST_MODIFIED = "last_modified";
        public static final String MIME_TYPE_DIR =
                "vnd.android.document/directory";
    }
    public static String getTreeDocumentId(Uri treeUri) { return "root"; }
    public static Uri buildChildDocumentsUriUsingTree(Uri treeUri,
                                                      String parent) {
        return null;
    }
    public static Uri buildDocumentUriUsingTree(Uri treeUri, String docId) {
        return null;
    }
    public static String getDocumentId(Uri uri) { return ""; }
    public static Uri createDocument(android.content.ContentResolver resolver,
            Uri parent, String mime, String name)
            throws java.io.FileNotFoundException { return null; }
    /** The places that a test lets be removed, and those that were asked. */
    public static final java.util.Set<String> removable =
            new java.util.HashSet<>();
    public static final java.util.List<String> removed =
            new java.util.ArrayList<>();
    public static boolean deleteDocument(
            android.content.ContentResolver resolver, Uri uri)
            throws java.io.FileNotFoundException {
        removed.add(uri.toString());
        return removable.contains(uri.toString());
    }
}
""",
    "android/os/ParcelFileDescriptor.java": """
package android.os;
public class ParcelFileDescriptor implements java.io.Closeable {
    public java.io.FileDescriptor getFileDescriptor() { return null; }
    @Override public void close() throws java.io.IOException {}
}
""",
    "android/system/ErrnoException.java": """
package android.system;
public final class ErrnoException extends Exception {}
""",
    "android/system/StructStatVfs.java": """
package android.system;
public final class StructStatVfs {
    public final long f_bavail = 0L;
    public final long f_frsize = 0L;
}
""",
    "android/system/Os.java": """
package android.system;
public final class Os {
    public static StructStatVfs fstatvfs(java.io.FileDescriptor fd)
            throws ErrnoException { return null; }
}
""",
    "android/webkit/MimeTypeMap.java": """
package android.webkit;
public class MimeTypeMap {
    public static MimeTypeMap getSingleton() { return new MimeTypeMap(); }
    public String getMimeTypeFromExtension(String extension) { return null; }
}
""",
    "android/text/InputType.java": """
package android.text;
public interface InputType {
    int TYPE_CLASS_TEXT = 1;
    int TYPE_CLASS_NUMBER = 2;
    int TYPE_TEXT_VARIATION_PASSWORD = 128;
    int TYPE_TEXT_FLAG_MULTI_LINE = 131072;
    int TYPE_TEXT_FLAG_NO_SUGGESTIONS = 524288;
}
""",
    "android/view/View.java": """
package android.view;
public class View {
    public View() {}
    public View(android.content.Context context) {}
    public static final int ACCESSIBILITY_LIVE_REGION_NONE = 0;
    public static final int ACCESSIBILITY_LIVE_REGION_POLITE = 1;
    public static final int VISIBLE = 0;
    public static final int INVISIBLE = 4;
    public static final int GONE = 8;
    public static final int IMPORTANT_FOR_AUTOFILL_NO = 2;
    public void setImportantForAutofill(int mode) {}
    public boolean saved = true;
    public void setSaveEnabled(boolean enabled) { saved = enabled; }
    public interface OnClickListener {
        void onClick(View view);
    }
    private OnClickListener tapped = null;
    public void setPadding(int left, int top, int right, int bottom) {}
    public void setOnClickListener(OnClickListener listener) {
        tapped = listener;
    }
    public boolean performClick() {
        if (tapped != null) {
            tapped.onClick(this);
        }
        return tapped != null;
    }
    private boolean usable = true;
    public void setEnabled(boolean enabled) { usable = enabled; }
    public boolean isEnabled() { return usable; }
    public void setAccessibilityLiveRegion(int mode) {}
    public boolean requestFocus() { return true; }
    public void setBackgroundColor(int color) {}
    public void setBackground(android.graphics.drawable.GradientDrawable d) {}
    public void setAlpha(float alpha) {}
    private CharSequence description = null;
    public void setContentDescription(CharSequence text) {
        description = text;
    }
    public CharSequence getContentDescription() { return description; }
    public void setMinimumHeight(int minHeight) {}
    public void setMinimumWidth(int minWidth) {}
    public void setClickable(boolean clickable) {}
    public void setFocusable(boolean focusable) {}
    private int visibility = VISIBLE;
    public void setVisibility(int visibility) {
        this.visibility = visibility;
    }
    public int getVisibility() { return visibility; }
    public void setLayoutParams(ViewGroup.LayoutParams params) {}
    public void setSelected(boolean selected) {}
    public void setFitsSystemWindows(boolean fitSystemWindows) {}
    public void setTag(int key, Object value) {}
    public Object getTag(int key) { return null; }
    public final ViewParent getParent() { return null; }
    public boolean isShown() { return true; }
    public final int getWidth() { return 0; }
    public final int getHeight() { return 0; }
    public boolean post(Runnable action) { return true; }
    public final boolean getGlobalVisibleRect(android.graphics.Rect r) {
        return true;
    }
    public boolean requestRectangleOnScreen(android.graphics.Rect r) {
        return true;
    }
}
""",
    "android/view/inputmethod/EditorInfo.java": """
package android.view.inputmethod;
public class EditorInfo {
    public static final int IME_FLAG_NO_EXTRACT_UI = 268435456;
    public static final int IME_FLAG_NO_PERSONALIZED_LEARNING = 16777216;
}
""",
    "android/view/ViewParent.java": """
package android.view;
public interface ViewParent {}
""",
    "android/graphics/Rect.java": """
package android.graphics;
public final class Rect {
    public Rect() {}
    public Rect(int left, int top, int right, int bottom) {}
}
""",
    "android/text/TextUtils.java": """
package android.text;
public class TextUtils {
    public enum TruncateAt { START, MIDDLE, END, MARQUEE }
}
""",
    "android/widget/TextView.java": """
package android.widget;
import android.content.Context;
import android.view.View;
public class TextView extends View {
    private volatile CharSequence text = "";
    public TextView(Context context) {}
    public void setText(CharSequence text) {
        this.text = text == null ? "" : text;
    }
    public void setTextSize(float size) {}
    public void setTextColor(int color) {}
    public void setHintTextColor(int color) {}
    public void setTypeface(android.graphics.Typeface typeface) {}
    public void setTypeface(android.graphics.Typeface typeface, int style) {}
    public void setGravity(int gravity) {}
    public void setTextIsSelectable(boolean selectable) {}
    public void setMaxLines(int maxLines) {}
    public void setEllipsize(android.text.TextUtils.TruncateAt where) {}
    public CharSequence getText() { return text; }
}
""",
    "android/widget/Button.java": """
package android.widget;
import android.content.Context;
public class Button extends TextView {
    public Button(Context context) { super(context); }
    public void setAllCaps(boolean allCaps) {}
}
""",
    "android/widget/ProgressBar.java": """
package android.widget;
import android.content.Context;
import android.view.View;
public class ProgressBar extends View {
    public ProgressBar(Context context, Object attrs, int defStyleAttr) {}
    public void setMax(int max) {}
    public void setIndeterminate(boolean indeterminate) {}
    public void setProgress(int progress) {}
    public void setProgressTintList(android.content.res.ColorStateList tint) {}
    public void setIndeterminateTintList(
            android.content.res.ColorStateList tint) {}
}
""",
    "android/content/res/AssetFileDescriptor.java": """
package android.content.res;
import java.io.FileInputStream;
import java.io.IOException;
public class AssetFileDescriptor implements java.io.Closeable {
    public long getLength() { return -1L; }
    public FileInputStream createInputStream() throws IOException {
        return null;
    }
    @Override public void close() throws IOException {}
}
""",
    "android/content/res/ColorStateList.java": """
package android.content.res;
public class ColorStateList {
    public static ColorStateList valueOf(int color) {
        return new ColorStateList();
    }
}
""",
    "android/widget/EditText.java": """
package android.widget;
import android.content.Context;
public class EditText extends TextView {
    private int from = 0;
    private int to = 0;
    public EditText(Context context) { super(context); }
    @Override
    public void setText(CharSequence text) {
        super.setText(text);
        setSelection(0);
    }
    public void setSelection(int start, int end) {
        if (start < 0 || end < start || end > getText().length()) {
            throw new IndexOutOfBoundsException(start + ".." + end);
        }
        from = start;
        to = end;
    }
    public void setSelection(int index) { setSelection(index, index); }
    public int getSelectionStart() { return from; }
    public int getSelectionEnd() { return to; }
    public void setHorizontallyScrolling(boolean whether) {}
    public void setImeOptions(int options) {}
    public void setHint(CharSequence hint) {}
    public void setInputType(int type) {}
    public void setSingleLine(boolean singleLine) {}
    public void setError(CharSequence error) {}
}
""",
    "android/widget/CheckBox.java": """
package android.widget;
import android.content.Context;
public class CheckBox extends Button {
    private boolean ticked = false;
    public CheckBox(Context context) { super(context); }
    public void setChecked(boolean checked) { ticked = checked; }
    public boolean isChecked() { return ticked; }
}
""",
    "android/widget/Toast.java": """
package android.widget;
import android.content.Context;
public final class Toast {
    public static final int LENGTH_LONG = 1;
    public static final int LENGTH_SHORT = 0;
    public static Toast makeText(Context context, CharSequence text,
                                 int duration) { return new Toast(); }
    public void show() {}
}
""",
    "android/widget/LinearLayout.java": """
package android.widget;
import android.content.Context;
import android.view.View;
public class LinearLayout extends View implements android.view.ViewParent {
    public static final int HORIZONTAL = 0;
    public static final int VERTICAL = 1;
    public static class LayoutParams extends android.view.ViewGroup.LayoutParams {
        public float weight;
        public LayoutParams(int width, int height) {
            super(width, height);
        }
        public LayoutParams(int width, int height, float weight) {
            super(width, height);
            this.weight = weight;
        }
        public void setMargins(int left, int top, int right, int bottom) {}
    }
    /** What was ever added, for tests that look for a text or a button. */
    public final java.util.List<View> added =
            new java.util.concurrent.CopyOnWriteArrayList<>();
    public LinearLayout(Context context) {}
    public void setOrientation(int orientation) {}
    public int getOrientation() { return VERTICAL; }
    public void setGravity(int gravity) {}
    public void addView(View child) { added.add(child); }
    public void addView(View child, int index) { added.add(child); }
    public int indexOfChild(View child) { return -1; }
    public void removeAllViews() {}
    public int getChildCount() { return 0; }
    public View getChildAt(int index) { return null; }
}
""",
    "android/widget/ScrollView.java": """
package android.widget;
import android.content.Context;
import android.view.View;
public class ScrollView extends View {
    public View child = null;
    public ScrollView(Context context) {}
    public void addView(View child) { this.child = child; }
    public void setFillViewport(boolean fillViewport) {}
    public final void smoothScrollTo(int x, int y) {}
}
""",
    "android/app/Notification.java": """
package android.app;
import android.content.Context;
public class Notification {
    public static final int FOREGROUND_SERVICE_IMMEDIATE = 1;
    public String text = "";
    public boolean ongoing = false;
    public static class Style {}
    public static class BigTextStyle extends Style {
        public BigTextStyle bigText(CharSequence text) { return this; }
    }
    public static class Action {
        public static class Builder {
            public Builder(int icon, CharSequence title, PendingIntent intent) {}
            public Action build() { return new Action(); }
        }
    }
    public static class Builder {
        private final Notification built = new Notification();
        public Builder(Context context, String channelId) {}
        public Builder setStyle(Style style) { return this; }
        public Builder setForegroundServiceBehavior(int behavior) {
            return this;
        }
        public Builder setSmallIcon(int icon) { return this; }
        public Builder setContentTitle(CharSequence title) { return this; }
        public Builder setContentText(CharSequence text) {
            built.text = text.toString();
            return this;
        }
        public Builder setSubText(CharSequence text) { return this; }
        public Builder setContentIntent(PendingIntent intent) { return this; }
        public Builder setOngoing(boolean ongoing) {
            built.ongoing = ongoing;
            return this;
        }
        public Builder setOnlyAlertOnce(boolean onlyAlertOnce) { return this; }
        public Builder setAutoCancel(boolean autoCancel) { return this; }
        public Builder setProgress(int max, int progress,
                                   boolean indeterminate) { return this; }
        public Builder addAction(Action action) { return this; }
        public Notification build() { return built; }
    }
}
""",
    "android/app/NotificationChannel.java": """
package android.app;
public class NotificationChannel {
    public NotificationChannel(String id, CharSequence name, int importance) {}
    public void setDescription(String description) {}
}
""",
    "android/app/NotificationManager.java": """
package android.app;
public class NotificationManager {
    public static final int IMPORTANCE_LOW = 2;
    public void createNotificationChannel(NotificationChannel channel) {}
    /** The last one shown; null after it was taken away. */
    public volatile Notification shown = null;
    public void notify(int id, Notification notification) {
        shown = notification;
    }
    public void cancel(int id) { shown = null; }
}
""",
    "android/app/PendingIntent.java": """
package android.app;
import android.content.Context;
import android.content.Intent;
public final class PendingIntent {
    public static final int FLAG_UPDATE_CURRENT = 1;
    public static final int FLAG_IMMUTABLE = 2;
    public static PendingIntent getActivity(Context context, int requestCode,
                                           Intent intent, int flags) {
        return null;
    }
    public static PendingIntent getService(Context context, int requestCode,
                                           Intent intent, int flags) {
        return null;
    }
}
""",
    "android/window/OnBackInvokedCallback.java": """
package android.window;
public interface OnBackInvokedCallback {
    void onBackInvoked();
}
""",
    "android/window/OnBackInvokedDispatcher.java": """
package android.window;
public interface OnBackInvokedDispatcher {
    int PRIORITY_DEFAULT = 0;
    void registerOnBackInvokedCallback(int priority,
            OnBackInvokedCallback callback);
}
""",
    "android/app/Activity.java": """
package android.app;
import android.content.Context;
import android.content.Intent;
import android.content.res.Resources;
import android.os.Bundle;
import android.view.View;
import android.window.OnBackInvokedDispatcher;
public class Activity extends Context {
    public static final int RESULT_OK = -1;
    public static final java.util.List<Intent> started =
            new java.util.concurrent.CopyOnWriteArrayList<>();
    protected void onCreate(Bundle savedInstanceState) {}
    protected void onResume() {}
    protected void onPause() {}
    protected void onDestroy() {}
    protected void onSaveInstanceState(Bundle outState) {}
    public void onConfigurationChanged(
            android.content.res.Configuration newConfig) {}
    protected void onActivityResult(int requestCode, int resultCode,
                                    Intent data) {}
    public void setContentView(View view) {}
    public Resources getResources() { return new Resources(); }
    public int checkSelfPermission(String permission) { return 0; }
    public void requestPermissions(String[] permissions, int requestCode) {}
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {}
    public void onBackPressed() {}
    public OnBackInvokedDispatcher getOnBackInvokedDispatcher() {
        return null;
    }
    /** The other screens asked for; null stands for one nobody has. */
    public static java.util.List<Intent> opened =
            new java.util.concurrent.CopyOnWriteArrayList<>();
    @Override
    public void startActivity(Intent intent) {
        if (opened == null) {
            throw new IllegalStateException("no activity found");
        }
        opened.add(intent);
    }
    /** The code of the screen that was asked for last. */
    public static volatile int requested = 0;
    public static volatile Intent asked = null;
    public void startActivityForResult(Intent intent, int requestCode) {
        startActivity(intent);
        asked = intent;
        requested = requestCode;
    }
    public void runOnUiThread(Runnable action) {
        synchronized (Activity.class) {
            action.run();
        }
    }
    public void startForegroundService(Intent intent) {
        started.add(intent);
    }
    public boolean stopService(Intent intent) { return true; }
    public void finishAndRemoveTask() {}
}
""",
    "android/app/AlertDialog.java": """
package android.app;
import android.content.DialogInterface;
public class AlertDialog implements DialogInterface {
    /** Those with a content of their own that are still open. */
    public static final java.util.List<AlertDialog> open =
            new java.util.concurrent.CopyOnWriteArrayList<>();
    /** The one shown last, whatever it holds. */
    public static volatile AlertDialog last = null;
    public android.view.View view = null;
    public CharSequence message = "";
    public CharSequence[] items = {};
    private DialogInterface.OnClickListener chosen = null;
    private final java.util.Map<String, DialogInterface.OnClickListener>
            buttons = new java.util.HashMap<>();
    private DialogInterface.OnCancelListener cancelled = null;
    public void press(String label) {
        if (!buttons.containsKey(label)) {
            throw new IllegalStateException("no button " + label);
        }
        last = null;
        if (buttons.get(label) != null) {
            buttons.get(label).onClick(this, 0);
        }
    }
    public void choose(int index) {
        last = null;
        chosen.onClick(this, index);
    }
    public void dismiss() { open.remove(this); }
    /** Back, or a tap beside it. */
    public void cancel() {
        open.remove(this);
        if (cancelled != null) {
            cancelled.onCancel(this);
        }
    }
    public static class Builder {
        private final AlertDialog built = new AlertDialog();
        public Builder(Activity activity) {}
        public Builder setView(android.view.View view) {
            built.view = view;
            return this;
        }
        public Builder setOnCancelListener(
                DialogInterface.OnCancelListener listener) {
            built.cancelled = listener;
            return this;
        }
        public Builder setNeutralButton(CharSequence text,
                DialogInterface.OnClickListener listener) {
            built.buttons.put(text.toString(), listener);
            return this;
        }
        public Builder setTitle(CharSequence title) { return this; }
        public Builder setMessage(CharSequence message) {
            built.message = message;
            return this;
        }
        public Builder setItems(CharSequence[] items,
                DialogInterface.OnClickListener listener) {
            built.items = items;
            built.chosen = listener;
            return this;
        }
        public Builder setPositiveButton(
                CharSequence text, DialogInterface.OnClickListener listener) {
            return setNeutralButton(text, listener);
        }
        public Builder setNegativeButton(
                CharSequence text, DialogInterface.OnClickListener listener) {
            return setNeutralButton(text, listener);
        }
        public AlertDialog show() {
            last = built;
            if (built.view != null) {
                open.add(built);
            }
            return built;
        }
    }
}
""",
    "android/app/Service.java": """
package android.app;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;
public abstract class Service extends Context {
    public static final int START_STICKY = 1;
    public static final int START_NOT_STICKY = 2;
    public static final int STOP_FOREGROUND_REMOVE = 1;
    public static final int STOP_FOREGROUND_DETACH = 2;
    public void onCreate() {}
    public abstract int onStartCommand(Intent intent, int flags,
                                       int startId);
    public void onDestroy() {}
    public void onTimeout(int startId) {}
    public abstract IBinder onBind(Intent intent);
    public static volatile boolean refuseForeground = false;
    public volatile boolean foreground = false;
    public volatile int stoppedId = 0;
    public void startForeground(int id, Notification notification) {
        if (refuseForeground) {
            throw new IllegalStateException("startForeground not allowed");
        }
        foreground = true;
        android.app.NotificationManager manager =
                getSystemService(NotificationManager.class);
        if (manager != null) {
            manager.notify(id, notification);
        }
    }
    public void startForeground(int id, Notification notification,
                                int foregroundServiceType) {
        startForeground(id, notification);
    }
    public void stopForeground(int flags) {
        NotificationManager manager =
                getSystemService(NotificationManager.class);
        if (manager != null && flags == STOP_FOREGROUND_REMOVE &&
                foreground) {
            manager.cancel(0);
        }
        foreground = false;
    }
    public void stopForeground(boolean removeNotification) {}
    public void stopSelf() {}
    public void stopSelf(int startId) {
        stoppedId = Math.max(stoppedId, startId);
    }
}
""",
    "org/json/JSONException.java": """
package org.json;
public class JSONException extends RuntimeException {}
""",
    "org/json/JSONObject.java": """
package org.json;
/** Text, numbers and booleans, and arrays of such flat objects. */
public class JSONObject {
    private static final java.util.regex.Pattern FIELD =
            java.util.regex.Pattern.compile(
                    "\\"([a-z_]+)\\": *(?:\\"([^\\"]*)\\"|([a-z0-9]+))");
    private static final java.util.regex.Pattern ARRAY =
            java.util.regex.Pattern.compile("\\"([a-z_]+)\\": *\\\\[([^]]*)]");
    private final java.util.Map<String, String> fields =
            new java.util.HashMap<>();
    private final String all;
    public JSONObject(String source) throws JSONException {
        all = source;
        java.util.regex.Matcher field = FIELD.matcher(source);
        while (field.find()) {
            fields.put(field.group(1), field.group(2) == null ?
                    field.group(3) : field.group(2));
        }
    }
    public int length() { return fields.size(); }
    public String optString(String key) { return optString(key, ""); }
    public String optString(String key, String fallback) {
        return fields.getOrDefault(key, fallback);
    }
    public boolean optBoolean(String key, boolean fallback) {
        return fields.containsKey(key) ? "true".equals(fields.get(key)) :
                fallback;
    }
    public boolean optBoolean(String key) { return optBoolean(key, false); }
    public boolean isNull(String key) { return !fields.containsKey(key); }
    public long optLong(String key) { return optLong(key, 0L); }
    public long optLong(String key, long fallback) {
        return fields.containsKey(key) ? Long.parseLong(fields.get(key)) :
                fallback;
    }
    public JSONObject optJSONObject(String key) { return null; }
    public JSONArray optJSONArray(String key) {
        java.util.regex.Matcher array = ARRAY.matcher(all);
        while (array.find()) {
            if (array.group(1).equals(key)) {
                return new JSONArray(array.group(2));
            }
        }
        return null;
    }
}
""",
    "org/json/JSONArray.java": """
package org.json;
public class JSONArray {
    private final java.util.List<JSONObject> items =
            new java.util.ArrayList<>();
    public JSONArray() {}
    JSONArray(String source) {
        java.util.regex.Matcher item = java.util.regex.Pattern.compile(
                "\\\\{[^{}]*}").matcher(source);
        while (item.find()) {
            items.add(new JSONObject(item.group()));
        }
    }
    public int length() { return items.size(); }
    public JSONObject optJSONObject(int index) { return items.get(index); }
    public String toString() { return "[]"; }
}
""",
}


STAGE_SMOKE_PROBE = """
import java.io.IOException;
import java.nio.file.*;
import org.loa.companion.core.StagingSmoke;
public final class StageSmokeProbe {
    public static void main(String[] args) throws Exception {
        Path libs = Paths.get(args[0]);
        Path files = Paths.get(args[1]);
        java.net.ServerSocket busy = null;
        if (args.length > 3) {
            busy = new java.net.ServerSocket(Integer.parseInt(args[3]), 1,
                    java.net.InetAddress.getByName("127.0.0.1"));
        }
        boolean ok = StagingSmoke.run(libs, files, args[2],
                System.out::println);
        System.out.println("RETURNED=" + ok + " REMEMBERED=" +
                StagingSmoke.passedBefore(libs, files));
        if (busy != null) {
            busy.close();
        }
    }
}
"""
STAGE_SMOKE_STEPS = [
    "isolation", "retained_from_last_run", "app_preflight", "publish_first",
    "failed_check_keeps_published", "replace_published",
    "republish_copies_nothing", "interrupted_switch_recovers",
    "unsafe_link_refused", "saved_extraction_resumes", "final_verify"]


def validate_characters():
    """Whatever the helper can answer about a character is said in words."""
    helper = "".join((REPO / "contrib/android/companion" / name).read_text(
        encoding="utf-8")
        for name in ("companion_character.hpp", "companion_db.cpp"))
    transfer = (CORE_MAIN / "CharacterTransfer.java").read_text(
        encoding="utf-8")
    page = (APP_MAIN / "CharacterPage.java").read_text(encoding="utf-8")
    hints = (CORE_MAIN / "FailureHints.java").read_text(encoding="utf-8")
    code = re.compile(r'"(CHARACTER_[A-Z_]+[A-Z])[ "]')
    answered = set(code.findall(helper))
    known = set(code.findall(hints))
    check(len(answered) > 30 and
          "CHARACTER_IMPORT_UNCERTAIN" in answered,
          "the codes of the character helper are not found")
    missing = (answered | set(code.findall(transfer + page))) - known
    check(not missing, f"codes without a hint: {sorted(missing)}")
    notes = set(re.findall(r'\bnote\("([A-Z_]+)"', helper)) | set(
        re.findall(r'\.notes\["([A-Z_]+)"\]', helper))
    told = transfer.split("static String noteText(", 1)[1].split(
        "default:", 1)[0]
    told = set(re.findall(r'case "([A-Z_]+)":', told))
    check(len(notes) > 10 and notes == told,
          f"notes and their texts differ: {sorted(notes ^ told)}")
    check("ACTION_OPEN_DOCUMENT" in page and
          "ACTION_CREATE_DOCUMENT" in page and
          "requireStoppedForCharacters()" in page,
          "characters move by the document picker with the server stopped")
    for token in ("startForegroundService", "GameServerService.START",
                  "logResult(", "Environment.", "java.io.File;",
                  "HelperRunner", "createAccount"):
        check(token not in page, f"the character page must not use {token}")


def run_stage_smoke(tmp, javac, java, java_opts, data_helper):
    """Runs the stageqa23 on-phone check here with the real native helper."""
    package = "org.loa.companion.stageqa23"
    probe = tmp / "StageSmokeProbe.java"
    probe.write_text(STAGE_SMOKE_PROBE, encoding="utf-8")
    classes = tmp / "stage-smoke-classes"
    classes.mkdir()
    sources = [path for path in sorted(CORE_MAIN.glob("*.java"))
               if path.name != "AppFlavor.java"]
    sources += sorted(STAGE_QA_CORE.glob("*.java")) + [probe]
    run([javac, *[opt.replace("-Djava.home=", "-J-Djava.home=")
                  for opt in java_opts], "-d", str(classes),
         *[str(path) for path in sources]])
    libs = tmp / "stage-smoke-libs"
    libs.mkdir()
    helper = libs / "libcompanion_data.so"
    shutil.copy2(data_helper, helper)
    for name in ("mapextractor", "vmap4extractor", "vmap4assembler",
                 "mmaps_generator"):
        tool = libs / f"lib{name}.so"
        tool.write_text(f"#!/bin/sh\n# {name}\nexit 0\n", encoding="utf-8")
        tool.chmod(0o755)
    # Android exposes the private folder below a symlinked parent.
    # Short names: the layout enforces the socket path limit.
    (tmp / "r" / package / "files").mkdir(parents=True)
    alias = tmp / "a"
    alias.symlink_to(tmp / "r")
    files = alias / package / "files"
    smoke = files / "stage-smoke"

    def launch(*extra, name=package):
        proc = subprocess.run(
            [java, *java_opts, "-cp", str(classes), "StageSmokeProbe",
             str(libs), str(files), name, *extra],
            capture_output=True, text=True, timeout=120)
        check(proc.returncode == 0,
              f"STAGE_SMOKE_PROBE {proc.stderr[-800:]!r}")
        return proc.stdout

    def passes(output, retained):
        steps = [line.split()[1] for line in output.splitlines()
                 if line.startswith("PASS ")]
        check(steps == STAGE_SMOKE_STEPS and
              f"STAGE_SMOKE_PASS steps={len(STAGE_SMOKE_STEPS)}" in output and
              f"PASS retained_from_last_run {retained}" in output and
              "RETURNED=true REMEMBERED=true" in output,
              f"STAGE_SMOKE_RUN {output[-1500:]!r}")

    def fails(output, step, reason):
        check(f"STAGE_SMOKE_FAIL step={step}" in output and
              reason in output and "STAGE_SMOKE_PASS" not in output and
              "RETURNED=false REMEMBERED=false" in output,
              f"STAGE_SMOKE_FAILURE_MISSED {step} {output[-1500:]!r}")

    passes(launch(), "none")
    check(list((files / "game-data").iterdir()) == [] and
          list((files / "config").iterdir()) == [],
          "STAGE_SMOKE_TOUCHED_APP_DATA")
    passes(launch(), "verified set=b")
    # A run killed inside the unsafe link step leaves its link behind.
    (smoke / "game-data.next").symlink_to(smoke / "game-data")
    passes(launch(), "verified set=b")
    fails(launch(name="org.loa.companion"), "isolation",
          "ISOLATION_PACKAGE org.loa.companion")
    fails(launch("8085"), "isolation", "ISOLATION_PORT_BUSY 8085")
    passes(launch(), "verified set=b")
    (smoke / "game-data/maps/0001_01_01.map").write_text("damaged")
    fails(launch(), "retained_from_last_run", "PUBLISHED_SET_VERIFY")
    shutil.rmtree(smoke)
    passes(launch(), "none")
    helper.write_text("#!/bin/sh\necho CODE=INVALID_LOCK_PATH >&2\nexit 1\n",
                      encoding="utf-8")
    shutil.rmtree(smoke)
    fails(launch(), "app_preflight", "INVALID_LOCK_PATH")


def compile_app_against_stubs(tmp, javac, java, java_opts):
    stub_root = tmp / "android-stubs"
    stubs = []
    for relative, content in ANDROID_STUBS.items():
        path = stub_root / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(content.lstrip("\n"), encoding="utf-8")
        stubs.append(str(path))
    app_classes = tmp / "app-classes"
    app_classes.mkdir()
    main_sources = sorted(
        str(p) for p in list(CORE_MAIN.glob("*.java"))
        + [APP_MAIN / "MainActivity.java",
           APP_MAIN / "CompanionService.java",
           APP_MAIN / "GameServerService.java",
           APP_MAIN / "ExtractionService.java",
           APP_MAIN / "ImportService.java",
           APP_MAIN / "AndroidAssetSource.java",
           APP_MAIN / "AndroidAppEnds.java",
           APP_MAIN / "AndroidWakeLock.java",
           APP_MAIN / "AndroidWorldSeed.java",
           APP_MAIN / "BatteryNotice.java",
           APP_MAIN / "ConfigEditor.java",
           APP_MAIN / "NetworkSettings.java",
           APP_MAIN / "DatabasePage.java",
           APP_MAIN / "CharacterPage.java",
           APP_MAIN / "PressureWatch.java"])
    proc = subprocess.run(
        [javac, *[opt.replace("-Djava.home=", "-J-Djava.home=")
                 for opt in java_opts],
         "--release", "8", "-d", str(app_classes), *stubs, *main_sources],
        capture_output=True, text=True, timeout=120)
    check(proc.returncode == 0,
          f"APP_STUB_COMPILE_FAILED out={proc.stdout[-1000:]!r} "
          f"err={proc.stderr[-2500:]!r}")
    check((app_classes / "org/loa/companion/MainActivity.class").is_file(),
          "APP_STUB_ACTIVITY_CLASS_MISSING")
    stage_classes = tmp / "stage-app-classes"
    stage_classes.mkdir()
    stage_sources = [path for path in main_sources
                     if not path.endswith("/AppFlavor.java")]
    stage_sources += sorted(str(p) for p in STAGE_QA_ROOT.rglob("*.java"))
    proc = subprocess.run(
        [javac, *[opt.replace("-Djava.home=", "-J-Djava.home=")
                 for opt in java_opts],
         "--release", "8", "-d", str(stage_classes), *stubs, *stage_sources],
        capture_output=True, text=True, timeout=120)
    check(proc.returncode == 0,
          f"STAGE_QA_STUB_COMPILE_FAILED {proc.stderr[-2500:]!r}")
    check((app_classes / "org/loa/companion/CompanionService.class").is_file(),
          "APP_STUB_SERVICE_CLASS_MISSING")
    check((app_classes / "org/loa/companion/GameServerService.class").is_file(),
          "APP_STUB_GAME_SERVICE_CLASS_MISSING")
    check((app_classes /
           "org/loa/companion/ExtractionService.class").is_file(),
          "APP_STUB_EXTRACTION_SERVICE_CLASS_MISSING")
    check((app_classes /
           "org/loa/companion/AndroidWakeLock.class").is_file(),
          "APP_STUB_WAKE_LOCK_CLASS_MISSING")
    files = tmp / "first-start"
    files.mkdir(mode=0o700)
    run([javac, *[opt.replace("-Djava.home=", "-J-Djava.home=")
                  for opt in java_opts], "-cp", str(app_classes),
         "-d", str(app_classes), str(FIRST_START_TEST)])
    proc = run([java, *java_opts, "-ea", "-cp", str(app_classes),
                "org.loa.companion.FirstStartSelfTest", str(files)])
    check("FIRST_START_SELF_TEST_PASS" in proc.stdout,
          f"FIRST_START_SELF_TEST {proc.stdout[-600:]!r}")
    print("FIRST_START_SELF_TEST_PASS", flush=True)
    files = tmp / "persist"
    files.mkdir(mode=0o700)
    run([javac, *[opt.replace("-Djava.home=", "-J-Djava.home=")
                  for opt in java_opts], "-cp", str(app_classes),
         "-d", str(app_classes), str(PERSISTENCE_TEST), str(EDITOR_TEST),
         str(NETWORK_TEST), str(DATABASE_TEST), str(ACCOUNT_TEST),
         str(EXTRACTION_TEST), str(PICKER_TEST), str(CHARACTER_TEST),
         *map(str, sorted(CORE_TEST.glob("*.java")))])
    proc = run([java, *java_opts, "-ea", "-cp", str(app_classes),
                "org.loa.companion.ServicePersistenceSelfTest", str(files)])
    check("SERVICE_PERSISTENCE_SELF_TEST_PASS" in proc.stdout,
          f"SERVICE_PERSISTENCE_SELF_TEST {proc.stdout[-900:]!r}")
    print("SERVICE_PERSISTENCE_SELF_TEST_PASS", flush=True)
    files = tmp / "config-editor-files"
    files.mkdir(mode=0o700)
    proc = run([java, *java_opts, "-ea", "-cp", str(app_classes),
                "org.loa.companion.ConfigEditorSelfTest", str(files)])
    check("CONFIG_EDITOR_SELF_TEST_PASS" in proc.stdout,
          f"CONFIG_EDITOR_SELF_TEST {proc.stdout[-900:]!r}")
    print("CONFIG_EDITOR_SELF_TEST_PASS", flush=True)
    files = tmp / "network-files"
    files.mkdir(mode=0o700)
    proc = run([java, *java_opts, "-ea", "-cp", str(app_classes),
                "org.loa.companion.NetworkSettingsSelfTest", str(files)])
    check("NETWORK_SETTINGS_SELF_TEST_PASS" in proc.stdout,
          f"NETWORK_SETTINGS_SELF_TEST {proc.stdout[-900:]!r}")
    print("NETWORK_SETTINGS_SELF_TEST_PASS", flush=True)
    files = tmp / "database-files"
    files.mkdir(mode=0o700)
    proc = run([java, *java_opts, "-ea", "-cp", str(app_classes),
                "org.loa.companion.DatabasePageSelfTest", str(files)])
    check("DATABASE_PAGE_SELF_TEST_PASS" in proc.stdout,
          f"DATABASE_PAGE_SELF_TEST {proc.stdout[-900:]!r}")
    print("DATABASE_PAGE_SELF_TEST_PASS", flush=True)
    files = tmp / "account-files"
    files.mkdir(mode=0o700)
    proc = run([java, *java_opts, "-ea", "-cp", str(app_classes),
                "org.loa.companion.AccountPageSelfTest", str(files)])
    check("ACCOUNT_PAGE_SELF_TEST_PASS" in proc.stdout,
          f"ACCOUNT_PAGE_SELF_TEST {proc.stdout[-900:]!r}")
    print("ACCOUNT_PAGE_SELF_TEST_PASS", flush=True)
    files = tmp / "extraction-files"
    files.mkdir(mode=0o700)
    proc = run([java, *java_opts, "-ea", "-cp", str(app_classes),
                "org.loa.companion.ExtractionPageSelfTest", str(files)])
    check("EXTRACTION_PAGE_SELF_TEST_PASS" in proc.stdout,
          f"EXTRACTION_PAGE_SELF_TEST {proc.stdout[-900:]!r}")
    print("EXTRACTION_PAGE_SELF_TEST_PASS", flush=True)
    files = tmp / "picker-files"
    files.mkdir(mode=0o700)
    proc = run([java, *java_opts, "-ea", "-cp", str(app_classes),
                "org.loa.companion.PickerReturnSelfTest", str(files)])
    check("PICKER_RETURN_SELF_TEST_PASS" in proc.stdout,
          f"PICKER_RETURN_SELF_TEST {proc.stdout[-900:]!r}")
    print("PICKER_RETURN_SELF_TEST_PASS", flush=True)
    files = tmp / "character-files"
    files.mkdir(mode=0o700)
    proc = run([java, *java_opts, "-ea", "-cp", str(app_classes),
                "org.loa.companion.CharacterPageSelfTest", str(files)])
    check("CHARACTER_PAGE_SELF_TEST_PASS" in proc.stdout,
          f"CHARACTER_PAGE_SELF_TEST {proc.stdout[-900:]!r}")
    print("CHARACTER_PAGE_SELF_TEST_PASS", flush=True)


def run_flavor_probe(tmp, javac, java, java_opts, label, flavor_sources,
                     expected):
    probe_src = tmp / ("FlavorProbe.java")
    probe_src.write_text(
        "public final class FlavorProbe {\n"
        "  public static void main(String[] args) {\n"
        "    System.out.println(\"ACTION_PREFIX=\" + "
        "org.loa.companion.core.AppFlavor.ACTION_PREFIX);\n"
        "    System.out.println(\"EXTRA_PREFIX=\" + "
        "org.loa.companion.core.AppFlavor.EXTRA_PREFIX);\n"
        "    System.out.println(\"BADGE=\" + "
        "org.loa.companion.core.AppFlavor.BADGE);\n"
        "    System.out.println(\"NOTIFICATION_ID_COMPANION=\" + "
        "org.loa.companion.core.AppFlavor.NOTIFICATION_ID_COMPANION);\n"
        "    System.out.println(\"NOTIFICATION_ID_GAME_SERVER=\" + "
        "org.loa.companion.core.AppFlavor.NOTIFICATION_ID_GAME_SERVER);\n"
        "    System.out.println(\"NOTIFICATION_ID_EXTRACTION=\" + "
        "org.loa.companion.core.AppFlavor.NOTIFICATION_ID_EXTRACTION);\n"
        "    System.out.println(\"NOTIFICATION_ID_IMPORT=\" + "
        "org.loa.companion.core.AppFlavor.NOTIFICATION_ID_IMPORT);\n"
        "    System.out.println(\"CHANNEL_ID_COMPANION=\" + "
        "org.loa.companion.core.AppFlavor.CHANNEL_ID_COMPANION);\n"
        "    System.out.println(\"CHANNEL_ID_GAME_SERVER=\" + "
        "org.loa.companion.core.AppFlavor.CHANNEL_ID_GAME_SERVER);\n"
        "    System.out.println(\"CHANNEL_ID_EXTRACTION=\" + "
        "org.loa.companion.core.AppFlavor.CHANNEL_ID_EXTRACTION);\n"
        "    System.out.println(\"CHANNEL_ID_IMPORT=\" + "
        "org.loa.companion.core.AppFlavor.CHANNEL_ID_IMPORT);\n"
        "    System.out.println(\"DEFAULT_AUTH_PORT=\" + "
        "org.loa.companion.core.AppFlavor.DEFAULT_AUTH_PORT);\n"
        "    System.out.println(\"DEFAULT_WORLD_PORT=\" + "
        "org.loa.companion.core.AppFlavor.DEFAULT_WORLD_PORT);\n"
        "    System.out.println(\"DEFAULT_CONTROL_PORT=\" + "
        "org.loa.companion.core.AppFlavor.DEFAULT_CONTROL_PORT);\n"
        "  }\n"
        "}\n", encoding="utf-8")
    classes = tmp / ("flavor-probe-" + label)
    classes.mkdir()
    run([javac, *[opt.replace("-Djava.home=", "-J-Djava.home=")
                  for opt in java_opts], "-d", str(classes),
         *[str(path) for path in flavor_sources], str(probe_src)])
    proc = run([java, *java_opts, "-cp", str(classes), "FlavorProbe"])
    actual = {}
    for line in proc.stdout.splitlines():
        if "=" in line:
            key, value = line.split("=", 1)
            actual[key] = value
    check(actual == expected, f"FLAVOR_PROBE_MISMATCH {label} {actual}")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--report")
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="loa-companion-app-") as tmp_name:
        tmp = Path(tmp_name)
        validate_app_wiring()
        validate_characters()
        javac, java, java_opts = jdk_tools(tmp)
        classes = tmp / "classes"
        classes.mkdir()
        sources = sorted(str(p) for p in list(CORE_MAIN.glob("*.java"))
                         + list(CORE_TEST.glob("*.java")))
        check(len(sources) >= 10, f"CORE_SOURCES_MISSING {len(sources)}")
        run([javac, *[opt.replace("-Djava.home=", "-J-Djava.home=")
                     for opt in java_opts], "-d", str(classes), *sources])
        compiler = shutil.which("g++") or shutil.which("c++")
        check(compiler, "NO_CXX_COMPILER")
        data_helper = tmp / "companion_data"
        native = REPO / "contrib/android/companion"
        run([compiler, "-std=c++17", "-O1", "-Wall", "-Wextra", "-Werror",
             "-I", str(native), "-o", str(data_helper),
             str(native / "companion_data.cpp")])
        proc = run([java, *java_opts, "-cp", str(classes),
                    f"-Dloa.companion.data.helper={data_helper}",
                    "org.loa.companion.core.CoreSelfTest", "selftest"])
        check("CORE_SELF_TEST_PASS" in proc.stdout,
              f"SELFTEST_MARKER {proc.stdout!r}")
        check("NATIVE_PUBLICATION_PASS" in proc.stdout,
              f"NATIVE_PUBLICATION_MARKER {proc.stdout!r}")
        qa_flavor_path = (REPO / "contrib/android/app/src/qa/java/org/loa/"
                          "companion/core/AppFlavor.java")
        expected_production_probe = {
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
        expected_qa_probe = {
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
        run_flavor_probe(tmp, javac, java, java_opts, "production",
                         [CORE_MAIN / "AppFlavor.java"], expected_production_probe)
        run_flavor_probe(tmp, javac, java, java_opts, "qa",
                         [qa_flavor_path], expected_qa_probe)
        run_stage_smoke(tmp, javac, java, java_opts, data_helper)
        import_cases = [
            line.split("name=", 1)[1].strip()
            for line in proc.stdout.splitlines()
            if line.startswith("IMPORT_CASE_PASS name=")
        ]
        required_import_cases = {
            "progress_stage_order_and_100_reserved",
            "progress_routes_and_restart_stage",
            "start_busy_same_process_record_unchanged",
            "process_death_shown_interrupted_not_cancelled",
            "old_attempt_reports_rejected_without_record_change",
            "finish_and_terminal_immutable",
            "failure_outcomes_distinct",
            "start_busy_second_process_record_unchanged",
            "cancel_keeps_lock_until_worker_exits",
            "storage_full_on_record_write_keeps_previous",
            "kill_after_stage_write_resumes_durable_stage",
            "kill_before_and_after_each_data_stage_write",
            "original_route_stage_boundary_resume",
            "stale_attempt_atomic_under_concurrent_worker",
            "crash_window_marker_and_manifest_decide_resume",
            "corrupt_record_quarantined_without_touching_extraction",
            "quarantine_preserves_original_bytes_if_replaced",
            "mutated_fields_controlled_recovery",
            "read_error_no_quarantine_record_unchanged",
            "post_rename_finish_failure_adopts_durable_terminal",
            "lock_identity_alias_same_directory_busy",
            "child_process_kill_releases_lock_and_resumes",
            "future_version_preserved_unsupported",
            "record_truncated_every_byte_offset",
            "lock_release_preserves_unrelated_files",
        }
        missing_cases = sorted(required_import_cases - set(import_cases))
        check(not missing_cases,
              f"IMPORT_CASES_MISSING {missing_cases!r} "
              f"seen={sorted(import_cases)!r}")
        check(len(import_cases) == len(set(import_cases)),
              f"IMPORT_CASES_DUPLICATE {import_cases!r}")
        for name in import_cases:
            print(f"IMPORT_CASE_PASS name={name}", flush=True)
        compile_app_against_stubs(tmp, javac, java, java_opts)

        for variant in (False, True):
            data = tmp / ("data-db2" if variant else "data")
            make_fixture(data, db2_variant=variant)
            manifest = manifest_tool.create_manifest(
                data, 18414, "enUS", {"source": "selftest \u00e9"})
            expected = manifest_tool.canonical_json(manifest)
            out = tmp / ("manifest-db2.json" if variant else "manifest.json")
            run([java, *java_opts, "-cp", str(classes),
                 "org.loa.companion.core.CoreSelfTest", "manifest",
                 str(data), "enUS", "selftest \u00e9", str(out)])
            actual = out.read_text(encoding="utf-8").rstrip("\n")
            check(actual == expected,
                  f"MANIFEST_CANONICAL_DIFF variant={variant} "
                  f"java_len={len(actual)} python_len={len(expected)}")
            parsed = json.loads(actual)
            manifest_tool.validate_manifest(parsed)
            check((out.stat().st_mode & 0o777) == 0o600,
                  "MANIFEST_MODE_NOT_0600")

        invalid_cases = {
            "bad-dbc": ("dbc/Bad.dbc", b"NOTWDBC" + b"\0" * 20),
            "truncated-dbc": ("dbc/Short.dbc", dbc_bytes()[:22]),
            "trailing-dbc": ("dbc/Trail.dbc", dbc_bytes() + b"\0"),
            "bad-db2": ("dbc/Bad.db2", b"NOTWDB2" + b"\0" * 30),
            "truncated-db2": ("dbc/Short.db2", db2_bytes(18415, 1, 3)[:-1]),
            "bad-db2-index": ("dbc/Index.db2",
                              db2_bytes(18415, 5, 2)),
            "zero-map": ("maps/0001_01_02.map", b""),
            "placeholder": ("maps/0860_29_25.map", b"\0" * 256),
        }
        for name, (rel, content) in invalid_cases.items():
            data = tmp / ("invalid-" + name)
            for root_name in manifest_tool.REQUIRED_ROOTS:
                (data / root_name).mkdir(parents=True, exist_ok=True)
            target = data / rel
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(content)
            try:
                manifest_tool.create_manifest(
                    data, 18414, "enUS", {"source": "selftest"})
                raise CheckFailure(f"PYTHON_ACCEPTED_INVALID {name}")
            except manifest_tool.ManifestError:
                pass
            out = tmp / ("invalid-" + name + ".json")
            proc = subprocess.run(
                [java, *java_opts, "-cp", str(classes),
                 "org.loa.companion.core.CoreSelfTest", "manifest",
                 str(data), "enUS", "selftest", str(out)],
                capture_output=True, text=True, timeout=60)
            check(proc.returncode != 0,
                  f"JAVA_ACCEPTED_INVALID {name} out={proc.stdout!r}")
            check(not out.exists(), f"JAVA_WROTE_INVALID {name}")
        print("ANDROID_COMPANION_APP_CHECK_PASS core=java host_only=yes "
              "manifest_equivalence=yes app_source=yes stub_compile=yes "
              "apk=no", flush=True)
    if args.report:
        Path(args.report).write_text(
            "ANDROID_COMPANION_APP_CHECK_PASS core=java host_only=yes "
            "manifest_equivalence=yes app_source=yes stub_compile=yes "
            "apk=no\n", encoding="utf-8")


if __name__ == "__main__":
    try:
        main()
    except CheckFailure as exc:
        print(f"ANDROID_COMPANION_APP_CHECK_FAIL {exc}", file=sys.stderr)
        sys.exit(1)
    except Exception as exc:
        print(f"ANDROID_COMPANION_APP_CHECK_ERROR {type(exc).__name__}: {exc}",
              file=sys.stderr)
        sys.exit(1)
