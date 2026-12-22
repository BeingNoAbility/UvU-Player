-- UvU Danmaku & Bangumi Comment Plugin for Vanilla mpv (>= 0.37)
-- Thin IPC bridge: all heavy logic (16MB hash, Dandanplay, Bangumi, ASS/OSD math) lives in uvu-mpv-daemon.

local mp = require 'mp'
local utils = require 'mp.utils'
local options = require 'mp.options'
local has_mp_input, mp_input = pcall(require, 'mp.input')

local opts = {
    daemon_path = "",
    config_path = "",
    cache_dir = "",
    debug_state = false,
    key_comments = "C",
    key_manual = "M",
    key_danmaku = "D",
    key_offset_minus = "Alt+[",
    key_offset_plus = "Alt+]",
}
options.read_options(opts, "uvu_plugin")

local is_windows = package.config:sub(1, 1) == '\\'
local cmd_seq = 0
local hud_bindings_active = false
local predicted_hud = "none"
local daemon_started = false
local mp_input_active = false

local function file_exists(path)
    if not path or path == "" then return false end
    local info = utils.file_info(path)
    return info ~= nil and not info.is_dir
end

local function find_daemon_binary()
    local env_bin = os.getenv("UVU_MPV_DAEMON")
    if env_bin and env_bin ~= "" and file_exists(env_bin) then
        return env_bin
    end
    if opts.daemon_path and opts.daemon_path ~= "" and file_exists(opts.daemon_path) then
        return opts.daemon_path
    end

    local script_dir = mp.get_script_directory() or ""
    local exe_name = is_windows and "uvu-mpv-daemon.exe" or "uvu-mpv-daemon"
    local candidates = {}
    if script_dir ~= "" then
        local sep = is_windows and "\\" or "/"
        table.insert(candidates, script_dir .. sep .. exe_name)
        table.insert(candidates, script_dir .. sep .. "bin" .. sep .. exe_name)
        table.insert(candidates, script_dir .. sep .. "daemon" .. sep .. exe_name)
    end
    for _, c in ipairs(candidates) do
        if file_exists(c) then
            return c
        end
    end
    return exe_name
end

local function ensure_ipc_socket()
    local existing = mp.get_property("input-ipc-server")
    if existing and existing ~= "" then
        return existing
    end
    local pid = utils.getpid and utils.getpid() or math.random(10000, 99999)
    local sock
    if is_windows then
        sock = string.format("\\\\.\\pipe\\uvu-mpv-%d", pid)
    else
        local base = os.getenv("XDG_RUNTIME_DIR") or os.getenv("TMPDIR") or "/tmp"
        base = base:gsub("/+$", "")
        sock = string.format("%s/uvu-mpv-%d.sock", base, pid)
    end
    local ok, err = mp.set_property("input-ipc-server", sock)
    if not ok then
        mp.msg.warn("uvu_plugin: failed to enable input-ipc-server (" .. tostring(err) .. ")")
        return nil
    end
    return sock
end

local function send_cmd(cmd, arg)
    cmd_seq = cmd_seq + 1
    local payload = utils.format_json({
        seq = cmd_seq,
        cmd = cmd,
        arg = arg or "",
    })
    mp.set_property("user-data/uvu-cmd", payload)
end

local hud_keys = {
    { "UP",        "uvu-hud-up",      "up" },
    { "DOWN",      "uvu-hud-down",    "down" },
    { "LEFT",      "uvu-hud-left",    "left" },
    { "RIGHT",     "uvu-hud-right",   "right" },
    { "PGUP",      "uvu-hud-pgup",    "pgup" },
    { "PGDWN",     "uvu-hud-pgdwn",   "pgdwn" },
    { "BS",        "uvu-hud-bs",      "bs" },
    { "ENTER",     "uvu-hud-enter",   "enter" },
    { "KP_ENTER",  "uvu-hud-kpenter", "enter" },
    { "ESC",       "uvu-hud-esc",     "esc" },
    { "TAB",       "uvu-hud-tab",     "tab" },
    { "p",         "uvu-hud-p",       "spoiler" },
    { "P",         "uvu-hud-P",       "spoiler" },
    { "r",         "uvu-hud-r",       "refresh" },
    { "R",         "uvu-hud-R",       "refresh" },
    { "k",         "uvu-hud-k",       "prompt" },
    { "K",         "uvu-hud-K",       "prompt" },
    { "1",         "uvu-hud-1",       "digit_1" },
    { "2",         "uvu-hud-2",       "digit_2" },
    { "3",         "uvu-hud-3",       "digit_3" },
    { "4",         "uvu-hud-4",       "digit_4" },
    { "5",         "uvu-hud-5",       "digit_5" },
    { "6",         "uvu-hud-6",       "digit_6" },
    { "7",         "uvu-hud-7",       "digit_7" },
    { "8",         "uvu-hud-8",       "digit_8" },
}

