# UvU Desktop `mpv` Plugin (`uvu_plugin.lua` + `uvu-mpv-daemon`)

A cross-platform plugin for vanilla upstream **`mpv >= 0.37`** (Linux / macOS / Windows) without modifying `mpv` binaries.

## Build Daemon

```bash
cd desktop-mpv-plugin/daemon
go build -o ../uvu-mpv-daemon .
# Windows GUI subsystem build (no black console window):
# GOOS=windows GOARCH=amd64 go build -ldflags="-s -w -H=windowsgui" -o ../uvu-mpv-daemon.exe .
```

## Install into `mpv`

Copy `uvu_plugin.lua` and the compiled `uvu-mpv-daemon` (or `.exe`) into your `mpv/scripts/` directory (or load temporarily with `--script=/path/to/desktop-mpv-plugin/uvu_plugin.lua`).

```bash
mkdir -p ~/.config/mpv/scripts/uvu
cp desktop-mpv-plugin/uvu_plugin.lua ~/.config/mpv/scripts/uvu/main.lua
cp desktop-mpv-plugin/uvu-mpv-daemon ~/.config/mpv/scripts/uvu/uvu-mpv-daemon
```

## Keybindings

| Key | Action |
|---|---|
| `Shift+C` (`C`) | Toggle Bangumi episode comments / long reviews OSD drawer |
| `Shift+M` (`M`) | Open IME-free 8-candidate manual match selector (Danmaku & Bangumi) |
| `Shift+D` (`D`) | Toggle Danmaku on/off |
| `Alt+[` / `Alt+]` | Adjust Danmaku time offset `-0.5s` / `+0.5s` |
| Inside HUD (`C` / `M`) | `↑/↓` select, `←/→`/`Tab` switch tab/target, `1-8` instant pick, `Enter` expand/confirm, `P` toggle spoiler, `K` optional OS keyword prompt, `R` refresh, `Esc` close |

## Rendering Architecture

- **`sub-add` Mode**: Used **only** when `sid == no` (no active primary subtitle track) and `sub-visibility` is enabled.
- **`osd-pos` Mode**: Automatically used whenever **any** primary subtitle track (ASS/SRT/VTT/PGS) is active or subtitles are hidden via `v`, rendering real-time `\pos(x,y)` `osd-overlay("ass-events")` in the top 78% region without displacing `sid`.

## Configuration & Optional Proxy

Optional JSON settings are loaded from `<UserConfigDir>/mpv/script-opts/uvu_plugin.json` (e.g. `~/.config/mpv/script-opts/uvu_plugin.json`), and can be overridden via environment variables:

- `UVU_NETWORK_PROXY`: Optional `http://host:port` or `socks5://host:port` proxy for Danmaku / Bangumi requests
- `UVU_BANGUMI_SOURCE_PRESET`: `GATEWAY` (default), `OFFICIAL`, or `CUSTOM`
- `UVU_DANDANPLAY_USE_PROXY` / `UVU_DANDANPLAY_BASE_URL` / `UVU_DANDANPLAY_APP_ID` / `UVU_DANDANPLAY_APP_SECRET`
- `UVU_CACHE_DIR`: Override local match & review cache directory
