#!/usr/bin/env python3
"""Unified release/CI artifact verifier for UvU-Player APKs and Google Play AABs."""

from __future__ import annotations

import argparse
import glob
import hashlib
import os
import shutil
import struct
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

ANDROID_NS = "{http://schemas.android.com/apk/res/android}"

REQUIRED_COMMON_SEEDS = [
    "io.github.beingnoability.uvuplayer.core.nativebridge.UvuFfmpegAudioBridge",
    "io.github.beingnoability.uvuplayer.core.nativebridge.UvuLibAssBridge",
    "io.github.beingnoability.uvuplayer.core.nativebridge.UvuDoviBridge",
    "io.github.beingnoability.uvuplayer.core.media3.UvuFfmpegAudioRenderer",
    "io.github.beingnoability.uvuplayer.core.player.MpvPlayerEngine$MpvEventBridge",
    "io.github.beingnoability.uvuplayer.core.player.MpvPlayerEngine$MpvEventBridge: void eventEndFile(int,int)",
    "io.github.beingnoability.uvuplayer.core.player.MpvPlayerEngine$MpvLogBridge",
    "dev.jdtech.mpv.MPVLib",
    "dev.jdtech.mpv.MPVLib: int requestLogMessages(java.lang.String)",
]

FULL_EXTENSION_SEEDS = [
    "io.github.beingnoability.uvuplayer.ext.danmaku.android.DanmakuPlayerExtension",
    "io.github.beingnoability.uvuplayer.ext.comment.android.CommentPlayerExtension",
    "io.github.beingnoability.uvuplayer.source.dandanplay.DandanplayDanmakuSourceFactory",
    "io.github.beingnoability.uvuplayer.source.bangumi.BangumiCommentSourceFactory",
]

PLAY_FORBIDDEN_DEX_MARKERS = [
    b"DanmakuPlayerExtension",
    b"DanmakuPayloadCache",
    b"DanmakuTimelineDensity",
    b"CommentPlayerExtension",
    b"DandanplayDanmakuSource",
    b"BangumiCommentSource",
    b"BuiltinDandanGatewayConfig",
    b"BuiltinBangumiGatewayConfig",
    b"cfdanban",
    b"ko-fi.com",
    b"afdian.com",
]


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def verify_manifest(manifest_path: Path, variant: str) -> list[str]:
    errors: list[str] = []
    if not manifest_path.is_file():
        return [f"Missing merged manifest: {manifest_path}"]

    tree = ET.parse(manifest_path)
    root = tree.getroot()
    pkg = root.attrib.get("package", "")
    expected_pkg = (
        "io.github.beingnoability.uvuplayer"
        if variant == "play"
        else "io.github.beingnoability.uvuplayer.github"
    )
    if pkg != expected_pkg:
        errors.append(f"Manifest package mismatch: expected '{expected_pkg}', got '{pkg}'")

    app = root.find("application")
    if app is None:
        errors.append("Manifest missing <application>")
    else:
        if app.attrib.get(f"{ANDROID_NS}allowBackup") != "false":
            errors.append("Manifest <application> must set android:allowBackup=\"false\"")
        if app.attrib.get(f"{ANDROID_NS}fullBackupContent") != "false":
            errors.append("Manifest <application> must set android:fullBackupContent=\"false\"")
        if app.attrib.get(f"{ANDROID_NS}dataExtractionRules") != "@xml/data_extraction_rules":
            errors.append("Manifest <application> must set android:dataExtractionRules=\"@xml/data_extraction_rules\"")

    perms = {
        el.attrib.get(f"{ANDROID_NS}name", "")
        for el in root.findall("uses-permission")
    }
    if "android.permission.MANAGE_EXTERNAL_STORAGE" in perms:
        errors.append("Forbidden permission android.permission.MANAGE_EXTERNAL_STORAGE present in manifest")
    if variant == "play":
        for forbidden_perm in (
            "android.permission.READ_MEDIA_VIDEO",
            "android.permission.READ_MEDIA_IMAGES",
        ):
            if forbidden_perm in perms:
                errors.append(f"Play manifest must not contain {forbidden_perm}")

    has_leanback = False
    for elem in root.iter():
        for attr_name in elem.attrib:
            if attr_name in (f"{ANDROID_NS}pathAdvancedPattern", f"{ANDROID_NS}pathSuffix"):
                errors.append(f"Forbidden API 31+ manifest attribute {attr_name} on <{elem.tag}>")

    for intent_filter in root.iter("intent-filter"):
        categories = {
            c.attrib.get(f"{ANDROID_NS}name", "")
            for c in intent_filter.findall("category")
        }
        if "android.intent.category.LEANBACK_LAUNCHER" in categories:
            has_leanback = True
        if "android.intent.category.BROWSABLE" in categories:
            schemes = [
                d.attrib.get(f"{ANDROID_NS}scheme")
                for d in intent_filter.findall("data")
                if f"{ANDROID_NS}scheme" in d.attrib
            ]
            if not schemes:
                errors.append("BROWSABLE intent-filter must declare explicit http/https scheme")
            for scheme in schemes:
                if scheme not in ("http", "https"):
                    errors.append(f"BROWSABLE intent-filter has forbidden scheme '{scheme}' (only http/https allowed)")

    if variant == "play" and not has_leanback:
        errors.append("Play manifest missing android.intent.category.LEANBACK_LAUNCHER")

    return errors