local function set_hud_bindings(enable)
    if enable and (not daemon_started or mp_input_active) then
        return
    end
    if enable == hud_bindings_active then return end
    hud_bindings_active = enable
    if enable then
        for _, item in ipairs(hud_keys) do
            local key, name, cmd = item[1], item[2], item[3]
            local flags = (cmd == "up" or cmd == "down" or cmd == "pgup" or cmd == "pgdwn") and { repeatable = true } or nil
            mp.add_forced_key_binding(key, name, function()
                if not daemon_started then
                    set_hud_bindings(false)
                    return
                end
                if cmd == "prompt" and predicted_hud == "manual_match" and
                   has_mp_input and mp_input and mp_input.get and
                   (os.getenv("UVU_PROMPT_CMD") or "") == "" then
                    mp_input_active = true
                    set_hud_bindings(false)
                    local default_kw = mp.get_property("user-data/uvu-search-kw") or ""
                    local ok_input, input_err = pcall(mp_input.get, {
                        prompt = "UvU 搜番关键词: ",
                        default_text = default_kw,
                        submit = function(text)
                            if mp_input.terminate then
                                pcall(mp_input.terminate)
                            end
                            if text and text:match("%S") then
                                send_cmd("prompt", text)
                            end
                        end,
                        closed = function()
                            mp_input_active = false
                            if predicted_hud ~= "none" and daemon_started then
                                set_hud_bindings(true)
                            end
                        end,
                    })
                    if not ok_input then
                        mp.msg.warn("uvu_plugin: mp.input.get failed (" .. tostring(input_err) .. "), falling back to daemon prompt")
                        mp_input_active = false
                        if predicted_hud ~= "none" and daemon_started then
                            set_hud_bindings(true)
                        end
                        send_cmd(cmd, "")
                    end
                    return
                end
                send_cmd(cmd, "")
            end, flags)
        end
    else
        for _, item in ipairs(hud_keys) do
            mp.remove_key_binding(item[2])
        end
    end
end

mp.observe_property("user-data/uvu-hud-mode", "native", function(_, val)
    local mode = (val == "comments" or val == "manual_match") and val or "none"
    predicted_hud = mode
    set_hud_bindings(mode ~= "none")
end)

-- Preserve primary j/v semantics while keeping internal UvU sub-add track isolated:
-- If user presses 'j' and lands on the injected UvU danmaku track when other primary tracks exist, skip over it cleanly.
local function cycle_sub_skip_danmaku(dir)
    local dm_sid = tonumber(mp.get_property_native("user-data/uvu-danmaku-sid")) or 0
    local tracks = mp.get_property_native("track-list") or {}
    local sub_count = 0
    for _, t in ipairs(tracks) do
        if t.type == "sub" and t.id ~= dm_sid then
            sub_count = sub_count + 1
        end
    end
    if dm_sid > 0 and sub_count == 0 then
        mp.osd_message("无内挂/外挂字幕轨道（按 D 开关弹幕）", 1.5)
        return
    end
    local was_on_dm = dm_sid > 0 and mp.get_property_number("sid") == dm_sid
    mp.commandv("cycle", "sub", dir)
    if dm_sid <= 0 or sub_count == 0 then return end
    local cur_sid = mp.get_property_number("sid")
    if cur_sid == dm_sid or (was_on_dm and cur_sid == nil) then
        mp.commandv("cycle", "sub", dir)
    end
end

