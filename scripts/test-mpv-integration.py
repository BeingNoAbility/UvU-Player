#!/usr/bin/env python3
"""
Portable End-to-End Integration Test against real vanilla mpv binaries (>= 0.37).
Starts local Mock Dandanplay + Bangumi HTTP server, synthesizes 3 MP4/MKV streams via ffmpeg
(plain / embedded SRT / embedded ASS), builds uvu-mpv-daemon on the fly into a temp dir if
UVU_MPV_DAEMON is unset, and exercises uvu_plugin.lua + uvu-mpv-daemon over IPC (including keypresses).
"""
import argparse
import json
import os
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import threading
import time
from http.server import BaseHTTPRequestHandler, HTTPServer


class QuietHTTPServer(HTTPServer):
    def handle_error(self, request, client_address):
        _, exc, _ = sys.exc_info()
        if isinstance(exc, (BrokenPipeError, ConnectionResetError)):
            return
        super().handle_error(request, client_address)


class MockHandler(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        pass

    def _send_json(self, code, obj):
        body = json.dumps(obj).encode("utf-8")
        try:
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
        except BrokenPipeError:
            pass

    def do_POST(self):
        ln = int(self.headers.get("Content-Length", "0"))
        _ = self.rfile.read(ln) if ln > 0 else b""
        if self.path == "/api/v2/match":
            self._send_json(200, {
                "isMatched": True,
                "matches": [{
                    "episodeId": 9005,
                    "animeId": 100,
                    "animeTitle": "葬送的芙莉莲",
                    "episodeTitle": "第5话",
                }],
            })
        elif self.path.startswith("/v0/search/subjects"):
            self._send_json(200, {
                "data": [{
                    "id": 400602,
                    "type": 2,
                    "name": "Sousou no Frieren",
                    "name_cn": "葬送的芙莉莲",
                    "date": "2023-09-29",
                    "total_episodes": 28,
                }],
            })
        else:
            self._send_json(404, {})

    def do_GET(self):
        if self.path.startswith("/api/v2/comment/9005"):
            comments = []
            for t in [0.5, 1.0, 1.5, 2.0, 2.5, 3.0, 3.5, 4.0]:
                comments.append({"cid": int(t * 10), "p": f"{t},1,16777215", "m": f"测试弹幕 t={t}"})
            self._send_json(200, {"count": len(comments), "comments": comments})
        elif self.path.startswith("/api/v2/search/anime"):
            animes = [
                {"animeId": 100, "animeTitle": "葬送的芙莉莲", "type": "tvseries"},
                {"animeId": 101, "animeTitle": "葬送的芙莉莲 第二季", "type": "tvseries"},
            ]
            for i in range(3, 13):
                animes.append({"animeId": 100 + i, "animeTitle": f"分页测试番剧 {i}", "type": "tvseries"})
            self._send_json(200, {"animes": animes})
        elif self.path.startswith("/api/v2/bangumi/100"):
            self._send_json(200, {
                "bangumi": {
                    "animeId": 100,
                    "animeTitle": "葬送的芙莉莲",
                    "episodes": [{"episodeId": 9005, "episodeNumber": "5", "episodeTitle": "第5话"}],
                }
            })
        elif self.path.startswith("/v0/episodes"):
            self._send_json(200, {
                "data": [{
                    "id": 1670640, "subject_id": 400602, "type": 0, "ep": 5, "sort": 5,
                    "name": "Dead", "name_cn": "死者的幻影", "comment": 42,
                }],
                "total": 1,
            })
        elif self.path == "/p1/episodes/1670640/comments":
            self._send_json(200, [
                {
                    "id": 1, "mainID": 1670640, "createdAt": 1700000000,
                    "content": "第5话太强了 [mask]剧透测试文本[/mask]",
                    "user": {"id": 10, "nickname": "TesterA"},
                    "replies": [{"id": 2, "mainID": 1670640, "createdAt": 1700000010, "content": "赞同", "user": {"id": 11, "nickname": "TesterB"}}],
                },
                {
                    "id": 3, "mainID": 1670640, "createdAt": 1700000020,
                    "content": "第二条评论",
                    "user": {"id": 12, "nickname": "TesterC"},
                    "replies": [],
                },
            ])
        elif self.path.startswith("/p1/subjects/400602/reviews"):
            self._send_json(200, {
                "data": [{"id": 77, "user": {"id": 9, "nickname": "Reviewer"}, "entry": {"id": 888, "uid": 9, "title": "长评标题", "summary": "长评摘要", "replies": 1}}],
                "total": 1,
            })
        else:
            self._send_json(404, {})


class IpcClient:
    def __init__(self, sock_path):
        self.s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.s.settimeout(5.0)
        deadline = time.time() + 8.0
        while True:
            try:
                self.s.connect(sock_path)
                break
            except OSError:
                if time.time() > deadline:
                    raise
                time.sleep(0.05)
        self.f = self.s.makefile("r", encoding="utf-8", errors="replace")
        self.req_id = 0

    def cmd(self, *args):
        self.req_id += 1
        rid = self.req_id
        payload = json.dumps({"command": list(args), "request_id": rid}) + "\n"
        self.s.sendall(payload.encode("utf-8"))
        deadline = time.time() + 5.0
        while time.time() < deadline:
            line = self.f.readline()
            if not line:
                raise RuntimeError("IPC EOF while waiting response")
            obj = json.loads(line)
            if obj.get("request_id") == rid:
                return obj
        raise TimeoutError(f"IPC timeout on {args}")

    def get_prop(self, name):
        r = self.cmd("get_property", name)
        return r.get("data")

    def get_debug(self):
        raw = self.get_prop("user-data/uvu-osd-debug")
        if not raw:
            return None
        return json.loads(raw)

    def wait_debug(self, pred, desc, timeout=10.0):
        deadline = time.time() + timeout
        last = None
        while time.time() < deadline:
            try:
                d = self.get_debug()
                if d:
                    last = d
                    if pred(d):
                        return d
            except Exception:
                pass
            time.sleep(0.1)
        raise AssertionError(f"Timeout waiting for {desc}; last debug={last}")

    def close(self):
        try:
            self.f.close()
        finally:
            self.s.close()


def synthesize_videos(td):
    plain = os.path.join(td, "[Test] 葬送的芙莉莲 S01E05_plain.mkv")
    srt_sub = os.path.join(td, "sub.srt")
    with_srt = os.path.join(td, "[Test] 葬送的芙莉莲 S01E05_srt.mkv")
    ass_sub = os.path.join(td, "sub.ass")
    with_ass = os.path.join(td, "[Test] 葬送的芙莉莲 S01E05_ass.mkv")
    with_two_subs = os.path.join(td, "[Test] 葬送的芙莉莲 S01E05_dual.mkv")

    with open(srt_sub, "w", encoding="utf-8") as fh:
        fh.write("1\n00:00:00,000 --> 00:00:05,000\nPrimary SRT line\n")
    with open(ass_sub, "w", encoding="utf-8") as fh:
        fh.write(
            "[Script Info]\nScriptType: v4.00+\nPlayResX: 1280\nPlayResY: 720\n\n"
            "[V4+ Styles]\nFormat: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding\n"
            "Style: Default,Sans,36,&H00FFFFFF,&H000000FF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,1,0,2,10,10,10,1\n\n"
            "[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n"
            "Dialogue: 0,0:00:00.00,0:00:05.00,Default,,0,0,0,,Primary ASS line\n"
        )
    subprocess.run(["ffmpeg", "-y", "-f", "lavfi", "-i", "color=c=black:s=640x360:d=6:r=24", "-c:v", "libx264", "-pix_fmt", "yuv420p", plain], check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    subprocess.run(["ffmpeg", "-y", "-i", plain, "-i", srt_sub, "-c:v", "copy", "-c:s", "srt", "-disposition:s:0", "default", with_srt], check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    subprocess.run(["ffmpeg", "-y", "-i", plain, "-i", ass_sub, "-c:v", "copy", "-c:s", "ass", "-disposition:s:0", "default", with_ass], check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    subprocess.run(["ffmpeg", "-y", "-i", plain, "-i", ass_sub, "-i", srt_sub, "-map", "0:v", "-map", "1:s", "-map", "2:s", "-c:v", "copy", "-c:s:0", "ass", "-c:s:1", "srt", "-disposition:s:0", "default", with_two_subs], check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    return plain, with_srt, with_ass, with_two_subs


def is_pid_alive(pid):
    try:
        os.kill(pid, 0)
        return True
    except ProcessLookupError:
        return False


def run_suite_for_mpv(mpv_bin, lua_script, env_base, videos, td):
    plain, with_srt, with_ass, with_two_subs = videos
    ver_out = subprocess.check_output([mpv_bin, "--version"], text=True).splitlines()[0]
    print(f"Running integration suite on {mpv_bin} ({ver_out})...")

    # 1) Plain video + Pause/Seek + Real Lua Keypresses + Interactive HUD + clean quit
    sock1 = os.path.join(td, f"mpv1_{os.path.basename(mpv_bin)}_{os.getpid()}.sock")
    p1 = subprocess.Popen(
        [mpv_bin, "--no-config", "--vo=null", "--ao=null", "--keep-open=yes",
         f"--input-ipc-server={sock1}", f"--script={lua_script}",
         "--script-opts=uvu_plugin-debug_state=yes", plain],
        env=env_base, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
    )
    try:
        ipc = IpcClient(sock1)
        d1 = ipc.wait_debug(lambda d: d.get("renderMode") == "sub-add" and d.get("danmakuCount") == 8, "sub-add danmaku")
        assert d1.get("bangumiSubjectId", 0) == 0, f"expected lazy Bangumi attribution (subjectId=0) before opening comments HUD, got {d1}"
        assert d1["primarySid"] == "no", f"expected primarySid=no, got {d1['primarySid']}"
        assert d1["danmakuSid"] > 0, f"expected danmakuSid > 0, got {d1}"
        daemon_pid1 = d1["pid"]

        # Pressing 'j' when no primary sub exists must NOT turn off UvU Danmaku
        ipc.cmd("keypress", "j")
        time.sleep(0.3)
        d_after_j = ipc.get_debug()
        assert d_after_j["renderMode"] == "sub-add" and d_after_j["danmakuSid"] > 0, (
            f"pressing j with sub_count==0 disabled danmaku: {d_after_j}"
        )

        # Real Lua keybinding chain verification: keypress D toggles danmaku off & back on
        ipc.cmd("keypress", "D")
        ipc.wait_debug(lambda d: d.get("danmakuEnabled") is False and d.get("renderMode") == "disabled", "keypress D disable danmaku")
        ipc.cmd("keypress", "D")
        ipc.wait_debug(lambda d: d.get("danmakuEnabled") is True and d.get("renderMode") == "sub-add", "keypress D re-enable danmaku")

        # Real Lua keybinding chain verification: keypress C lazily resolves Bangumi & opens comments HUD, ESC closes it
        ipc.cmd("keypress", "C")
        ipc.wait_debug(lambda d: d.get("hudMode") == "comments" and d.get("bangumiSubjectId") == 400602 and d.get("hudTotalItems") == 2, "keypress C lazy bangumi + comments HUD")
        ipc.cmd("keypress", "ESC")
        ipc.wait_debug(lambda d: d.get("hudMode") == "none", "keypress ESC close comments HUD")

        # Real Lua keybinding chain verification: keypress M opens manual match HUD, ESC closes it
        ipc.cmd("keypress", "M")
        ipc.wait_debug(lambda d: d.get("hudMode") == "manual_match" and d.get("candidateCount", 0) >= 1, "keypress M open manual HUD")
        ipc.cmd("keypress", "ESC")
        ipc.wait_debug(lambda d: d.get("hudMode") == "none", "keypress ESC close manual HUD")

        # Positive offset (+0.5s) matches Android delay convention via real Alt+] / Alt+[ Lua keybindings
        ipc.cmd("keypress", "Alt+]")
        d_off = ipc.wait_debug(lambda d: abs(d.get("offsetSec", 0.0) - 0.5) < 1e-6, "offset_plus +0.5s")
        assert abs(d_off["offsetSec"] - 0.5) < 1e-6
        ipc.cmd("keypress", "Alt+[")
        ipc.wait_debug(lambda d: abs(d.get("offsetSec", 0.0)) < 1e-6, "offset_minus restore 0.0s")

        supports_secondary = bool(d1.get("secondarySubSupported"))
        expected_with_sub_mode = "secondary-sub" if supports_secondary else "osd-pos"

        # Switch to embedded SRT video -> secondary-sub on mpv >= 0.39 or osd-pos on mpv 0.37, NEVER touching primary sid=1
        ipc.cmd("loadfile", with_srt, "replace")
        d2 = ipc.wait_debug(
            lambda d: d.get("path") == with_srt and d.get("renderMode") == expected_with_sub_mode and d.get("primarySid") == "1",
            f"with_srt {expected_with_sub_mode}",
        )
        assert d2["osdWidth"] == 1920 and d2["osdHeight"] == 1080, f"expected 1920x1080 fallback: {d2}"
        assert ipc.get_prop("sid") == 1, f"primary SRT sid must stay 1, got {ipc.get_prop('sid')}"
        if supports_secondary:
            assert d2["danmakuSid"] > 1, f"expected secondary danmakuSid > 1, got {d2}"
            assert ipc.get_prop("secondary-sid") == d2["danmakuSid"], f"secondary-sid mismatch: {ipc.get_prop('secondary-sid')} vs {d2}"
            assert ipc.get_prop("secondary-sub-ass-override") in (False, "no"), f"expected secondary-sub-ass-override=no/False, got {ipc.get_prop('secondary-sub-ass-override')!r}"

            # Pressing 'v' (sub-visibility=False) MUST cleanly exit secondary-sub, restore override, and fall back to osd-pos
            ipc.cmd("set_property", "sub-visibility", False)
            ipc.wait_debug(lambda d: d.get("renderMode") == "osd-pos" and d.get("danmakuSid") == 0, "sub-visibility=false -> osd-pos fallback")
            assert ipc.get_prop("secondary-sub-ass-override") == "strip", f"expected restored override=strip, got {ipc.get_prop('secondary-sub-ass-override')}"
            ipc.cmd("set_property", "sub-visibility", True)
            ipc.wait_debug(lambda d: d.get("renderMode") == "secondary-sub" and d.get("danmakuSid", 0) > 1, "sub-visibility=true -> restore secondary-sub")

        # Switch to dual-sub MKV: verify primary ASS stays sid=1, and user preemption of secondary-sid yields cleanly to osd-pos!
        ipc.cmd("loadfile", with_two_subs, "replace")
        d3 = ipc.wait_debug(
            lambda d: d.get("path") == with_two_subs and d.get("renderMode") == expected_with_sub_mode and d.get("primarySid") == "1",
            f"with_two_subs {expected_with_sub_mode}",
        )
        assert ipc.get_prop("sid") == 1, "primary ASS sid must stay 1"
        if supports_secondary:
            # User selects track 2 as secondary subtitle -> daemon MUST yield to osd-pos & restore override without touching user's secondary-sid=2
            ipc.cmd("set_property", "secondary-sid", 2)
            ipc.wait_debug(
                lambda d: d.get("renderMode") == "osd-pos" and d.get("danmakuSid") == 0 and d.get("visibleDanmakuCount", 0) >= 1,
                "user secondary-sid preemption -> osd-pos",
            )
            assert ipc.get_prop("sid") == 1, "primary ASS sid must stay 1 after preemption"
            assert ipc.get_prop("secondary-sid") == 2, f"user secondary-sid=2 must be preserved, got {ipc.get_prop('secondary-sid')}"
            assert ipc.get_prop("secondary-sub-ass-override") == "strip", f"override must be restored on preemption, got {ipc.get_prop('secondary-sub-ass-override')}"
            # Clearing user secondary-sid returns cleanly to secondary-sub
            ipc.cmd("set_property", "secondary-sid", "no")
            ipc.wait_debug(lambda d: d.get("renderMode") == "secondary-sub" and d.get("danmakuSid", 0) > 2, "clearing secondary-sid restores secondary-sub")
        else:
            ipc.wait_debug(lambda d: d.get("visibleDanmakuCount", 0) >= 1, "mpv 0.37 osd-pos visible danmaku")

        # Runtime sid toggle check: disabling primary sub -> sub-add; re-enabling -> expected_with_sub_mode
        ipc.cmd("loadfile", with_ass, "replace")
        d_ass = ipc.wait_debug(lambda d: d.get("path") == with_ass and d.get("renderMode") == expected_with_sub_mode and d.get("primarySid") == "1", f"with_ass {expected_with_sub_mode}")
        if supports_secondary:
            # Pressing Alt+j on a 1-subtitle MKV (only primary sid=1 + danmaku) must NOT displace or turn off secondary danmaku
            ipc.cmd("keypress", "Alt+j")
            time.sleep(0.3)
            d_after_altj = ipc.get_debug()
            assert d_after_altj["renderMode"] == "secondary-sub" and d_after_altj["danmakuSid"] == d_ass["danmakuSid"], (
                f"Alt+j with 1 embedded sub broke secondary-sub danmaku: {d_after_altj}"
            )
        ipc.cmd("set_property", "sid", "no")
        ipc.wait_debug(lambda d: d.get("renderMode") == "sub-add" and d.get("primarySid") == "no" and d.get("danmakuSid", 0) > 0, "sid=no switches to sub-add")
        if supports_secondary:
            assert ipc.get_prop("secondary-sub-ass-override") == "strip", "leaving secondary-sub for sub-add must restore override"
        ipc.cmd("set_property", "sid", 1)
        ipc.wait_debug(
            lambda d: d.get("renderMode") == expected_with_sub_mode and d.get("primarySid") == "1",
            f"sid=1 restores {expected_with_sub_mode} cleanly",
        )

        # Pause + Seek freeze test
        ipc.cmd("set_property", "pause", True)
        ipc.cmd("seek", 2.0, "absolute")
        d_paused = ipc.wait_debug(lambda d: d.get("paused") is True and abs(d.get("timePos", 0) - 2.0) < 0.3, "paused seek 2.0s")
        t_frozen = d_paused["timePos"]
        time.sleep(0.5)
        d_paused2 = ipc.get_debug()
        assert abs(d_paused2["timePos"] - t_frozen) < 0.05, f"clock moved while paused: {t_frozen} -> {d_paused2['timePos']}"

        # Comments drawer HUD test via real keypresses (C -> check masked -> p spoiler reveal -> RIGHT reviews)
        ipc.cmd("keypress", "C")
        dc = ipc.wait_debug(lambda d: d.get("hudMode") == "comments" and d.get("hudTotalItems") == 2 and not d.get("hudSpoilerRevealed"), "comments drawer")
        assert any("剧透已隐藏" in ln for ln in dc.get("hudVisibleLines", [])), f"expected spoiler masked: {dc}"

        ipc.cmd("keypress", "p")
        d_sp = ipc.wait_debug(lambda d: d.get("hudSpoilerRevealed") is True and any("剧透测试文本" in ln for ln in d.get("hudVisibleLines", [])), "spoiler revealed")
        assert d_sp["hudTab"] == "episode"

        ipc.cmd("keypress", "RIGHT")
        ipc.wait_debug(lambda d: d.get("hudTab") == "reviews" and d.get("hudTotalItems") == 1, "reviews tab")

        # Manual match HUD + full pagination (PGDWN/PGUP across 12 candidates) + custom prompt k via real keypresses
        ipc.cmd("keypress", "M")
        dm = ipc.wait_debug(lambda d: d.get("hudMode") == "manual_match" and d.get("hudTotalItems") == 12 and d.get("candidateCount") == 8 and d.get("hudPage") == 0, "manual match hud page 1/2")
        assert dm["candidateCount"] == 8
        ipc.cmd("keypress", "PGDWN")
        ipc.wait_debug(lambda d: d.get("hudMode") == "manual_match" and d.get("hudPage") == 1 and d.get("candidateCount") == 4, "keypress PGDWN page 2/2")
        ipc.cmd("keypress", "PGUP")
        ipc.wait_debug(lambda d: d.get("hudMode") == "manual_match" and d.get("hudPage") == 0 and d.get("candidateCount") == 8, "keypress PGUP back to page 1/2")

        ipc.cmd("keypress", "k")
        ipc.wait_debug(lambda d: d.get("hudMode") == "manual_match" and not d.get("customPromptActive") and d.get("candidateCount", 0) >= 1, "custom prompt K refreshed")

        ipc.cmd("quit")
        ipc.close()
        p1.wait(timeout=5)
        deadline = time.time() + 2.0
        while time.time() < deadline and is_pid_alive(daemon_pid1):
            time.sleep(0.05)
        assert not is_pid_alive(daemon_pid1), f"daemon pid {daemon_pid1} survived after clean quit!"
        print(f"  PASS clean quit + keypress C/M/D/ESC + dual-mode + HUD checks (daemon {daemon_pid1} exited cleanly)")
    except Exception:
        p1.kill()
        out, _ = p1.communicate()
        print("mpv stdout/stderr:\n", out)
        raise

    # 2) Auto-IPC (WITHOUT --input-ipc-server CLI arg) + SIGKILL anti-zombie test
    p2 = subprocess.Popen(
        [mpv_bin, "--no-config", "--vo=null", "--ao=null", "--keep-open=yes",
         f"--script={lua_script}", "--script-opts=uvu_plugin-debug_state=yes", plain],
        env=env_base, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
    )
    auto_sock = None
    for _ in range(80):
        cand = os.path.join(env_base["XDG_RUNTIME_DIR"], f"uvu-mpv-{p2.pid}.sock")
        if os.path.exists(cand):
            auto_sock = cand
            break
        time.sleep(0.05)
    assert auto_sock is not None, f"uvu_plugin.lua failed to auto-create IPC socket for mpv pid {p2.pid}"
    ipc2 = IpcClient(auto_sock)
    d_auto = ipc2.wait_debug(lambda d: d.get("renderMode") == "sub-add", "auto-ipc sub-add")
    daemon_pid2 = d_auto["pid"]
    ipc2.close()

    # SIGKILL mpv abruptly! Watchdog + EOF MUST terminate daemon cleanly.
    os.kill(p2.pid, signal.SIGKILL)
    p2.wait(timeout=5)
    deadline = time.time() + 2.5
    while time.time() < deadline and is_pid_alive(daemon_pid2):
        time.sleep(0.05)
    assert not is_pid_alive(daemon_pid2), f"ZOMBIE daemon pid {daemon_pid2} survived after mpv SIGKILL!"
    print(f"  PASS auto-IPC socket creation + zero-zombie after mpv SIGKILL (daemon {daemon_pid2} reaped)")

    # 3) Production default (WITHOUT debug_state=yes): danmaku loads cleanly with ZERO user-data/uvu-osd-debug IPC
    sock3 = os.path.join(td, f"mpv3_{os.path.basename(mpv_bin)}_{os.getpid()}.sock")
    p3 = subprocess.Popen(
        [mpv_bin, "--no-config", "--vo=null", "--ao=null", "--keep-open=yes",
         f"--input-ipc-server={sock3}", f"--script={lua_script}", plain],
        env=env_base, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
    )
    try:
        ipc3 = IpcClient(sock3)
        deadline = time.time() + 10.0
        danmaku_sid = None
        while time.time() < deadline:
            danmaku_sid = ipc3.get_prop("user-data/uvu-danmaku-sid")
            if isinstance(danmaku_sid, (int, float)) and danmaku_sid > 0:
                break
            time.sleep(0.1)
        assert isinstance(danmaku_sid, (int, float)) and danmaku_sid > 0, (
            f"prod default failed to attach UvU Danmaku track: sid={danmaku_sid}"
        )
        time.sleep(0.35)
        debug_val = ipc3.get_prop("user-data/uvu-osd-debug")
        assert debug_val is None, f"expected no user-data/uvu-osd-debug in default prod mode, got {debug_val!r}"
        ipc3.cmd("quit")
        ipc3.close()
        p3.wait(timeout=5)
        print("  PASS default production mode emits zero user-data/uvu-osd-debug IPC")
    except Exception:
        p3.kill()
        out, _ = p3.communicate()
        print("mpv3 stdout/stderr:\n", out)
        raise

    # 4) Missing daemon anti-hijack check: pressing M/C when daemon is not running MUST NOT hijack arrow keys!
    sock4 = os.path.join(td, f"mpv4_{os.path.basename(mpv_bin)}_{os.getpid()}.sock")
    env_no_daemon = env_base.copy()
    env_no_daemon.pop("UVU_MPV_DAEMON", None)
    p4 = subprocess.Popen(
        [mpv_bin, "--no-config", "--vo=null", "--ao=null", "--pause=yes", "--keep-open=yes",
         f"--input-ipc-server={sock4}", f"--script={lua_script}", plain],
        env=env_no_daemon, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
    )
    try:
        ipc4 = IpcClient(sock4)
        time.sleep(0.4)
        ipc4.cmd("keypress", "M")
        time.sleep(0.15)
        t_before = ipc4.get_prop("time-pos") or 0.0
        ipc4.cmd("keypress", "RIGHT")
        deadline = time.time() + 3.0
        t_after = t_before
        while time.time() < deadline:
            t_after = ipc4.get_prop("time-pos") or 0.0
            if t_after > t_before + 1.0:
                break
            time.sleep(0.1)
        assert t_after > t_before + 1.0, (
            f"RIGHT arrow key was hijacked even though daemon was not started! before={t_before}, after={t_after}"
        )
        ipc4.cmd("quit")
        ipc4.close()
        p4.wait(timeout=5)
        print("  PASS !daemon_started guard prevents forced arrow-key hijacking")
    except Exception:
        p4.kill()
        out, _ = p4.communicate()
        print("mpv4 stdout/stderr:\n", out)
        raise


def resolve_mpv_bins(cli_bins):
    raw = []
    if cli_bins:
        for item in cli_bins:
            raw.extend(part.strip() for part in item.split(",") if part.strip())
    elif os.environ.get("UVU_MPV_BINS"):
        raw.extend(part.strip() for part in os.environ["UVU_MPV_BINS"].split(",") if part.strip())
    else:
        found = shutil.which("mpv")
        if not found:
            raise RuntimeError("No 'mpv' binary found in PATH; pass --mpv-bins or set UVU_MPV_BINS")
        raw.append(found)

    resolved = []
    for cand in raw:
        path = shutil.which(cand) if os.sep not in cand else cand
        if not path or not os.path.isfile(path):
            raise RuntimeError(f"Expected mpv binary not found: {cand}")
        if path not in resolved:
            resolved.append(path)
    return resolved


def main():
    parser = argparse.ArgumentParser(description="Portable vanilla mpv integration test suite")
    parser.add_argument(
        "--mpv-bins",
        action="append",
        help="Comma-separated or repeated mpv binary paths (default: UVU_MPV_BINS or shutil.which('mpv'))",
    )
    args = parser.parse_args()

    if not shutil.which("ffmpeg"):
        raise RuntimeError("ffmpeg not found in PATH; required to synthesize test streams")

    root = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
    lua_script = os.path.join(root, "desktop-mpv-plugin", "uvu_plugin.lua")
    daemon_dir = os.path.join(root, "desktop-mpv-plugin", "daemon")
    mpv_bins = resolve_mpv_bins(args.mpv_bins)

    srv = QuietHTTPServer(("127.0.0.1", 0), MockHandler)
    port = srv.server_address[1]
    t = threading.Thread(target=srv.serve_forever, daemon=True)
    t.start()

    try:
        with tempfile.TemporaryDirectory() as td:
            env_daemon = os.environ.get("UVU_MPV_DAEMON", "").strip()
            if env_daemon:
                assert os.path.isfile(env_daemon), f"UVU_MPV_DAEMON does not exist: {env_daemon}"
                daemon_bin = env_daemon
            else:
                daemon_bin = os.path.join(td, "uvu-mpv-daemon")
                subprocess.run(["go", "build", "-o", daemon_bin, "."], cwd=daemon_dir, check=True)

            videos = synthesize_videos(td)
            runtime_dir = os.path.join(td, "xdg-runtime")
            cache_dir = os.path.join(td, "cache")
            os.makedirs(runtime_dir, exist_ok=True)
            os.makedirs(cache_dir, exist_ok=True)

            env = os.environ.copy()
            env["XDG_RUNTIME_DIR"] = runtime_dir
            env["UVU_CACHE_DIR"] = cache_dir
            env["UVU_MPV_DAEMON"] = daemon_bin
            env["UVU_DANDANPLAY_BASE_URL"] = f"http://127.0.0.1:{port}"
            env["UVU_BANGUMI_BASE_URL"] = f"http://127.0.0.1:{port}"
            env["UVU_BANGUMI_NEXT_URL"] = f"http://127.0.0.1:{port}/p1"
            env["UVU_PROMPT_CMD"] = "echo 葬送的芙莉莲"

            for mpv_bin in mpv_bins:
                run_suite_for_mpv(mpv_bin, lua_script, env, videos, td)
        print(f"ALL VANILLA MPV INTEGRATION TESTS PASSED ON {len(mpv_bins)} BINARY/BINARIES!")
    finally:
        srv.shutdown()


if __name__ == "__main__":
    main()
