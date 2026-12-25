#!/usr/bin/env python3
"""
UvU-Player persistent Android & Android TV real-device ADB debugging CLI.
Pure Python 3 stdlib, never bundled into any APK.

Design guardrails:
- NEVER hardcode real device IPs, SMB/WebDAV hosts, or credentials in this script.
  Pass `--dev <serial>` or set local environment variables `UVU_ADB_PHONE` / `UVU_ADB_TV`
  to use `--dev phone` / `--dev tv`.
- NEVER runs `pm clear` or `KEYCODE_SLEEP` (preserves user media sources and keeps devices awake).
- Separates Pass 1 pure quantitative measurement (`probe-perf`) from Pass 2 visual capture (`record`/`shot`).
"""

import argparse
import os
import re
import shlex
import subprocess
import sys
import tempfile
import time
import xml.etree.ElementTree as ET
from pathlib import Path

PKG_ALIASES = {
    "debug": "io.github.beingnoability.uvuplayer.github.debug",
    "play-debug": "io.github.beingnoability.uvuplayer.debug",
    "github": "io.github.beingnoability.uvuplayer.github",
    "play": "io.github.beingnoability.uvuplayer",
}
DEFAULT_PKG = os.environ.get("UVU_PKG", PKG_ALIASES["debug"])
MAIN_ACTIVITY_CLASS = "io.github.beingnoability.uvuplayer.app.MainActivity"
DIAG_TAG = "UvUDiag"


def resolve_pkg(pkg_arg: str | None = None, apk_path: Path | None = None) -> str:
    if pkg_arg:
        raw = pkg_arg.strip()
        return PKG_ALIASES.get(raw.lower(), raw)
    if apk_path is not None:
        name = apk_path.name.lower()
        is_debug = "-debug" in name
        if "-play-" in name:
            return PKG_ALIASES["play-debug" if is_debug else "play"]
        if "-full-" in name or "-pure-" in name:
            return PKG_ALIASES["debug" if is_debug else "github"]
    raw = DEFAULT_PKG.strip()
    return PKG_ALIASES.get(raw.lower(), raw)


def main_activity_component(pkg: str) -> str:
    return f"{pkg}/{MAIN_ACTIVITY_CLASS}"

KEY_MAP = {
    "up": "KEYCODE_DPAD_UP",
    "down": "KEYCODE_DPAD_DOWN",
    "left": "KEYCODE_DPAD_LEFT",
    "right": "KEYCODE_DPAD_RIGHT",
    "center": "KEYCODE_DPAD_CENTER",
    "ok": "KEYCODE_DPAD_CENTER",
    "enter": "KEYCODE_ENTER",
    "back": "KEYCODE_BACK",
    "home": "KEYCODE_HOME",
    "menu": "KEYCODE_MENU",
    "playpause": "KEYCODE_MEDIA_PLAY_PAUSE",
}


def resolve_dev(dev: str) -> str:
    low = dev.strip().lower()
    if low == "phone":
        val = os.environ.get("UVU_ADB_PHONE", "").strip()
        if not val:
            sys.exit("Error: set UVU_ADB_PHONE env var or pass explicit --dev <serial>")
        return val
    if low == "tv":
        val = os.environ.get("UVU_ADB_TV", "").strip()
        if not val:
            sys.exit("Error: set UVU_ADB_TV env var or pass explicit --dev <serial>")
        return val
    return dev.strip()


def adb(dev: str, *args: str, check: bool = True, binary: bool = False, timeout: float = 30.0):
    cmd = ["adb", "-s", dev, *args]
    res = subprocess.run(cmd, capture_output=True, text=not binary, timeout=timeout)
    if check and res.returncode != 0:
        err = res.stderr if not binary else res.stderr.decode("utf-8", errors="replace")
        sys.exit(f"adb failed ({res.returncode}): {' '.join(cmd)}\n{err.strip()}")
    return res


def get_pid(dev: str, pkg: str) -> str:
    res = adb(dev, "shell", "pidof", pkg, check=False)
    return res.stdout.strip().split()[0] if res.stdout.strip() else ""


def dump_ui_xml(dev: str) -> ET.Element:
    adb(dev, "shell", "uiautomator", "dump", "/sdcard/_uvu_ui.xml", timeout=20.0)
    try:
        res = adb(dev, "exec-out", "cat", "/sdcard/_uvu_ui.xml", timeout=15.0)
    finally:
        adb(dev, "shell", "rm", "-f", "/sdcard/_uvu_ui.xml", check=False)
    xml_text = res.stdout
    start = xml_text.find("<?xml")
    if start > 0:
        xml_text = xml_text[start:]
    return ET.fromstring(xml_text)