-- Mirror j/J skipping logic for secondary subtitle cycling (Alt+j / Alt+J) so injected UvU danmaku track stays invisible.
local function cycle_secondary_sub_skip_danmaku(dir)
    local dm_sid = tonumber(mp.get_property_native("user-data/uvu-danmaku-sid")) or 0
    local cur_primary = mp.get_property_number("sid")
    local tracks = mp.get_property_native("track-list") or {}
    local sub_count = 0
    for _, t in ipairs(tracks) do
        if t.type == "sub" and t.id ~= dm_sid and t.id ~= cur_primary then
            sub_count = sub_count + 1
        end
    end
    if dm_sid > 0 and sub_count == 0 then
        mp.osd_message("无可选副字幕轨道（按 D 开关弹幕）", 1.5)
        return
    end
    local was_on_dm = dm_sid > 0 and mp.get_property_number("secondary-sid") == dm_sid
    mp.commandv("cycle", "secondary-sid", dir)
    if dm_sid <= 0 or sub_count == 0 then return end
    local cur_sec = mp.get_property_number("secondary-sid")
    if cur_sec == dm_sid or (was_on_dm and cur_sec == nil) then
        mp.commandv("cycle", "secondary-sid", dir)
    end
end

mp.add_key_binding(opts.key_comments, "uvu-toggle-comments", function()
    if not daemon_started then
        mp.osd_message("UvU 插件未运行", 1.5)
        return
    end
    if predicted_hud == "comments" then
        predicted_hud = "none"
        set_hud_bindings(false)
    else
        predicted_hud = "comments"
        set_hud_bindings(true)
    end
    send_cmd("toggle_comments", "")
end)

mp.add_key_binding(opts.key_manual, "uvu-toggle-manual", function()
    if not daemon_started then
        mp.osd_message("UvU 插件未运行", 1.5)
        return
    end
    if predicted_hud == "manual_match" then
        predicted_hud = "none"
        set_hud_bindings(false)
    else
        predicted_hud = "manual_match"
        set_hud_bindings(true)
    end
    send_cmd("toggle_manual", "")
end)

mp.add_key_binding(opts.key_danmaku, "uvu-toggle-danmaku", function()
    if not daemon_started then
        mp.osd_message("UvU 插件未运行", 1.5)
        return
    end
    send_cmd("toggle_danmaku", "")
end)

mp.add_key_binding(opts.key_offset_minus, "uvu-offset-minus", function()
    if not daemon_started then
        mp.osd_message("UvU 插件未运行", 1.5)
        return
    end
    send_cmd("offset_minus", "")
end)

mp.add_key_binding(opts.key_offset_plus, "uvu-offset-plus", function()
    if not daemon_started then
        mp.osd_message("UvU 插件未运行", 1.5)
        return
    end
    send_cmd("offset_plus", "")
end)

mp.add_key_binding("j", "uvu-cycle-sub-next", function()
    cycle_sub_skip_danmaku("up")
end)

mp.add_key_binding("J", "uvu-cycle-sub-prev", function()
    cycle_sub_skip_danmaku("down")
end)

mp.add_key_binding("Alt+j", "uvu-cycle-secondary-sub-next", function()
    cycle_secondary_sub_skip_danmaku("up")
end)

mp.add_key_binding("Alt+J", "uvu-cycle-secondary-sub-prev", function()
    cycle_secondary_sub_skip_danmaku("down")
end)

local function start_daemon()
    if daemon_started then return end
    local sock = ensure_ipc_socket()
    if not sock then return end

    local bin = find_daemon_binary()
    local pid = utils.getpid and utils.getpid() or 0
    local args = { bin, "--socket", sock, "--parent-pid", tostring(pid) }
    if opts.config_path ~= "" then
        table.insert(args, "--config")
        table.insert(args, opts.config_path)
    end
    if opts.cache_dir ~= "" then
        table.insert(args, "--cache-dir")
        table.insert(args, opts.cache_dir)
    end
    if opts.debug_state then
        table.insert(args, "--debug-state")
    end

    daemon_started = true
    mp.command_native_async({
        name = "subprocess",
        args = args,
        playback_only = false,
        capture_stdout = false,
        capture_stderr = false,
        detach = false,
    }, function(success, result, error)
        daemon_started = false
        set_hud_bindings(false)
        if not success then
            mp.msg.warn("uvu_plugin: daemon exited (" .. tostring(error) .. ")")
        end
    end)
end

start_daemon()
