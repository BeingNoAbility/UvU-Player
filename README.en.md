# UvU-Player

[简体中文](README.md) | **English**

<p align="left">
  <img src="img/icon.png" alt="UvU-Player Logo" width="84" />
</p>

A quiet, straightforward **video player for Android phones, tablets, and Android TV**.

No bloated poster walls, no recommendation feeds, no ads, and no tracking — open your local folders, home NAS, or cloud drives directly and press play. If you watch anime, the Full edition also adds optional danmaku and episode comments right inside the player.

---

## Screenshots

### Android Phone

| Clean Folder Browsing & Quick Jump | Playback with Danmaku & Comments | Organized Collapsible Settings |
| :---: | :---: | :---: |
| <img src="img/screenshots/phone-browser.jpg" alt="Phone folder browser" width="240" /> | <img src="img/screenshots/phone-player.jpg" alt="Phone player with danmaku and comments" width="240" /> | <img src="img/screenshots/phone-settings.jpg" alt="Phone settings" width="240" /> |

### Android TV (Remote-First 10-Foot UI)

| Large Folder Browsing & Quick Letter Jump | Two-Column TV Settings |
| :---: | :---: |
| <img src="img/screenshots/tv-browser.jpg" alt="TV folder browser" width="420" /> | <img src="img/screenshots/tv-settings.jpg" alt="TV settings" width="420" /> |

---

## Which Download Should I Pick?