def parse_bounds(bounds: str):
    m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", bounds or "")
    if not m:
        return None
    x1, y1, x2, y2 = map(int, m.groups())
    return x1, y1, x2, y2, (x1 + x2) // 2, (y1 + y2) // 2


def collect_nodes(root: ET.Element):
    nodes = []
    for n in root.iter("node"):
        text = n.attrib.get("text", "").strip()
        desc = n.attrib.get("content-desc", "").strip()
        focused = n.attrib.get("focused") == "true"
        clickable = n.attrib.get("clickable") == "true"
        b = parse_bounds(n.attrib.get("bounds", ""))
        if text or desc or focused:
            nodes.append({
                "text": text,
                "desc": desc,
                "focused": focused,
                "clickable": clickable,
                "bounds": n.attrib.get("bounds", ""),
                "center": (b[4], b[5]) if b else None,
            })
    return nodes


def cmd_diag(args):
    dev = resolve_dev(args.dev)
    level = "DEBUG" if args.mode == "on" else "WARN"
    adb(dev, "shell", "setprop", f"log.tag.{DIAG_TAG}", level)
    print(f"[{dev}] log.tag.{DIAG_TAG} = {level}")


def cmd_install(args):
    dev = resolve_dev(args.dev)
    apk = Path(args.apk)
    if not apk.is_file():
        sys.exit(f"APK not found: {apk}")
    pkg = resolve_pkg(args.pkg, apk)
    component = main_activity_component(pkg)
    print(f"[{dev}] In-place install (-r, pkg={pkg}, preserving config & waking stay-on): {apk.name}")
    res = adb(dev, "install", "-r", str(apk), timeout=120.0)
    print(res.stdout.strip())
    adb(dev, "logcat", "-c", check=False)
    if args.diag:
        adb(dev, "shell", "setprop", f"log.tag.{DIAG_TAG}", "DEBUG")
        print(f"[{dev}] Enabled {DIAG_TAG} (DEBUG)")
    if args.launch:
        adb(dev, "shell", "am", "start", "-n", component)
        print(f"[{dev}] Launched {component}")


def cmd_inspect(args):
    dev = resolve_dev(args.dev)
    pkg = resolve_pkg(args.pkg)
    res_act = adb(dev, "shell", "dumpsys", "activity", "activities", check=False)
    fg = next((ln.strip() for ln in res_act.stdout.splitlines() if "mResumedActivity" in ln or "topResumedActivity" in ln), "unknown")
    pid = get_pid(dev, pkg)
    print(f"=== [{dev}] pkg={pkg} PID={pid or 'not-running'} | {fg} ===")
    try:
        nodes = collect_nodes(dump_ui_xml(dev))
        focused_nodes = [n for n in nodes if n["focused"]]
        if focused_nodes:
            print("--- Focused ---")
            for n in focused_nodes:
                print(f"  FOCUSED {n['bounds']} center={n['center']} text={n['text']!r} desc={n['desc']!r}")
        print(f"--- UI Nodes ({len(nodes)}) ---")
        for n in nodes[: args.limit]:
            mark = "*" if n["focused"] else " "
            print(f" {mark} {n['bounds']:22s} c={str(n['center']):12s} text={n['text']!r} desc={n['desc']!r}")
    except Exception as exc:
        print(f"UI dump unavailable: {exc}")

    diag = adb(dev, "logcat", "-d", "-s", f"{DIAG_TAG}:D", "*:S", check=False).stdout.strip().splitlines()
    diag_lines = [ln for ln in diag if DIAG_TAG in ln][-10:]
    if diag_lines:
        print(f"--- Recent {DIAG_TAG} ({len(diag_lines)}) ---")
        for ln in diag_lines:
            print(" ", ln)


def cmd_wait_log(args):
    dev = resolve_dev(args.dev)
    pat = re.compile(args.match)
    deadline = time.monotonic() + args.timeout
    tag_filter = f"{args.tag}:V"
    while time.monotonic() < deadline:
        res = adb(dev, "logcat", "-d", "-s", tag_filter, "*:S", check=False)
        for ln in reversed(res.stdout.splitlines()):
            if pat.search(ln):
                print(ln)
                return
        time.sleep(0.25)
    sys.exit(f"Timeout ({args.timeout}s) waiting for {args.tag} matching /{args.match}/ on {dev}")


