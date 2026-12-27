#!/usr/bin/env python3
"""Host checks for the companion APK builder using synthetic payload fixtures.

This exercises the offline Android 34 toolchain build/sign/verify path on the
host only. It does not install or run the APK on a device and uses an ephemeral
test key that is never suitable for distribution or upgrades.
"""
import hashlib
import importlib.util
import json
import os
import re
import secrets
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
TESTS = REPO / "tests"
sys.path.insert(0, str(TESTS))
from android_app_payload_check import build_stage  # noqa: E402

TOOL = REPO / "tools/android_companion_apk.py"
PAYLOAD_TOOL = REPO / "tools/android_app_payload.py"
ENV_FILE = Path("/tools/android34/env")


class CheckFailure(Exception):
    pass


def check(condition, message):
    if not condition:
        raise CheckFailure(message)


def tool_command():
    if shutil.which("aapt2") and shutil.which("javac"):
        return [sys.executable, str(TOOL)]
    check(ENV_FILE.is_file(), "ANDROID34_TOOLCHAIN_MISSING")
    return ["bash", "-c",
            'source /tools/android34/env && exec python3 "$0" "$@"',
            str(TOOL)]


def run_tool(*args):
    cmd = tool_command() + [str(arg) for arg in args]
    return subprocess.run(cmd, cwd=str(REPO), capture_output=True, text=True,
                          timeout=180)


def keytool_command():
    if ENV_FILE.is_file():
        return ["bash", "-c",
                'source /tools/android34/env && exec keytool "$@"', "keytool"]
    return ["keytool"]


def write_private_file(path, text):
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "w", encoding="ascii") as handle:
        handle.write(text)


def marker_cert_sha256(proc):
    match = re.search(r"cert_sha256=([0-9a-f]{64})", proc.stdout)
    check(match is not None,
          f"CERT_SHA_MARKER_MISSING {proc.stdout[-500:]!r}")
    return match.group(1)


def make_test_keystore(keys, pass_text):
    keys.mkdir()
    pass_file = keys / "ks.pass"
    write_private_file(pass_file, pass_text)
    keystore = keys / "release-fixture.p12"
    proc = subprocess.run(
        keytool_command() + [
            "-genkeypair", "-keystore", str(keystore),
            "-storetype", "PKCS12", "-alias", "release-fixture",
            "-storepass:file", str(pass_file), "-keyalg", "RSA",
            "-keysize", "2048", "-validity", "1",
            "-dname", "CN=Synthetic Release Fixture"],
        capture_output=True, text=True, timeout=120)
    check(proc.returncode == 0,
          f"KEYTOOL_FIXTURE_FAILED out={proc.stdout[-500:]!r} "
          f"err={proc.stderr[-500:]!r}")
    return keystore, pass_file