UvU-Player supports **Android 8.0+** phones, tablets, and Android TV, with both English and Chinese interfaces. Head to [Releases](https://github.com/BeingNoAbility/UvU-Player/releases) and choose in two quick steps:

1. **Pick an edition**
   - **Full (`full`)**: Core player + danmaku + episode comments. Best if you watch anime or enjoy live comments.
   - **Pure (`pure`)**: Just the clean local / NAS / cloud video player — no danmaku, comment, or community modules included.
2. **Pick your device architecture**
   - **Most phones, tablets, and 64-bit TVs**: download **`arm64-v8a`**.
   - **Older 32-bit TV boxes and ARMv7 TVs**: download **`armeabi-v7a`**.

> GitHub Releases can be installed side by side with the Google Play pure edition on the same device, and you can freely move settings and watch history between them with encrypted backup files.

---

## Everyday Highlights

### Browse & Play Anything — Local, USB, NAS, or Cloud
- **All your folders in one place**: Play from phone storage, USB drives on TV boxes, home NAS / Windows network shares (SMB), and OpenList / AList / private NAS drives (WebDAV).
- **Strictly read-only media sources**: The player never modifies, renames, deletes, or drops extra files inside your video folders.
- **Effortless with huge libraries**: Switch between list view and large-cover grid view (automatically picks up folder cover art), bookmark favorite folders, sort episodes naturally, search inside folders, and auto-enter single-season subfolders. Jump through hundreds of items with the right-side A–Z bar on phones, or press **Right** on your TV remote for a quick letter grid.
- **Continue Watching**: Saves your exact playback position with frame thumbnails so you can pick right back up — or turn off watch history completely in Settings whenever you prefer.

### Hassle-Free High-Definition Video, Subtitles & Audio
- **Just plays**: Handles 4K HDR, Dolby Vision, Blu-ray rips, and older video formats smoothly. When a video uses an unusual audio or video track, it automatically switches to the built-in compatibility mode so you don't end up with a black or silent screen — and you can switch modes manually at any time.
- **Full subtitle flexibility**: Supports styled anime subtitles (with embedded fonts and custom font imports), Blu-ray and DVD image subtitles, bilingual dual subtitles, and automatic same-folder subtitle loading. Adjust size, color, position, and timing on the fly, and dim subtitles & danmaku gently during HDR scenes so they stay comfortable in a dark room.
- **Great sound on headphones, TVs, and AVRs**: Smart 5.1/7.1 downmix to stereo with optional dialogue boost for headphones and TV speakers, night-mode volume leveling, audio sync, and volume boost. Home theater HDMI passthrough automatically falls back to local decoding if your TV or receiver rejects a track instead of going silent.

### Built for Binge-Watching
- **Per-folder memory**: Each series folder remembers its own playback speed, audio track, subtitle track, and intro/outro skip timings without affecting other shows.
- **Smooth series controls**: One-tap skip intro/outro (via chapter markers or custom timers), A–B loop repeat, configurable end-of-episode action (auto-next, loop, or exit), sleep timer, frame screenshots saved to your gallery, and Picture-in-Picture.
- **Natural phone gestures & TV remote UX**:
  - Phones support double-tap rewind/pause/forward (tap repeatedly to add more seconds), drag to seek with chapter names, edge swipes for brightness/volume, customizable long-press speed, pinch to zoom, and screen lock.
  - Android TV is built around D-Pad navigation and includes a **Phone QR-Code Helper** — scan a QR code on your TV screen to type NAS addresses, enter passwords, or transfer backups right from your phone browser.

### Danmaku & Episode Comments (`full` Edition)
- **Ready out of the box**: Automatically matches anime danmaku and episode comments via the built-in gateway, or lets you switch to official endpoints, a self-hosted gateway, or local danmaku files.
- **Clean and customizable**: Shows a danmaku density curve right along the seekbar so you can spot highlight moments, with controls for opacity, speed, screen density, duplicate merging, keyword filters, spoiler folding, nested replies, and comment image viewing. Easily search manually, bind by ID, or mark any video as "No Danmaku" / "No Comments".

### Works Great as an External Player
- Open videos directly from file managers, cloud apps, or anime trackers — launches straight into playback without loading the home screen, and pressing Back returns directly to your previous app.
- Automatically picks up same-folder subtitles, extra audio tracks, external danmaku, and resume positions passed by the caller while keeping your Continue Watching list uncluttered.

### Cross-Device Sync & Privacy
- **Encrypted backups & optional cloud sync**: Export or restore password-encrypted `.uvubak` backups anytime, or enable isolated WebDAV encrypted backup sync (completely separate from your read-only media folders, with QR-code setup for TV) to keep settings and watch history in sync across devices.
- **Private by design**: No ads, no analytics, saved passwords protected by Android's secure keystore, and diagnostic logging stays off unless you turn it on (with personal data scrubbed automatically before sharing).

---

## Technical Details & Building from Source (Collapsed by Default)

The sections below cover internal architecture, protocols, security specs, and developer build details.

<details>
<summary><strong>Technical Specs: Playback Engines, Subtitles, Audio & Protocols</strong></summary>

### Asymmetric Dual-Engine Architecture & Deterministic Routing
- **AndroidX Media3 (Primary Engine)**: Handles most playback with zero-copy `MediaCodec → SurfaceView → HWC` output for 4K HDR10, HLG, and Dolby Vision (DV Profile 8.1, hardware DV Profile 5, plus real-time DV Profile 7 → 8.1 conversion / safe HDR10 fallback via MIT `libdovi`). Supports HLS (`.m3u8`) and DASH (`.mpd`) adaptive streams, HDMI audio passthrough (Auto / Force / Off, with in-place fallback to built-in FFmpeg PCM decoding on Sink initialization failure), audio delay, software gain, night DRC, and Android TV refresh-rate matching (Seamless Only / Always / Off).
- **Embedded `libmpv 1.1.0` (Compatibility Engine)**: Deterministic pre-play container & audio codec probing routes non-DV hardware DV Profile 5 (`libplacebo` tonemapping), H.264 10-bit (Hi10P), VC-1 / RealVideo, software AV1 (`dav1d`), RMVB / WMV / ASF / FLV, unsupported audio tracks, and ordered-chapter / segment-linked MKVs cleanly to `libmpv`. Supports per-session manual engine switching and automatic pre-first-frame runtime fallback when Media3 cannot decode audio or video tracks.
- **MPV Loopback Proxy**: `LoopbackRangeBridge` serves HTTP/WebDAV streams with per-load, per-entry `HttpRangeSharedState` (sharing cross-origin 302 CDN redirect URLs and probed content length across range requests with CAS eviction, ABA stale-write protection, `429` backoff without origin storms, and `abort()` isolation during seeks).

### Independent Subtitle & Audio Pipeline
- **Subtitle Engine**: Decoupled from video decoding so track switches never reload the video. Integrates `libass 0.17.5` for ASS/SSA (including parallel MKV embedded font extraction and `.ttf` / `.otf` / `.ttc` custom font import), streaming binary-search Blu-ray `.sup` PGS (zero full-file extraction), DVD VobSub (`.idx` + `.sub`), SRT / WebVTT, and MP4 `tx3g`. Includes simplified/traditional/strict-name auto matching, dual text subtitles, regex auto track selection, and unified HDR overlay dimming for subtitles and danmaku.
- **Audio Processing**: C11 JNI bridge reusing `libmpv`'s bundled FFmpeg 9.0.2 for 5.1/7.1 smart stereo downmix, dialogue boost, and multi-codec software audio decoding (AC-3, E-AC-3, DTS, TrueHD, FLAC, etc.).

### Media Source Protocols & Read-Only Isolation
- **Local & External Storage**: Supports Android SAF (`ACTION_OPEN_DOCUMENT_TREE`) and direct filesystem / USB paths for TV boxes lacking a system document picker. Pre-validates local/SAF readability on an I/O thread before launching `PlayerActivity` for instant missing-file feedback.
- **SMB2/3**: Pure userspace streaming via SMBJ with guest/anonymous and NTLM auth, LAN NSD discovery, optional SMB3 encryption, bounded reconnect backoff, and strict 4-layer read-only isolation.
- **WebDAV**: Compatible with OpenList, AList, and private NAS servers; supports Basic/Digest auth, per-connection self-signed HTTPS certificates, custom headers, cross-origin 302 signed URL renewal on `401/403/410`, and strict read-only isolation.

</details>

<details>
<summary><strong>External Intent Interoperability, Security & Cryptography</strong></summary>

### External Player Entry (`ExternalPlayerActivity`)
- Runs directly on top of the caller's task stack (Back returns immediately to the caller), shares a process-wide single active playback engine to avoid hardware codec contention, and defaults to incognito mode (does not pollute watch history or match caches).
- **Supported Intents & Schemes**: `ACTION_VIEW` for `content://`, `file://`, `http(s)://` (video MIME, `.m3u8`, `.mpd`, and common video extensions), plus `smb://`, `webdav(s)://`, and `dav(s)://` direct links; `ACTION_SEND` for shared `video/*` files and valid `text/plain` media URLs.
- **Caller Extras**: Supports `title`, `position` / `from_start`, `headers` / `http_headers`, `video_list`, `subs` / `subs.name` / `subtitles_location`, `audios` / `audios.name`, `danmaku` / `danmaku_url`, external metadata hints, and `return_result` playback position/duration/end-cause callbacks, plus verified sibling subtitle discovery for external `content://` and local loopback proxies.

### Security & Cryptography
- **Confused-Deputy Credential Guard**: External `smb://` or `webdav(s)://` / `dav(s)://` links that match a saved connection require explicit confirmation in an anti-clickjacking dialog (defaulting to Cancel focus on TV) before injecting saved credentials; unmatched or inline-credential links stay strictly inside ephemeral in-memory sessions.
- **Header & Path Isolation**: Blocks self-owned `FileProvider` and restricted app-private/system paths; sanitizes caller HTTP headers against an allowlist and strips `Authorization`, `Cookie`, and `Proxy-Authorization` across origins; enforces HTTPS-only anti-SSRF filtering in the comment image pipeline.
- **Storage, Backups & LAN Helper**:
  - Saved WebDAV/SMB passwords and extension tokens are encrypted via Android Keystore (AES-256-GCM); Android cloud backup is disabled (`allowBackup="false"`).
  - `.uvubak` archives use PBKDF2-HMAC-SHA256 (210,000 iterations) + AES-256-GCM with optional secret inclusion; isolated WebDAV backup sync uploads encrypted archives separately from read-only media sources.
  - TV Phone QR Helper binds only real LAN interfaces (excluding VPNs) with a single-use token, 6-digit PIN, and 5-minute auto-shutdown.
  - Optional global extension proxy (`http://` / `socks5://`) applies only to danmaku and comment sources without routing LAN/NAS video streams.
- **Application ID Isolation**: GitHub Releases use `io.github.beingnoability.uvuplayer.github`, Google Play pure uses `io.github.beingnoability.uvuplayer`, and local debug builds append `.debug` for clean side-by-side testing.

</details>

<details>
<summary><strong>9-Module Architecture, Plugin SPI & Building from Source</strong></summary>

### 9-Module Zero-Coupling Topology

| Module | Type | Responsibility |
| --- | --- | --- |
| `player-core-spi/` | Android Library | Domain-agnostic `PlayerExtension` & `MediaSourceProvider` SPI, streaming media window reads, single-flight fingerprint caching, `SessionSignalBus` |
| `player-core-ui-kit/` | Android Library | Shared Material 3 UI & 10-foot TV D-Pad focus interaction primitives |
| `player-core/` | Android Library | Pure playback core: Media3 & `libmpv` engines, C11 JNI bridge (reusing `libmpv` FFmpeg / `libass` and `libdovi`), independent subtitle engine, Local/SMB/WebDAV/External providers, SQLDelight storage, `.uvubak` backup & isolated sync, TV QR helper, Phone & TV UI |
| `ext-source-spi/` | Pure JVM Library | Android-free, platform-agnostic danmaku/comment source SPI, media identity parser, connection test contract & declarative settings schema |
| `ext-danmaku/` | Android Library | Generic danmaku host extension (Atlas renderer, density curve, local sidecar source, multi-source priority fallback) |
| `ext-comment/` | Android Library | Generic comment host extension (single-active multi-source switching, anti-SSRF image pipeline, portrait companion pane & side drawer) |
| `source-dandanplay/` | Pure JVM Library | Dandanplay danmaku source (`ServiceLoader` discovery; built-in gateway / self-hosted `cfdanban` / official / custom HTTPS) |
| `source-bangumi/` | Pure JVM Library | Bangumi episode comment source (`ServiceLoader` discovery; built-in gateway / official / self-hosted `cfdanban` / custom mirror) |
| `androidApp/` | Android App | Phone & Android TV application shell (`full` / `pure` / `play` flavors, `minSdk = 26`, `arm64-v8a` / `armeabi-v7a` ABI splits) |

### Extensibility & Building
- `:player-core*` has zero compile-time dependency on `:ext-*` or `:source-*`; `:ext-danmaku` and `:ext-comment` are mutually independent with no platform hardcoding; `full` assembles extensions and sources dynamically via `ServiceLoader`.
- See [BUILD.md](BUILD.md) for toolchain setup, native artifact verification, architecture guard & quality gates, release signing, and on-device debugging.

</details>

---

## Support the Project

UvU-Player is free and open source. If it makes your daily watching or anime sessions nicer, consider supporting ongoing development:

- **Afdian**: https://afdian.com/a/BeingNoAbility
- **Ko-fi**: https://ko-fi.com/beingnoability

---

## License & Acknowledgments

UvU-Player is licensed under the [GNU General Public License v3](LICENSE) (GPLv3), derived from the open-source project [UnU-Player](https://github.com/weiyongzenqi/UnU-Player):

```text
Copyright (C) 2026  BeingNoAbility <beingnoability@gmail.com>
Derived from UnU-Player (https://github.com/weiyongzenqi/UnU-Player)
Copyright (C) 2026  weiyongzenqi
```

- Binary releases include GPL components (`mpv`, `FFmpeg`) and are distributed under GPLv3. Full third-party license notices are available in-app (*Settings → Storage, Backup & About → About UvU-Player & Open Source Licenses*, or *Settings → Storage & About* on TV) and in [THIRD-PARTY-LICENSES.txt](THIRD-PARTY-LICENSES.txt).
- Thanks to the upstream project [UnU-Player](https://github.com/weiyongzenqi/UnU-Player) (`weiyongzenqi`) and the open-source projects and services that make UvU-Player possible: [AndroidX Media3](https://github.com/androidx/media), [libdovi / dovi_tool](https://github.com/quietvoid/dovi_tool), [mpv](https://github.com/mpv-player/mpv), [FFmpeg](https://ffmpeg.org/), [libass](https://github.com/libass/libass), [libplacebo](https://code.videolan.org/videolan/libplacebo), [dav1d](https://code.videolan.org/videolan/dav1d), [Mbed TLS](https://github.com/Mbed-TLS/mbedtls), [libmpv-android](https://github.com/jarnedemeulemeester/libmpv-android), [mpv-android](https://github.com/mpv-android/mpv-android), [Dandanplay](https://www.dandanplay.com/), [Bangumi](https://bgm.tv/), [Kotlin](https://kotlinlang.org/), [Jetpack Compose](https://developer.android.com/compose), [OkHttp](https://square.github.io/okhttp/), [Ktor](https://ktor.io/), [SMBJ](https://github.com/hierynomus/smbj), [RE2/J](https://github.com/google/re2j), [SQLDelight](https://sqldelight.github.io/sqldelight/), and [Coil](https://coil-kt.github.io/coil/). Parts of the danmaku design were inspired by [NipaPlay-Reload](https://github.com/AimesSoft/NipaPlay-Reload).