def cmd_wait_ui(args):
    dev = resolve_dev(args.dev)
    needle = args.text
    deadline = time.monotonic() + args.timeout
    while time.monotonic() < deadline:
        try:
            for n in collect_nodes(dump_ui_xml(dev)):
                if needle in n["text"] or needle in n["desc"]:
                    print(f"FOUND {n['bounds']} center={n['center']} text={n['text']!r} desc={n['desc']!r}")
                    return
        except Exception:
            pass
        time.sleep(0.4)
    sys.exit(f"Timeout ({args.timeout}s) waiting for UI text {needle!r} on {dev}")


def cmd_tap_text(args):
    dev = resolve_dev(args.dev)
    needle = args.text
    nodes = collect_nodes(dump_ui_xml(dev))
    matches = [n for n in nodes if (needle == n["text"] or needle == n["desc"]) and n["center"]]
    if not matches:
        matches = [n for n in nodes if (needle in n["text"] or needle in n["desc"]) and n["center"]]
    if not matches:
        sys.exit(f"UI node matching {needle!r} not found on {dev}")
    chosen = matches[args.index] if args.index < len(matches) else matches[0]
    cx, cy = chosen["center"]
    adb(dev, "shell", "input", "tap", str(cx), str(cy))
    print(f"[{dev}] Tapped ({cx}, {cy}) -> text={chosen['text']!r} desc={chosen['desc']!r}")


def cmd_dpad(args):
    dev = resolve_dev(args.dev)
    steps = [s.strip().lower() for s in args.seq.split(",") if s.strip()]
    for step in steps:
        kc = KEY_MAP.get(step, step.upper() if step.upper().startswith("KEYCODE_") else None)
        if not kc:
            sys.exit(f"Unknown key step: {step}")
        if kc == "KEYCODE_SLEEP":
            sys.exit("Refused: KEYCODE_SLEEP is strictly forbidden")
        adb(dev, "shell", "input", "keyevent", kc)
        time.sleep(args.delay)
    if args.inspect:
        nodes = collect_nodes(dump_ui_xml(dev))
        focused = [n for n in nodes if n["focused"]]
        print(f"[{dev}] After dpad({args.seq}), focused={[(n['text'] or n['desc'], n['bounds']) for n in focused]}")


