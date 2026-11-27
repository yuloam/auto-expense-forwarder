"""Check the built APKs against the manifest, backup, and Debug/Release boundary."""
from __future__ import annotations

import argparse
import hashlib
import json
import re
from pathlib import Path
import subprocess
from zipfile import ZipFile
import xml.etree.ElementTree as ET

ANDROID = "{http://schemas.android.com/apk/res/android}"
PERMISSIONS = {
    "android.permission." + name for name in (
        "INTERNET", "ACCESS_NETWORK_STATE", "READ_SMS", "RECEIVE_SMS",
        "REQUEST_IGNORE_BATTERY_OPTIMIZATIONS", "POST_NOTIFICATIONS", "RECEIVE_BOOT_COMPLETED",
    )
}
DEBUG_RECEIVER = "io.openbot.autoexpense.debug.DebugNotificationReceiver"
LISTENER = "io.openbot.autoexpense.capture.ExpenseNotificationListener"
DUMP_CLASS = b"Lio/openbot/autoexpense/debug/DebugNotificationReceiver;"
DUMP_ACTION = b"io.openbot.autoexpense.debug.INJECT_NOTIFICATION"
SDK_MARKERS = (
    b"Lcom/google/android/gms/ads/", b"Lcom/google/firebase/analytics/",
    b"Lcom/google/firebase/crashlytics/", b"Lcom/facebook/appevents/",
    b"Lcom/adjust/sdk/", b"Lcom/appsflyer/", b"Lcom/tencent/bugly/",
)


def manifest(aapt: Path, apk: Path) -> str:
    return subprocess.check_output(
        [str(aapt), "dump", "xmltree", str(apk), "AndroidManifest.xml"], encoding="utf-8"
    )


def inspect(aapt: Path, apk: Path, manifest_path: Path, debug: bool) -> dict:
    root = ET.parse(manifest_path).getroot()
    permissions = {value.attrib[ANDROID + "name"] for value in root.findall("uses-permission")}
    assert permissions == PERMISSIONS, sorted(permissions ^ PERMISSIONS)
    app = root.find("application")
    assert app is not None
    assert app.get(ANDROID + "allowBackup") == "false"
    assert app.get(ANDROID + "dataExtractionRules") == "@xml/data_extraction_rules"
    assert app.get(ANDROID + "fullBackupContent") == "@xml/backup_rules"
    assert app.get(ANDROID + "usesCleartextTraffic") == "false"
    listener = next(service for service in app.findall("service") if service.get(ANDROID + "name") == LISTENER)
    assert listener.get(ANDROID + "permission") == "android.permission.BIND_NOTIFICATION_LISTENER_SERVICE"
    receiver = next((r for r in app.findall("receiver") if r.get(ANDROID + "name") == DEBUG_RECEIVER), None)
    assert (receiver is not None) == debug
    if debug:
        assert receiver.get(ANDROID + "permission") == "android.permission.DUMP"
    packed = manifest(aapt, apk)
    assert ('"' + DEBUG_RECEIVER + '"' in packed) == debug
    assert re.search(r"android:allowBackup\([^)]*\)=\(type 0x12\)0x0", packed)
    assert "android:dataExtractionRules" in packed
    aapt2 = aapt.with_name(aapt.name.replace("aapt", "aapt2", 1))
    resources = subprocess.check_output([str(aapt2), "dump", "resources", str(apk)], encoding="utf-8")
    for name, domains in (("data_extraction_rules", 10), ("backup_rules", 5)):
        declaration = re.search(rf"xml/{name}\s+\(\) \(file\) (res/\S+) type=XML", resources)
        assert declaration, f"Missing packaged {name}"
        path = declaration.group(1)
        rules = subprocess.check_output(
            [str(aapt2), "dump", "xmltree", str(apk), "--file", path], encoding="utf-8"
        )
        assert len(re.findall(r"E: exclude\b", rules)) == domains
        assert all(domain in rules for domain in ('root', 'file', 'database', 'sharedpref', 'external'))
    assert 'FOREGROUND_SERVICE_DATA_SYNC' not in packed
    with ZipFile(apk) as archive:
        dex = b"".join(archive.read(name) for name in archive.namelist() if name.endswith(".dex"))
        assert all(marker not in dex for marker in SDK_MARKERS)
    assert (DUMP_CLASS in dex) == debug and (DUMP_ACTION in dex) == debug
    return {
        "apk_sha256": hashlib.sha256(apk.read_bytes()).hexdigest(),
        "requested_permissions": sorted(permissions),
        "backup_disabled": True,
        "data_extraction_rules": True,
        "debug_injection_entry": debug,
        "debug_injection_shell_permission": debug,
        "forbidden_sdk_markers_found": 0,
    }


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--aapt", type=Path, required=True)
    parser.add_argument("--evidence", type=Path, required=True)
    args = parser.parse_args()
    build = Path(__file__).resolve().parents[1] / "app" / "build"
    evidence = {}
    for variant, debug in (("debug", True), ("release", False)):
        apk_name = "app-debug.apk" if debug else "app-release-unsigned.apk"
        apk = build / "outputs" / "apk" / variant / apk_name
        merged = build / "intermediates" / "merged_manifest" / variant
        manifest_path = next(merged.rglob("AndroidManifest.xml"))
        evidence[variant] = inspect(args.aapt, apk, manifest_path, debug)
    args.evidence.parent.mkdir(parents=True, exist_ok=True)
    args.evidence.write_text(json.dumps(evidence, indent=2) + "\n", encoding="utf-8")
    print("Debug and Release manifest, APK, and DEX inspection passed.")


if __name__ == "__main__":
    main()
