# UvU Cross-Platform Anime Plugin Parity Matrix

This document defines what **MUST** remain identical across Android (`:plugin-anime-core` + `:plugin-anime`) and Desktop Vanilla `mpv` (`desktop-mpv-plugin/daemon` + `uvu_plugin.lua`), and what intentionally diverges to achieve the best UX on each platform.

---

## 1. Strictly Equivalent (Enforced by `spec/fixtures/*.json`)

| Capability | Golden Fixture | Android Owner | Desktop `mpv` Owner |
|---|---|---|---|
| Episode / Season / `SxxExx` extraction | `spec/fixtures/episode_extract.json` | `:plugin-anime-core` (`EpisodeNumberExtractor`) | `daemon/extract` (`ExtractEpisode`, `ExtractSeason`, `FormatSxxExx`) |
| Structured media identity signals (hierarchy, season, movie, bilingual titles) | `spec/fixtures/media_identity_signals.json` | `:plugin-anime-core` (`MediaIdentityExtractor`) | `daemon/extract` (`ExtractMediaIdentity`) |
| Filename keyword cleaning (ext, tags, 40-char cap) | `spec/fixtures/episode_extract.json` | `:plugin-anime-core` (`DanmakuMatcher.cleanSearchKeyword`) | `daemon/extract` (`CleanSearchKeyword`) |
| Dandanplay v2 `X-Signature` + MD5/SHA-256 + 16 MiB cap | `spec/fixtures/dandanplay_signature.json` | `:plugin-anime-core` (`DandanplaySignature`) + `:player-core` streaming MD5 | `daemon/dandan` (`Sign`, `PrefixMD5AndSize`) |
| Bilibili XML danmaku parsing & mode/color normalization | `spec/fixtures/bili_xml.json` | `:plugin-anime-core` (`BiliXmlParser`) | `daemon/danmaku` (`ParseBiliXML`) |
| Anime season disambiguation & episode matching | `spec/fixtures/danmaku_match_rules.json` | `:plugin-anime-core` (`DanmakuMatcher`) | `daemon/match` (`ExtractExplicitSeason`, `SelectAnimeForSeason`, `LocateEpisode`) |
| Standalone Bangumi attribution & episode coordinate mapping | `spec/fixtures/bangumi_attribution.json` | `:plugin-anime-core` (`StandaloneBangumiAttributionResolver`) | `daemon/bangumi` (`DisambiguateCandidates`, `ResolveEpisodeFromList`) |
| BBCode AST + safe URL/photo + sticker recognition | `spec/fixtures/bbcode_parse.json` | `:plugin-anime-core` (`BangumiBbCodeParser`) | `daemon/bangumi` (`ParseBBCode`) |
| Scroll & fixed danmaku lane allocation algorithms | `spec/fixtures/danmaku_layout.json` | `:plugin-anime-core` (`ScrollLaneAllocator`, `FixedLaneAllocator`) | `daemon/danmaku` (`ScrollLaneAllocator`, `FixedLaneAllocator`) |
| Shared defaults & HTTPS/bounds invariants | `spec/schemas/settings.schema.json` | `:plugin-anime` (`AnimePluginSettings`) | `daemon/config` (`DefaultConfig`) |

---

## 2. Intentional Platform Divergence

| Dimension | Android / Android TV (`:player-core` + `:plugin-anime`) | Desktop Vanilla `mpv` (`uvu_plugin.lua` + `uvu-mpv-daemon`) |
|---|---|---|
| Host integration | `PlayerExtensionHost` SPI (`StateFlow<Long>` `positionMs` + low-freq `playbackState`) | External IPC client over `--input-ipc-server` with EOF + `--parent-pid` watchdog |
| Danmaku rendering | `AndroidAtlasDanmakuEngine` (GPU texture atlas + API 26–28 bitmap fallback, TV low-RAM caps) | Dual-mode: `sub-add` `.ass` ONLY when `sid == no`; frame-interpolated `osd-pos` (`osd-overlay("ass-events")`) with `1920x1080` fallback when `--vo=null` or any primary subtitle exists |
| Primary subtitle safety | Isolated Compose Canvas above `SurfaceView` | Main `sid` never displaced (`j`/`v` track switches trigger immediate mode switch without losing danmaku) |
| Episode comments UI | Mobile: portrait below-player tab + landscape side drawer; TV: high-contrast D-Pad drawer with decoded image size cap | Interactive in-video `osd-overlay("ass-events")` drawer (`C` toggle, arrow keys browse/expand spoilers `[mask]`, episode vs review tabs) |
| Manual search UX | IME text field in `ManualMatchDialog` (Compose) + D-Pad navigation | Fullscreen-safe IME-free 8-candidate selector (`M`), optional OS input dialog only on explicit `K` keypress |
| Local persistence | SQLDelight `uvu_pure.db` (pure player history/sources) + plugin match cache file/pref | Daemon local JSON cache under XDG cache / config dir (`manual_matches.json`, attribution cache) |