def verify_seeds(seeds_path: Path, variant: str) -> list[str]:
    errors: list[str] = []
    if not seeds_path.is_file():
        return [f"Missing R8 seeds file: {seeds_path}"]
    text = seeds_path.read_text(encoding="utf-8")
    for sym in REQUIRED_COMMON_SEEDS:
        if sym not in text:
            errors.append(f"Missing required R8 seed: {sym}")
    if variant == "full":
        for sym in FULL_EXTENSION_SEEDS:
            if sym not in text:
                errors.append(f"Missing required full-variant R8 seed: {sym}")
    else:
        for sym in FULL_EXTENSION_SEEDS:
            simple = sym.rsplit(".", 1)[-1]
            if simple in text:
                errors.append(f"Forbidden extension seed '{simple}' found in {variant} seeds.txt")
    return errors


def check_elf_16k_alignment(data: bytes, member_name: str) -> list[str]:
    if len(data) < 64 or data[:4] != b"\x7fELF":
        return [f"{member_name}: invalid ELF header"]
    if data[4] != 2:
        return [f"{member_name}: expected 64-bit ELF in arm64-v8a"]
    e_phoff = struct.unpack_from("<Q", data, 32)[0]
    e_phentsize, e_phnum = struct.unpack_from("<HH", data, 54)
    errors: list[str] = []
    pt_load_count = 0
    for i in range(e_phnum):
        off = e_phoff + i * e_phentsize
        if off + 56 > len(data):
            errors.append(f"{member_name}: truncated ELF program header {i}")
            break
        p_type = struct.unpack_from("<I", data, off)[0]
        if p_type == 1:  # PT_LOAD
            pt_load_count += 1
            p_align = struct.unpack_from("<Q", data, off + 48)[0]
            if p_align < 0x4000 or (p_align % 0x4000) != 0:
                errors.append(f"{member_name}: PT_LOAD[{i}] p_align={hex(p_align)} is not 16 KB aligned")
    if pt_load_count == 0:
        errors.append(f"{member_name}: zero PT_LOAD segments")
    return errors


def find_apksigner() -> str | None:
    on_path = shutil.which("apksigner")
    if on_path:
        return on_path
    sdk_roots = [
        os.environ.get("ANDROID_HOME"),
        os.environ.get("ANDROID_SDK_ROOT"),
        "/opt/android-sdk",
        str(Path.home() / "Android/Sdk"),
    ]
    candidates: list[str] = []
    for root in sdk_roots:
        if not root:
            continue
        candidates.extend(glob.glob(os.path.join(root, "build-tools", "*", "apksigner")))
    return sorted(candidates)[-1] if candidates else None


