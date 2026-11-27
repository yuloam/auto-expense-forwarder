"""Audit v2.1 artifact security and certificate parity without using live configuration."""
import argparse
import hashlib
import json
from pathlib import Path
import re
from zipfile import ZipFile

from audit_apks import inspect, manifest, PERMISSIONS
from audit_webhook_apks import aapt_permissions, version_and_launcher, LIBRARY_MARKERS, MAIL_FILES
from run_webhook_e2e import fingerprint, PROJECT


def contrast(foreground, background):
    def luminance(rgb):
        channels = [int(rgb[position:position + 2], 16) / 255 for position in (0, 2, 4)]
        linear = [c / 12.92 if c <= 0.04045 else ((c + 0.055) / 1.055) ** 2.4 for c in channels]
        return sum(c * factor for c, factor in zip(linear, (0.2126, 0.7152, 0.0722)))

    dark, light = sorted((luminance(foreground), luminance(background)))
    return (light + .05) / (dark + .05)


def palette_ratios(source_dir):
    style = (source_dir / "ui/ExpenseStyle.kt").read_text(encoding="utf-8")
    result = {}
    for theme in ("light", "dark"):
        block = style.split(f"{theme}ColorScheme(", 1)[1].split("\n)", 1)[0]
        colors = dict(re.findall(r"(\w+) = Color\(0xFF([A-Fa-f0-9]{6})\)", block))
        for name in re.findall(r"(\w+) = Color\.White", block):
            colors[name] = "FFFFFF"
        pairs = [
            ("onSurface", "surface"), ("onSurfaceVariant", "surfaceVariant"),
            ("onPrimaryContainer", "primaryContainer"), ("onTertiaryContainer", "tertiaryContainer"),
            ("onErrorContainer", "errorContainer"), ("onPrimary", "onPrimaryContainer"),
        ]
        ratios = {f"{a}/{b}": contrast(colors[a], colors[b]) for a, b in pairs}
        assert min(ratios.values()) >= 4.5, theme
        result[theme] = {pair: round(ratio, 2) for pair, ratio in ratios.items()}
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--aapt", type=Path, required=True)
    parser.add_argument("--apksigner", type=Path, required=True)
    parser.add_argument("--dependencies", type=Path, required=True)
    parser.add_argument("--evidence", type=Path, required=True)
    args = parser.parse_args()
    build = PROJECT / "android/app/build"
    apks = [PROJECT / f"releases/auto-expense-v{version}-debug.apk" for version in ("1.0", "2.0", "2.1")]
    release = build / "outputs/apk/release/app-release-unsigned.apk"
    debug = build / "outputs/apk/debug/app-debug.apk"
    assert apks[-1].read_bytes() == debug.read_bytes()
    certs = [fingerprint(args.apksigner, apk) for apk in apks]
    assert len(set(certs)) == 1
    assert all(aapt_permissions(args.aapt, apk) == PERMISSIONS for apk in (*apks, release))
    for apk, version in zip(apks, ("1.0", "2.0", "2.1")):
        assert version_and_launcher(args.aapt, apk) == (str(apks.index(apk) + 1), version)
    assert version_and_launcher(args.aapt, release) == ("3", "2.1")
    deps = args.dependencies.read_text(encoding="utf-8-sig", errors="replace")
    assert "BUILD SUCCESSFUL" in deps
    for flavor in ("debug", "release"):
        assert flavor + "RuntimeClasspath" in deps
    assert not re.search(r"angus|jakarta\.mail|jakarta\.activation", deps, re.I)

    source_dir = PROJECT / "android/app/src/main/java/io/openbot/autoexpense"
    sources = "\n".join(p.read_text(encoding="utf-8") for p in source_dir.rglob("*.kt"))
    assert "FLAG_SECURE" in sources and "PRAGMA secure_delete=ON" in sources
    assert "connection.instanceFollowRedirects = false" in sources
    assert "url.openConnection(Proxy.NO_PROXY)" in sources and "else url.openConnection()" in sources
    assert "AndroidKeyStore" in sources and "AES/GCM/NoPadding" in sources
    assert not re.search(r"https?://[a-z0-9.-]+\.[a-z]{2,}[/\" ]|whsec_[A-Za-z0-9_-]{8,}", sources, re.I)
    result = {
        "debug_apk_sha256": hashlib.sha256(debug.read_bytes()).hexdigest(),
        "signing_certificate_sha256_all_debug_versions": certs[0],
        "debug_apk_bytes": debug.stat().st_size,
        "permission_parity": True,
        "palette_text_contrast": palette_ratios(source_dir),
        "flag_secure_release": True,
        "secure_delete": True,
        "mail_activation_dependencies": 0,
        "production_url_or_bearer_literal_matches_in_kt": 0,
    }
    for variant, apk in (("debug", debug), ("release", release)):
        merged = next((build / "intermediates/merged_manifest" / variant).rglob("AndroidManifest.xml"))
        result[variant] = inspect(args.aapt, apk, merged, variant == "debug")
        tree = manifest(args.aapt, apk)
        assert "android:excludeFromRecents" not in tree
        assert "SystemForegroundService" not in tree and "WAKE_LOCK" not in tree
        assert ("android:networkSecurityConfig" in tree) == (variant == "debug")
        with ZipFile(apk) as archive:
            assert not set(MAIL_FILES).intersection(archive.namelist())
            dex = b"".join(archive.read(name) for name in archive.namelist() if name.endswith(".dex"))
            assert all(marker not in dex for marker in LIBRARY_MARKERS)
    args.evidence.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print("Passed v2.1 APK audit")


if __name__ == "__main__":
    main()