def sha256_file(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def apk_entry_bytes(apk, name):
    with zipfile.ZipFile(apk) as archive:
        return archive.read(name)


def check_marker(proc, marker, label):
    output = proc.stdout + proc.stderr
    check(proc.returncode == 0,
          f"{label}_FAILED rc={proc.returncode} out={output[-1500:]!r}")
    check(marker in proc.stdout,
          f"{label}_MARKER_MISSING out={proc.stdout[-1500:]!r}")


def check_flavor_manifest_transform(tmp):
    spec = importlib.util.spec_from_file_location("companion_apk_tool", TOOL)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    source = tmp / "provider-manifest.xml"
    manifest_text = (REPO / "contrib/android/app/src/main/AndroidManifest.xml").read_text(
        encoding="utf-8")
    manifest_text = manifest_text.replace(
        "    </application>",
        "        <provider\n"
        "            android:name=\"org.loa.companion.Provider\"\n"
        "            android:authorities=\"org.loa.companion.files;"
        "org.loa.companion.cache\"\n"
        "            android:exported=\"false\" />\n"
        "    </application>")
    source.write_text(manifest_text, encoding="utf-8")
    output = tmp / "qa-manifest.xml"
    module.derive_flavor_manifest(source, output,
                                  module.FLAVORS["qa"])
    root = ET.parse(output).getroot()
    check(root.get("package") == "org.loa.companion.qa",
          "QA_MANIFEST_PACKAGE")
    android = "{http://schemas.android.com/apk/res/android}"
    activity = root.find("application/activity")
    check(activity is not None and activity.get(android + "name") ==
          "org.loa.companion.MainActivity", "QA_MANIFEST_ACTIVITY_NAME")
    provider = root.find("application/provider")
    check(provider is not None and provider.get(android + "authorities") ==
          "org.loa.companion.qa.files;org.loa.companion.qa.cache",
          "QA_MANIFEST_AUTHORITIES")
    bad = tmp / "bad-provider-manifest.xml"
    bad.write_text(manifest_text.replace(
        "org.loa.companion.files;org.loa.companion.cache",
        "com.other.files"), encoding="utf-8")
    try:
        module.derive_flavor_manifest(bad, tmp / "bad-output.xml",
                                      module.FLAVORS["qa"])
    except module.ApkFailure as exc:
        check("PROVIDER_AUTHORITY_UNRECOGNIZED" in str(exc),
              f"QA_BAD_PROVIDER_FAILURE {exc}")
    else:
        raise CheckFailure("QA_UNRECOGNIZED_PROVIDER_ACCEPTED")
    bad_cases = [
        ("shared-user", manifest_text.replace(
            'package="org.loa.companion"',
            'package="org.loa.companion"\n'
            '    android:sharedUserId="org.loa.companion"'),
         "QA_MANIFEST_SHARED_USER_ID"),
        ("custom-permission", manifest_text.replace(
            "    </application>",
            "    </application>\n"
            "    <permission android:name=\"org.loa.companion.PERM\" />"),
         "QA_MANIFEST_CUSTOM_PERMISSION"),
        ("exported-service", manifest_text.replace(
            'android:name=".CompanionService"\n'
            '            android:exported="false"',
            'android:name=".CompanionService"\n'
            '            android:exported="true"'),
         "QA_MANIFEST_EXPORTED_COMPONENT"),
        ("foreign-task-affinity", manifest_text.replace(
            'android:name=".CompanionService"',
            'android:name=".CompanionService"\n'
            '            android:taskAffinity="com.other.task"'),
         "QA_MANIFEST_TASK_AFFINITY_UNRECOGNIZED"),
        ("exported-activity", manifest_text.replace(
            "    </application>",
            "        <activity android:name=\".ExtraActivity\"\n"
            "            android:exported=\"true\" />\n"
            "    </application>"),
         "QA_MANIFEST_EXPORTED_NON_LAUNCHER_ACTIVITY"),
    ]
    for label, text, failure in bad_cases:
        bad_case = tmp / ("bad-" + label + ".xml")
        bad_case.write_text(text, encoding="utf-8")
        try:
            module.derive_flavor_manifest(
                bad_case, tmp / ("bad-" + label + "-out.xml"),
                module.FLAVORS["qa"])
        except module.ApkFailure as exc:
            check(failure in str(exc),
                  f"QA_MANIFEST_GUARD {label} {exc}")
        else:
            raise CheckFailure(f"QA_MANIFEST_GUARD_ACCEPTED {label}")
    good_affinity = tmp / "affinity-manifest.xml"
    good_affinity.write_text(manifest_text.replace(
        'android:name=".CompanionService"',
        'android:name=".CompanionService"\n'
        '            android:taskAffinity="org.loa.companion.tasks"'),
        encoding="utf-8")
    module.derive_flavor_manifest(
        good_affinity, tmp / "affinity-output.xml", module.FLAVORS["qa"])
    affinity_provider = ET.parse(tmp / "affinity-output.xml").getroot().find(
        "application/provider")
    check(affinity_provider is not None, "QA_AFFINITY_FIXTURE")
    service = next(element for element in
                   ET.parse(tmp / "affinity-output.xml").getroot().iter(
                       "service")
                   if element.get(android + "name") ==
                   "org.loa.companion.CompanionService")
    check(service.get(android + "taskAffinity") ==
          "org.loa.companion.qa.tasks", "QA_TASK_AFFINITY_REWRITE")
    bad_overlay = tmp / "bad-overlay"
    bad_overlay.mkdir()
    (bad_overlay / "org/loa/companion/core").mkdir(parents=True)
    (bad_overlay / "org/loa/companion/core/AppFlavor.java").write_text(
        (REPO / "contrib/android/app/src/qa/java/org/loa/companion/core/"
                "AppFlavor.java").read_text(encoding="utf-8").replace(
            "28153", "49152"), encoding="utf-8")
    bad_sources = tmp / "bad-flavor-sources"
    module.overlay_sources(
        REPO / "contrib/android/app/src/main/java", bad_overlay,
        bad_sources)
    try:
        module.validate_flavor_sources(bad_sources, module.FLAVORS["qa"])
    except module.ApkFailure as exc:
        check("FLAVOR_CONSTANTS_MISMATCH" in str(exc),
              f"QA_BAD_CONSTANTS_FAILURE {exc}")
    else:
        raise CheckFailure("QA_PRODUCTION_PORT_ACCEPTED")
    replacing = tmp / "replacing-overlay"
    (replacing / "org/loa/companion").mkdir(parents=True)
    (replacing / "org/loa/companion/MainActivity.java").write_text(
        "package org.loa.companion;\n", encoding="utf-8")
    try:
        module.overlay_sources(
            REPO / "contrib/android/app/src/main/java", replacing,
            tmp / "replacing-sources", ["org/loa/companion/MainActivity.java"])
    except module.ApkFailure as exc:
        check("QA_OVERLAY_REPLACES_PRODUCTION_SOURCE" in str(exc),
              f"OVERLAY_REPLACE_FAILURE {exc}")
    else:
        raise CheckFailure("OVERLAY_REPLACED_PRODUCTION_SOURCE")
    for name, launcher in (("qa", "org.loa.companion.MainActivity"),
                           ("firstrun24", "org.loa.companion.MainActivity"),
                           ("reuse24", "org.loa.companion.MainActivity"),
                           ("preview25", "org.loa.companion.MainActivity"),
                           ("stageqa23",
                            "org.loa.companion.StageSmokeActivity")):
        derived = tmp / f"{name}-launcher.xml"
        module.derive_flavor_manifest(source, derived, module.FLAVORS[name])
        exported = [
            (element.get(android + "name"),
             len(element.findall("intent-filter")))
            for element in ET.parse(derived).getroot().iter()
            if element.get(android + "exported") == "true"]
        check(exported == [(launcher, 1)],
              f"FLAVOR_EXPORTED_COMPONENTS {name} {exported}")
        root = ET.parse(derived).getroot()
        labels = {element.get(android + "label") for element in root.iter()
                  if element.get(android + "label") is not None}
        check(root.get("package") == "org.loa.companion." + name and
              (labels == {"MoPDroid Server"}) == (name == "preview25"),
              f"FLAVOR_LAUNCHER_LABEL {name} {labels}")
    shown = ("application-label:'MoPDroid Server'\n"
             "application: label='MoPDroid Server' icon='x'\n"
             "launchable-activity: name='x'  label='' icon=''\n")
    module.check_launcher_label(shown, "MoPDroid Server")
    for other in ("application-label-de:'MoPDroid Server Beta'\n",
                  "launchable-activity: name='y'  label='Beta' icon=''\n"):
        try:
            module.check_launcher_label(shown + other, "MoPDroid Server")
        except module.ApkFailure as exc:
            check("BADGING_LABEL_MISMATCH" in str(exc),
                  f"LAUNCHER_LABEL_REASON {exc}")
        else:
            raise CheckFailure(f"LAUNCHER_LABEL_ACCEPTED {other}")


def check_stage_qa_unsigned(tmp, payload, qa_apk, qa_cert):
    """Builds without a key, signs with a separate one, then verifies."""
    out = tmp / "stage-out"
    out.mkdir()
    unsigned = out / "stage-unsigned.apk"
    build = run_tool("--payload", payload, "--output", unsigned,
                     "--flavor", "stageqa23", "--unsigned")
    check_marker(build, "ANDROID_COMPANION_APK_UNSIGNED_PASS",
                 "STAGE_QA_UNSIGNED_BUILD")
    check("package=org.loa.companion.stageqa23" in build.stdout and
          "signed=no" in build.stdout and "cert_sha256" not in build.stdout,
          f"STAGE_QA_UNSIGNED_LABEL {build.stdout[-500:]!r}")
    check([path.name for path in out.iterdir()] == ["stage-unsigned.apk"],
          "STAGE_QA_OUTPUT_UNEXPECTED_FILES")
    with zipfile.ZipFile(unsigned) as archive:
        check(not [name for name in archive.namelist()
                   if name.startswith("META-INF/")],
              "STAGE_QA_UNSIGNED_HAS_SIGNATURE_FILES")
    # Later, and from a copy of the payload with other times: the same file.
    copy = tmp / "payload-copy"
    shutil.copytree(payload, copy, copy_function=shutil.copyfile)
    again = run_tool("--payload", copy, "--output", tmp / "again.apk",
                     "--flavor", "stageqa23", "--unsigned")
    check_marker(again, "ANDROID_COMPANION_APK_UNSIGNED_PASS",
                 "SECOND_UNSIGNED_BUILD")
    check((tmp / "again.apk").read_bytes() == unsigned.read_bytes(),
          "SECOND_BUILD_DIFFERS")
    with_key = run_tool("--payload", payload, "--output", out / "no.apk",
                        "--flavor", "stageqa23", "--unsigned",
                        "--ephemeral-key")
    check(with_key.returncode != 0 and
          "UNSIGNED_WITH_KEY_ARGUMENTS" in with_key.stdout,
          f"UNSIGNED_WITH_KEY_ACCEPTED {with_key.stdout[-500:]!r}")
    refused = run_tool("--payload", payload, "--output", unsigned,
                       "--flavor", "stageqa23", "--verify-only",
                       "--expected-cert-sha256", qa_cert)
    check(refused.returncode != 0 and
          "ANDROID_COMPANION_APK_FAIL" in refused.stdout,
          "UNSIGNED_APK_VERIFIED_AS_SIGNED")
    keystore, pass_file = make_test_keystore(
        tmp / "outside-keys", secrets.token_hex(16))
    signed = tmp / "stage-signed.apk"
    signer = subprocess.run(
        ["apksigner", "sign", "--v4-signing-enabled", "false",
         "--ks", str(keystore), "--ks-key-alias", "release-fixture",
         "--ks-pass", f"file:{pass_file}", "--out", str(signed),
         str(unsigned)], capture_output=True, text=True, timeout=120)
    check(signer.returncode == 0, f"OUTSIDE_SIGN {signer.stderr[-500:]!r}")
    certs = subprocess.run(
        ["apksigner", "verify", "--print-certs", str(signed)],
        capture_output=True, text=True, timeout=120).stdout
    cert = re.search(r"certificate SHA-256 digest: ([0-9a-f]{64})", certs)
    check(cert is not None, "OUTSIDE_SIGN_CERT")
    verify = run_tool("--payload", payload, "--output", signed,
                      "--flavor", "stageqa23", "--verify-only",
                      "--expected-cert-sha256", cert.group(1))
    check_marker(verify, "ANDROID_COMPANION_APK_VERIFY_PASS",
                 "STAGE_QA_OUTSIDE_SIGNED_VERIFY")
    for apk, apk_cert, flavor in ((signed, cert.group(1), "qa"),
                                  (signed, cert.group(1), "production"),
                                  (qa_apk, qa_cert, "stageqa23")):
        crossed = run_tool("--payload", payload, "--output", apk,
                           "--flavor", flavor, "--verify-only",
                           "--expected-cert-sha256", apk_cert)
        check(crossed.returncode != 0 and
              "ANDROID_COMPANION_APK_FAIL" in crossed.stdout,
              f"FLAVOR_CONFUSION_ACCEPTED {apk.name} as {flavor}")


def check_icon_substitution(tmp, payload, apk):
    """The content check itself refuses another icon, whoever signed it."""
    spec = importlib.util.spec_from_file_location("companion_apk_icon", TOOL)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    icon = "res/drawable-nodpi-v4/mopdroid_server.png"
    info = json.loads((payload / "payload.json").read_text(encoding="utf-8"))
    scratch = tmp / "icon-scratch"
    scratch.mkdir()

    def verify(label, change):
        plain, aligned = tmp / f"{label}-plain.apk", tmp / f"{label}.apk"
        with zipfile.ZipFile(apk) as source, \
                zipfile.ZipFile(plain, "w") as target:
            for entry in source.infolist():
                data = source.read(entry.filename)
                target.writestr(entry, change(data) if entry.filename == icon
                                else data)
        subprocess.run(["zipalign", "-p", "4", str(plain), str(aligned)],
                       check=True, timeout=120)
        plain.unlink()
        module.verify_apk_contents(
            aligned, payload, info, scratch, module.DEFAULT_RES,
            module.flavor_config("production"))

    verify("icon-same", lambda data: data)
    try:
        verify("icon-other", lambda data: data[:-1] + bytes([data[-1] ^ 1]))
    except module.ApkFailure as exc:
        check(f"APK_PICTURE_CHANGED {icon}" in str(exc),
              f"ICON_WRONG_REASON {exc}")
    else:
        check(False, "ICON_SUBSTITUTION_ACCEPTED")


def main():
    tmp_keys_before = set(Path("/tmp").glob("companion-keys.*"))
    with tempfile.TemporaryDirectory(prefix="loa-companion-apk-") as tmp_name:
        tmp = Path(tmp_name)
        stage = tmp / "stage"
        build_stage(stage)
        payload = tmp / "payload"
        payload_proc = subprocess.run(
            [sys.executable, str(PAYLOAD_TOOL), "--stage", str(stage),
             "--output", str(payload)],
            cwd=str(REPO), capture_output=True, text=True, timeout=60)
        check_marker(payload_proc, "ANDROID_APP_PAYLOAD_PASS",
                     "PAYLOAD_BUILD")
        check_flavor_manifest_transform(tmp)

        outdir = tmp / "out"
        outdir.mkdir()
        output = outdir / "companion.apk"

        missing_key = run_tool("--payload", payload, "--output", output)
        check(missing_key.returncode != 0 and
              "SIGNING_KEY_REQUIRED" in missing_key.stdout,
              f"MISSING_KEY_NOT_REJECTED {missing_key.stdout[-500:]!r}")

        incomplete_key = run_tool("--payload", payload, "--output", output,
                                  "--keystore", tmp / "absent.p12")
        check(incomplete_key.returncode != 0 and
              "KEY_ARGUMENTS_INCOMPLETE" in incomplete_key.stdout,
              f"INCOMPLETE_KEY_NOT_REJECTED {incomplete_key.stdout[-500:]!r}")

        build = subprocess.run(
            tool_command() + ["--payload", str(payload), "--output", str(output),
                              "--ephemeral-key"],
            cwd=str(REPO), capture_output=True,
                               text=True, timeout=180)
        check_marker(build, "ANDROID_COMPANION_APK_PASS", "APK_BUILD")
        check("ephemeral_key=yes_not_for_distribution" in build.stdout,
              "EPHEMERAL_KEY_LABEL_MISSING")
        check("host_only=yes" in build.stdout, "HOST_ONLY_LABEL_MISSING")
        check("flavor=production" in build.stdout,
              "PRODUCTION_FLAVOR_LABEL_MISSING")
        ephemeral_cert = marker_cert_sha256(build)
        check(output.is_file() and output.stat().st_size > 0,
              "APK_OUTPUT_MISSING")
        check(sorted(path.name for path in outdir.iterdir()) == ["companion.apk"],
              "UNEXPECTED_OUTPUT_FILES")
        check(not any(outdir.glob("*.p12")) and not any(outdir.glob("pass")),
              "KEY_MATERIAL_IN_OUTPUT_DIR")
        output_stat = output.stat()
        production_sha = sha256_file(output)

        unpinned = run_tool("--payload", payload, "--output", output,
                            "--verify-only")
        check(unpinned.returncode != 0 and
              "VERIFY_REQUIRES_EXPECTED_CERT_SHA256" in unpinned.stdout,
              f"UNPINNED_VERIFY_ACCEPTED {unpinned.stdout[-500:]!r}")
        wrong_cert = run_tool("--payload", payload, "--output", output,
                              "--flavor", "production", "--verify-only",
                              "--expected-cert-sha256", "0" * 64)
        check(wrong_cert.returncode != 0 and
              "CERT_DIGEST_MISMATCH" in wrong_cert.stdout,
              f"WRONG_CERT_ACCEPTED {wrong_cert.stdout[-500:]!r}")

        verify = run_tool("--payload", payload, "--output", output,
                          "--flavor", "production", "--verify-only",
                          "--expected-cert-sha256", ephemeral_cert)
        check_marker(verify, "ANDROID_COMPANION_APK_VERIFY_PASS",
                     "APK_VERIFY_ONLY")
        check("tamper_rejected=yes" in verify.stdout,
              "VERIFY_TAMPER_LABEL_MISSING")
        check("cert_sha256=" + ephemeral_cert in verify.stdout,
              "VERIFY_CERT_LABEL_MISSING")
        after = output.stat()
        check((after.st_ino, after.st_mtime_ns, after.st_size) ==
              (output_stat.st_ino, output_stat.st_mtime_ns, output_stat.st_size),
              "VERIFY_ONLY_MODIFIED_OUTPUT")

        qa_out = tmp / "qa-out"
        qa_out.mkdir()
        qa_apk = qa_out / "companion-qa.apk"
        qa_build = run_tool("--payload", payload, "--output", qa_apk,
                            "--flavor", "qa", "--ephemeral-key")
        check_marker(qa_build, "ANDROID_COMPANION_APK_PASS", "QA_APK_BUILD")
        check("flavor=qa" in qa_build.stdout and
              "package=org.loa.companion.qa" in qa_build.stdout,
              f"QA_FLAVOR_LABEL_MISSING {qa_build.stdout[-500:]!r}")
        qa_cert = marker_cert_sha256(qa_build)
        check(qa_cert != ephemeral_cert, "QA_SIGNING_IDENTITY_NOT_DISTINCT")
        check(sorted(path.name for path in qa_out.iterdir()) ==
              ["companion-qa.apk"], "QA_OUTPUT_UNEXPECTED_FILES")
        omitted_flavor = run_tool(
            "--payload", payload, "--output", output, "--verify-only",
            "--expected-cert-sha256", ephemeral_cert)
        check(omitted_flavor.returncode != 0 and
              "VERIFY_REQUIRES_EXPECTED_FLAVOR" in omitted_flavor.stdout,
              f"OMITTED_VERIFY_FLAVOR_ACCEPTED "
              f"{omitted_flavor.stdout[-500:]!r}")
        qa_verify_wrong_flavor = run_tool(
            "--payload", payload, "--output", qa_apk, "--flavor", "production",
            "--verify-only", "--expected-cert-sha256", qa_cert)
        check(qa_verify_wrong_flavor.returncode != 0 and
              "ANDROID_COMPANION_APK_FAIL" in qa_verify_wrong_flavor.stdout,
              f"QA_VERIFY_ACCEPTED_AS_PRODUCTION "
              f"{qa_verify_wrong_flavor.stdout[-500:]!r}")
        prod_verify_as_qa = run_tool(
            "--payload", payload, "--output", output, "--flavor", "qa",
            "--verify-only", "--expected-cert-sha256", ephemeral_cert)
        check(prod_verify_as_qa.returncode != 0 and
              "ANDROID_COMPANION_APK_FAIL" in prod_verify_as_qa.stdout,
              f"PRODUCTION_VERIFY_ACCEPTED_AS_QA "
              f"{prod_verify_as_qa.stdout[-500:]!r}")
        qa_verify = run_tool(
            "--payload", payload, "--output", qa_apk, "--flavor", "qa",
            "--verify-only", "--expected-cert-sha256", qa_cert)
        check_marker(qa_verify, "ANDROID_COMPANION_APK_VERIFY_PASS",
                     "QA_APK_VERIFY")
        check("flavor=qa" in qa_verify.stdout and
              "package=org.loa.companion.qa" in qa_verify.stdout,
              "QA_VERIFY_LABEL_MISSING")
        check(sha256_file(output) == production_sha,
              "QA_BUILD_MODIFIED_PRODUCTION_APK")
        production_dex = apk_entry_bytes(output, "classes.dex")
        qa_dex = apk_entry_bytes(qa_apk, "classes.dex")
        check(production_dex != qa_dex, "QA_DEX_NOT_DISTINCT")
        check_stage_qa_unsigned(tmp, payload, qa_apk, qa_cert)
        production_rebuild = tmp / "companion-rebuild.apk"
        rebuild_proc = run_tool("--payload", payload, "--output",
                                production_rebuild, "--ephemeral-key")
        check_marker(rebuild_proc, "ANDROID_COMPANION_APK_PASS",
                     "PRODUCTION_REBUILD")
        check(apk_entry_bytes(production_rebuild, "classes.dex") ==
              production_dex, "PRODUCTION_DEX_CHANGED_AFTER_QA")
        check(apk_entry_bytes(qa_apk, "classes.dex") == qa_dex,
              "QA_DEX_CHANGED_AFTER_PRODUCTION_REBUILD")

        release_out = tmp / "release-out"
        release_out.mkdir()
        release_apk = release_out / "companion.apk"
        keystore, pass_file = make_test_keystore(
            tmp / "keys", secrets.token_hex(16))
        release_build = run_tool("--payload", payload, "--output", release_apk,
                                 "--keystore", keystore,
                                 "--ks-pass-file", pass_file,
                                 "--ks-alias", "release-fixture")
        check_marker(release_build, "ANDROID_COMPANION_APK_PASS",
                     "RELEASE_KEY_BUILD")
        check("keystore_supplied" in release_build.stdout,
              "RELEASE_KEY_LABEL_MISSING")
        check("ephemeral_key" not in release_build.stdout,
              "RELEASE_BUILD_EPHEMERAL_LABEL")
        release_cert = marker_cert_sha256(release_build)
        check(release_cert != ephemeral_cert, "DISTINCT_KEYS_SAME_CERT")
        check(sorted(path.name for path in release_out.iterdir()) ==
              ["companion.apk"], "RELEASE_OUTPUT_UNEXPECTED_FILES")
        release_verify = run_tool("--payload", payload, "--output", release_apk,
                                  "--flavor", "production", "--verify-only",
                                  "--expected-cert-sha256", release_cert)
        check_marker(release_verify, "ANDROID_COMPANION_APK_VERIFY_PASS",
                     "RELEASE_KEY_VERIFY")
        check("cert_sha256=" + release_cert in release_verify.stdout,
              "RELEASE_CERT_LABEL_MISSING")
        stable_sha = sha256_file(release_apk)
        stable_stat = release_apk.stat()
        wrong_pin = run_tool("--payload", payload, "--output", release_apk,
                             "--keystore", keystore,
                             "--ks-pass-file", pass_file,
                             "--ks-alias", "release-fixture",
                             "--expected-cert-sha256", "0" * 64)
        check(wrong_pin.returncode != 0 and
              "CERT_DIGEST_MISMATCH" in wrong_pin.stdout,
              f"WRONG_KEY_PIN_ACCEPTED {wrong_pin.stdout[-500:]!r}")
        check(sha256_file(release_apk) == stable_sha,
              "WRONG_KEY_PIN_CLOBBERED_OUTPUT")
        wrong_pass = tmp / "wrong.pass"
        write_private_file(wrong_pass, secrets.token_hex(16))
        wrong_key = run_tool("--payload", payload, "--output", release_apk,
                             "--keystore", keystore,
                             "--ks-pass-file", wrong_pass,
                             "--ks-alias", "release-fixture")
        check(wrong_key.returncode != 0 and
              "ANDROID_COMPANION_APK_FAIL" in wrong_key.stdout,
              f"WRONG_KEY_PASS_ACCEPTED {wrong_key.stdout[-500:]!r}")
        check(sha256_file(release_apk) == stable_sha,
              "FAILED_BUILD_CLOBBERED_OUTPUT")
        check((release_apk.stat().st_ino, release_apk.stat().st_mtime_ns) ==
              (stable_stat.st_ino, stable_stat.st_mtime_ns),
              "FAILED_BUILD_CHANGED_OUTPUT_METADATA")
        check(sorted(path.name for path in release_out.iterdir()) ==
              ["companion.apk"], "FAILED_BUILD_LEFT_ARTIFACTS")
        check(not list(release_out.glob(".companion-apk-*")),
              "RELEASE_WORKDIR_LEAKED")

        world_readable_pass = tmp / "world.pass"
        write_private_file(world_readable_pass, secrets.token_hex(16))
        os.chmod(world_readable_pass, 0o644)
        bad_mode = run_tool("--payload", payload, "--output", release_apk,
                            "--keystore", keystore,
                            "--ks-pass-file", world_readable_pass,
                            "--ks-alias", "release-fixture")
        check(bad_mode.returncode != 0 and
              "KS_PASS_FILE_PERMISSIONS" in bad_mode.stdout,
              f"INSECURE_PASS_FILE_ACCEPTED {bad_mode.stdout[-500:]!r}")

        tampered = tmp / "tampered.apk"
        shutil.copy2(output, tampered)
        remove = subprocess.run(["zip", "-qd", str(tampered), "classes.dex"],
                                capture_output=True, text=True, timeout=60)
        check(remove.returncode == 0, "TAMPER_FIXTURE_FAILED")
        rejected = run_tool("--payload", payload, "--output", tampered,
                            "--flavor", "production", "--verify-only",
                            "--expected-cert-sha256", ephemeral_cert)
        check(rejected.returncode != 0 and
              "ANDROID_COMPANION_APK_FAIL" in rejected.stdout,
              f"TAMPERED_APK_ACCEPTED {rejected.stdout[-500:]!r}")

        asset_tampered = tmp / "asset-tampered.apk"
        with zipfile.ZipFile(output) as source_zip, \
                zipfile.ZipFile(asset_tampered, "w") as dest_zip:
            for entry in source_zip.infolist():
                data = source_zip.read(entry.filename)
                if entry.filename == "assets/runtime/manifest.json":
                    data += b" "
                dest_zip.writestr(entry, data)
        rejected_asset = run_tool(
            "--payload", payload, "--output", asset_tampered,
            "--flavor", "production", "--verify-only",
            "--expected-cert-sha256", ephemeral_cert)
        check(rejected_asset.returncode != 0 and
              "ANDROID_COMPANION_APK_FAIL" in rejected_asset.stdout,
              f"TAMPERED_ASSET_ACCEPTED {rejected_asset.stdout[-500:]!r}")
        check_icon_substitution(tmp, payload, output)
        check(not list(outdir.glob(".companion-apk-*")),
              "WORKDIR_LEAKED")

    tmp_keys_after = set(Path("/tmp").glob("companion-keys.*"))
    check(tmp_keys_after == tmp_keys_before, "EPHEMERAL_KEY_DIR_LEAKED")
    print("ANDROID_COMPANION_APK_CHECK_PASS host_only=yes signed=yes "
          "tamper_rejected=yes ephemeral_and_supplied_keys_tested=yes "
          "qa_flavor=yes stage_qa_flavor=yes unsigned_output=yes "
          "isolated_identity=yes same_file_twice=yes")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except CheckFailure as exc:
        print(f"ANDROID_COMPANION_APK_CHECK_FAIL: {exc}")
        sys.exit(1)
    except Exception as exc:
        print(f"ANDROID_COMPANION_APK_CHECK_FAIL: {type(exc).__name__}: {exc}")
        sys.exit(1)