def verify_signature(artifact_path: Path, mode: str) -> list[str]:
    errors: list[str] = []
    suffix = artifact_path.suffix.lower()
    if suffix == ".apk":
        apksigner = find_apksigner()
        if not apksigner:
            return ["apksigner not found on PATH or ANDROID_HOME/build-tools"]
        proc = subprocess.run(
            [apksigner, "verify", "--print-certs", str(artifact_path)],
            capture_output=True,
            text=True,
            check=False,
        )
        out = (proc.stdout or "") + "\n" + (proc.stderr or "")
        if proc.returncode != 0:
            errors.append(f"apksigner verification failed for {artifact_path.name}: {out.strip()}")
            return errors
    elif suffix == ".aab":
        jarsigner = shutil.which("jarsigner")
        if not jarsigner:
            java_home = os.environ.get("JAVA_HOME") or str(Path.home() / ".local/jdk21")
            cand = Path(java_home) / "bin" / "jarsigner"
            jarsigner = str(cand) if cand.is_file() else None
        if not jarsigner:
            return ["jarsigner not found on PATH or JAVA_HOME/bin"]
        proc = subprocess.run(
            [
                jarsigner,
                "-J-Duser.language=en",
                "-J-Duser.country=US",
                "-verify",
                "-verbose",
                "-certs",
                str(artifact_path),
            ],
            capture_output=True,
            text=True,
            check=False,
        )
        out = (proc.stdout or "") + "\n" + (proc.stderr or "")
        if proc.returncode != 0 or "jar verified." not in out:
            errors.append(f"jarsigner verification failed for {artifact_path.name}: {out.strip()[:400]}")
            return errors
    else:
        return [f"Unsupported artifact extension: {artifact_path}"]

    if mode == "release" and "cn=android debug" in out.lower():
        errors.append(
            f"RELEASE SIGNING VIOLATION: {artifact_path.name} is signed with 'CN=Android Debug' certificate!"
        )
    return errors


def verify_archive(artifact_path: Path, variant: str) -> list[str]:
    errors: list[str] = []
    if not artifact_path.is_file():
        return [f"Missing artifact: {artifact_path}"]

    is_aab = artifact_path.suffix.lower() == ".aab"
    with zipfile.ZipFile(artifact_path) as zf:
        names = zf.namelist()
        so_members = sorted(n for n in names if n.endswith(".so"))
        if is_aab:
            abis = sorted({n.split("/")[2] for n in so_members if n.startswith("base/lib/") and len(n.split("/")) >= 4})
            if variant == "play" and abis != ["arm64-v8a", "armeabi-v7a"]:
                errors.append(f"Play AAB ABI set must be ['arm64-v8a', 'armeabi-v7a'], got {abis}")
            if variant == "play":
                has_symbols = any(
                    n.startswith("BUNDLE-METADATA/com.android.tools.build.debugsymbols/")
                    for n in names
                )
                if not has_symbols:
                    errors.append("Play AAB missing BUNDLE-METADATA/com.android.tools.build.debugsymbols/")

        arm64_sos = [n for n in so_members if "/arm64-v8a/" in n]
        if (is_aab or "arm64-v8a" in artifact_path.name) and not arm64_sos:
            errors.append(f"{artifact_path.name}: missing arm64-v8a native libraries")
        for member in arm64_sos:
            errors.extend(check_elf_16k_alignment(zf.read(member), member))

        if variant == "play":
            dex_members = [n for n in names if n.endswith(".dex")]
            if not dex_members:
                errors.append(f"{artifact_path.name}: no .dex files found")
            for dex in dex_members:
                raw = zf.read(dex)
                for marker in PLAY_FORBIDDEN_DEX_MARKERS:
                    if marker in raw:
                        errors.append(f"Forbidden Play DEX marker {marker.decode('ascii')} found in {dex}")

    return errors


def main() -> int:
    parser = argparse.ArgumentParser(description="Verify UvU-Player APK / Play AAB release artifacts.")
    parser.add_argument("--variant", required=True, choices=["full", "pure", "play"])
    parser.add_argument("--mode", required=True, choices=["ci-preview", "release"])
    parser.add_argument("--artifact", required=True, action="append", help="Path to APK or AAB (repeatable)")
    parser.add_argument("--seeds", required=True, help="Path to R8 seeds.txt")
    parser.add_argument("--manifest", required=True, help="Path to merged AndroidManifest.xml")
    args = parser.parse_args()

    errors: list[str] = []
    errors.extend(verify_manifest(Path(args.manifest), args.variant))
    errors.extend(verify_seeds(Path(args.seeds), args.variant))

    digests: list[tuple[str, str, int]] = []
    for art_str in args.artifact:
        art = Path(art_str)
        errors.extend(verify_archive(art, args.variant))
        if art.is_file():
            errors.extend(verify_signature(art, args.mode))
            digests.append((art.name, sha256_file(art), art.stat().st_size))

    if errors:
        print(f"ARTIFACT VERIFICATION FAILED ({args.variant}, mode={args.mode}):", file=sys.stderr)
        for err in errors:
            print(f"  - {err}", file=sys.stderr)
        return 1

    print(f"OK: Verified {args.variant} artifacts (mode={args.mode}):")
    for name, digest, size in digests:
        print(f"  {digest}  {name} ({size / (1024 * 1024):.2f} MiB)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