def cmd_shot(args):
    dev = resolve_dev(args.dev)
    out = Path(args.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    res = adb(dev, "exec-out", "screencap", "-p", binary=True, timeout=20.0)
    out.write_bytes(res.stdout)
    print(f"[{dev}] Screenshot saved: {out} ({len(res.stdout)} bytes)")


def cmd_record(args):
    dev = resolve_dev(args.dev)
    out = Path(args.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    remote = "/sdcard/_uvu_rec.mp4"
    secs = max(2, min(args.sec, 20))
    cmd = [
        "shell", "screenrecord",
        "--size", args.size,
        "--bit-rate", str(args.bitrate),
        "--time-limit", str(secs),
        remote,
    ]
    res = adb(dev, *cmd, check=False, timeout=secs + 20.0)
    if res.returncode != 0:
        adb(dev, "shell", "rm", "-f", remote, check=False)
        print(f"[{dev}] WARN: screenrecord unavailable or rejected ({res.stderr.strip()}); rely on UvUDiag + SurfaceFlinger + shot.")
        return
    try:
        adb(dev, "pull", remote, str(out), timeout=30.0)
        print(f"[{dev}] Recording saved: {out} ({out.stat().st_size} bytes)")
    finally:
        adb(dev, "shell", "rm", "-f", remote, check=False)


def parse_meminfo(text: str):
    def grab(pattern):
        m = re.search(pattern, text)
        return int(m.group(1)) if m else 0
    return {
        "pss_kb": grab(r"TOTAL PSS:\s+(\d+)"),
        "rss_kb": grab(r"TOTAL RSS:\s+(\d+)"),
        "native_kb": grab(r"Native Heap:\s+(\d+)"),
        "graphics_kb": grab(r"Graphics:\s+(\d+)"),
    }


def sample_surfaceflinger_cadence(dev: str, pkg: str):
    layers = adb(dev, "shell", "dumpsys", "SurfaceFlinger", "--list", check=False).stdout.splitlines()
    pkg_re = re.compile(rf"(?<![A-Za-z0-9_.]){re.escape(pkg)}(?=/|#|\]|\s|$)")
    sv = next((ln.strip() for ln in layers if "SurfaceView" in ln and pkg_re.search(ln) and "Background" not in ln), None)
    if not sv:
        return None
    lat = adb(dev, "shell", f"dumpsys SurfaceFlinger --latency {shlex.quote(sv)}", check=False).stdout.splitlines()
    if len(lat) < 4:
        return None
    try:
        refresh_ns = int(lat[0].strip())
        hz = 1e9 / refresh_ns if refresh_ns > 0 else 0.0
    except ValueError:
        hz = 0.0
    presents = []
    for ln in lat[1:]:
        parts = ln.split()
        if len(parts) == 3:
            ts = int(parts[1])
            if 0 < ts < (1 << 62):
                presents.append(ts)
    deltas = [(presents[i] - presents[i - 1]) / 1e6 for i in range(1, len(presents)) if presents[i] > presents[i - 1]]
    avg_ms = sum(deltas) / len(deltas) if deltas else 0.0
    return {"layer": sv, "refresh_hz": round(hz, 2), "frame_count": len(presents), "avg_frame_ms": round(avg_ms, 2)}


def cmd_probe_perf(args):
    dev = resolve_dev(args.dev)
    pkg = resolve_pkg(args.pkg)
    pid = get_pid(dev, pkg)
    if not pid:
        sys.exit(f"[{dev}] App {pkg} is not running")
    adb(dev, "shell", "dumpsys", "gfxinfo", pkg, "reset", check=False)
    samples = []
    t_end = time.monotonic() + args.sec
    step = max(2.0, min(5.0, args.sec / 3.0))
    while True:
        mem = parse_meminfo(adb(dev, "shell", "dumpsys", "meminfo", pid, check=False).stdout)
        samples.append(mem)
        if time.monotonic() >= t_end:
            break
        time.sleep(min(step, max(0.2, t_end - time.monotonic())))

    peak_pss = max(s["pss_kb"] for s in samples) / 1024.0
    peak_rss = max(s["rss_kb"] for s in samples) / 1024.0
    peak_nat = max(s["native_kb"] for s in samples) / 1024.0
    peak_gfx = max(s["graphics_kb"] for s in samples) / 1024.0

    gfx = adb(dev, "shell", "dumpsys", "gfxinfo", pkg, check=False).stdout
    gfx_summary = [ln.strip() for ln in gfx.splitlines() if any(k in ln for k in ("Total frames rendered", "Janky frames", "95th percentile", "99th percentile"))]
    top_out = adb(dev, "shell", "top", "-b", "-n", "1", "-p", pid, check=False).stdout.strip().splitlines()
    cpu_line = top_out[-1] if top_out else ""
    cadence = sample_surfaceflinger_cadence(dev, pkg)
    diag = [ln for ln in adb(dev, "logcat", "-d", "-s", f"{DIAG_TAG}:D", "*:S", check=False).stdout.splitlines() if DIAG_TAG in ln][-12:]

    print(f"=== [{dev}] Pass-1 Pure Perf Report (pkg={pkg}, PID={pid}, {args.sec}s, {len(samples)} samples) ===")
    print(f"Memory Peak: PSS={peak_pss:.1f} MB | RSS={peak_rss:.1f} MB | Native={peak_nat:.1f} MB | Graphics={peak_gfx:.1f} MB")
    if cpu_line:
        print(f"CPU Snapshot: {cpu_line}")
    if cadence:
        print(f"SurfaceView: refresh={cadence['refresh_hz']} Hz | frames={cadence['frame_count']} | avg_interval={cadence['avg_frame_ms']} ms")
    if gfx_summary:
        print("GFXInfo: " + " | ".join(gfx_summary))
    if diag:
        print(f"--- {DIAG_TAG} ---")
        for ln in diag:
            print(" ", ln)


def cmd_verify_cr017(args):
    dev = resolve_dev(args.dev)
    lines = adb(dev, "logcat", "-d", "-s", "mpv:V", "*:S", check=False).stdout.splitlines()
    # Benign lines: header `--------- beginning of ...` or static `event: <name>` from event.cpp:109
    # Forbidden lines: `[prefix:level] ...` from MPV_EVENT_LOG_MESSAGE, `127.0.0.1`, `/storage/`, `/sdcard/`, `http://`, `https://`
    forbidden_re = re.compile(r"(\[[a-z0-9_/-]+:[a-z]+\]|127\.0\.0\.1|/storage/|/sdcard/|https?://|smb://)", re.IGNORECASE)
    violations = []
    for ln in lines:
        if ln.startswith("--------- "):
            continue
        if forbidden_re.search(ln):
            violations.append(ln)
    if violations:
        print(f"FAIL CR-017 on [{dev}]: found {len(violations)} raw mpv logcat leak(s):")
        for v in violations[:15]:
            print("  LEAK:", v)
        sys.exit(1)
    print(f"PASS CR-017 on [{dev}]: 0 raw MPV_EVENT_LOG_MESSAGE / path / loopback-token leaks across {len(lines)} mpv logcat lines.")


def main():
    p = argparse.ArgumentParser(description="UvU-Player persistent ADB debug CLI")
    p.add_argument(
        "--pkg",
        default=None,
        help="Target package alias (debug|play-debug|github|play) or full applicationId (default: UVU_PKG or debug)",
    )
    sub = p.add_subparsers(dest="cmd", required=True)

    p_diag = sub.add_parser("diag", help="Toggle UvUDiag structured logs (setprop log.tag.UvUDiag)")
    p_diag.add_argument("dev")
    p_diag.add_argument("mode", choices=["on", "off"])
    p_diag.set_defaults(func=cmd_diag)

    p_ins = sub.add_parser("install", help="In-place adb install -r (forbids pm clear)")
    p_ins.add_argument("dev")
    p_ins.add_argument("apk")
    p_ins.add_argument("--pkg", dest="sub_pkg", default=None, help="Override target package alias or full applicationId")
    p_ins.add_argument("--diag", action="store_true", help="Enable UvUDiag after install")
    p_ins.add_argument("--launch", action="store_true", help="Launch MainActivity after install")
    p_ins.set_defaults(func=cmd_install)

    p_insp = sub.add_parser("inspect", help="Dump foreground activity, UI nodes, focus & recent UvUDiag")
    p_insp.add_argument("dev")
    p_insp.add_argument("--pkg", dest="sub_pkg", default=None, help="Override target package alias or full applicationId")
    p_insp.add_argument("--limit", type=int, default=40)
    p_insp.set_defaults(func=cmd_inspect)

    p_wl = sub.add_parser("wait-log", help="Wait for a logcat line matching regex")
    p_wl.add_argument("dev")
    p_wl.add_argument("--match", required=True)
    p_wl.add_argument("--tag", default=DIAG_TAG)
    p_wl.add_argument("--timeout", type=float, default=15.0)
    p_wl.set_defaults(func=cmd_wait_log)

    p_wu = sub.add_parser("wait-ui", help="Wait for UI node text/content-desc")
    p_wu.add_argument("dev")
    p_wu.add_argument("--text", required=True)
    p_wu.add_argument("--timeout", type=float, default=10.0)
    p_wu.set_defaults(func=cmd_wait_ui)

    p_tap = sub.add_parser("tap-text", help="Tap center of UI node matching text/desc")
    p_tap.add_argument("dev")
    p_tap.add_argument("text")
    p_tap.add_argument("--index", type=int, default=0)
    p_tap.set_defaults(func=cmd_tap_text)

    p_dpad = sub.add_parser("dpad", help="Send comma-separated D-Pad sequence (real TV focus navigation)")
    p_dpad.add_argument("dev")
    p_dpad.add_argument("seq", help="e.g. down,right,center")
    p_dpad.add_argument("--delay", type=float, default=0.35)
    p_dpad.add_argument("--inspect", action="store_true")
    p_dpad.set_defaults(func=cmd_dpad)

    p_shot = sub.add_parser("shot", help="Capture streaming PNG via exec-out screencap -p")
    p_shot.add_argument("dev")
    p_shot.add_argument("--out", required=True)
    p_shot.set_defaults(func=cmd_shot)

    p_rec = sub.add_parser("record", help="Capture short 720p MP4 clip (Pass 2 visual check)")
    p_rec.add_argument("dev")
    p_rec.add_argument("--sec", type=int, default=8)
    p_rec.add_argument("--size", default="1280x720")
    p_rec.add_argument("--bitrate", type=int, default=3000000)
    p_rec.add_argument("--out", required=True)
    p_rec.set_defaults(func=cmd_record)

    p_perf = sub.add_parser("probe-perf", help="Pass 1 pure quantitative perf probe (no screenrecord)")
    p_perf.add_argument("dev")
    p_perf.add_argument("--pkg", dest="sub_pkg", default=None, help="Override target package alias or full applicationId")
    p_perf.add_argument("--sec", type=int, default=20)
    p_perf.set_defaults(func=cmd_probe_perf)

    p_cr = sub.add_parser("verify-cr017", help="Assert 0 raw mpv logcat leaks in default Release mode")
    p_cr.add_argument("dev")
    p_cr.set_defaults(func=cmd_verify_cr017)

    args = p.parse_args()
    if getattr(args, "sub_pkg", None):
        args.pkg = args.sub_pkg
    args.func(args)


if __name__ == "__main__":
    main()
