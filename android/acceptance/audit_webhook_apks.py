"""Compare v2.0 Webhook APK security and footprint with the original v1.0 APK."""
from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
from zipfile import ZipFile

from audit_apks import inspect, manifest, PERMISSIONS
from run_webhook_e2e import fingerprint, PROJECT

LIBRARY_MARKERS = (b"Lorg/eclipse/angus/", b"Ljakarta/mail/", b"Ljakarta/activation/")
MAIL_FILES = ("META-INF/mailcap", "META-INF/mailcap.default", "META-INF/javamail.providers")


def aapt_permissions(aapt: Path, apk: Path) -> set[str]:
    output = subprocess.check_output([str(aapt), "dump", "permissions", str(apk)], encoding="utf-8")
    return set(re.findall(r"uses-permission:\s+name='([^']+)'", output))


def version_and_launcher(aapt: Path, apk: Path) -> tuple[str, str]:
    output = subprocess.check_output([str(aapt), "dump", "badging", str(apk)], encoding="utf-8")
    package = re.search(r"(?m)^package: name='io.openbot.autoexpense' versionCode='(\d+)' versionName='([^']+)'", output)
    assert package and "launchable-activity: name='io.openbot.autoexpense.MainActivity'" in output
    return package[1], package[2]


def inspect_webhook(aapt: Path, apk: Path, merged: Path, debug: bool) -> dict:
    result = inspect(aapt, apk, merged, debug)
    tree = manifest(aapt, apk)
    assert "android:excludeFromRecents" not in tree
    assert "android:usesCleartextTraffic" in tree
    assert ("android:networkSecurityConfig" in tree) == debug
    assert "android.permission.WAKE_LOCK" not in tree and "FOREGROUND_SERVICE" not in tree
    with ZipFile(apk) as archive:
        assert not set(MAIL_FILES).intersection(archive.namelist())
        dex = b"".join(archive.read(name) for name in archive.namelist() if name.endswith(".dex"))
        assert all(marker not in dex for marker in LIBRARY_MARKERS)
        assert b"Lio/openbot/autoexpense/webhook/WebhookClient;" in dex
        assert b"webhook_secret_encrypted" in dex
    assert version_and_launcher(aapt, apk) == ("2", "2.0")
    return result | {"manifest_cleartext_disabled": True, "debug_loopback_override": debug,
                     "static_hide_from_recents": False, "launcher_exported": True,
                     "mail_activation_dex_markers_or_resources": 0}


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--aapt", type=Path, required=True)
    parser.add_argument("--apksigner", type=Path, required=True)
    parser.add_argument("--dependencies", type=Path, required=True)
    parser.add_argument("--evidence", type=Path, required=True)
    args = parser.parse_args()

    v1 = PROJECT / "releases/auto-expense-v1.0-debug.apk"
    build = PROJECT / "android/app/build"
    debug = build / "outputs/apk/debug/app-debug.apk"
    release = build / "outputs/apk/release/app-release-unsigned.apk"
    assert version_and_launcher(args.aapt, v1) == ("1", "1.0")
    assert aapt_permissions(args.aapt, v1) == aapt_permissions(args.aapt, debug) == aapt_permissions(args.aapt, release) == PERMISSIONS
    original_signer = fingerprint(args.apksigner, v1)
    assert fingerprint(args.apksigner, debug) == original_signer
    dependencies = args.dependencies.read_text(encoding="utf-8-sig", errors="replace")
    assert "BUILD SUCCESSFUL" in dependencies and "debugRuntimeClasspath" in dependencies
    assert not re.search(r"angus|jakarta\.mail|jakarta\.activation", dependencies, re.I)
    before, after = v1.stat().st_size, debug.stat().st_size
    assert after < before
    evidence = {
        "AC-BUILD-01": {"v1_debug_apk_bytes": before, "v2_debug_apk_bytes": after,
                        "bytes_saved": before - after, "percent_smaller": round(100 * (before - after) / before, 2),
                        "mail_activation_dependencies": 0,
                        "v1_debug_apk_sha256": hashlib.sha256(v1.read_bytes()).hexdigest(),
                        "signing_certificate_sha256_both_versions": original_signer},
        "AC-SEC-01": {"exact_runtime_permissions_equal_v1": True},
    }
    for variant, apk in (("debug", debug), ("release", release)):
        merged = next((build / "intermediates/merged_manifest" / variant).rglob("AndroidManifest.xml"))
        evidence[variant] = inspect_webhook(args.aapt, apk, merged, variant == "debug")
    args.evidence.parent.mkdir(parents=True, exist_ok=True)
    args.evidence.write_text(json.dumps(evidence, indent=2) + "\n", encoding="utf-8")
    print(f"Static APK checks passed. Removed {before - after:,} bytes.")


if __name__ == "__main__":
    main()
