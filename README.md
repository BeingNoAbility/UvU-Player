# UvU-Player

<p align="left">
  <img src="img/icon.png" alt="UvU-Player Logo" width="84" />
</p>

一个安静、好用的 **Android 手机 / Android TV 视频播放器**，以及一套配套的**弹幕与 Bangumi 评论插件**（同时支持挂进电脑上的原版 `mpv`）。

没有海报墙、没有多余推荐流，打开就能直接浏览并播放本地、SMB 和 WebDAV 里的视频；需要看弹幕和番剧评论时可以装完整版或在电脑 `mpv` 中挂载插件，不需要时也有完全不含插件的纯净版。

---

## 界面预览

### Android 手机端

| 大目录自然排序与快速跳转 | 播放界面（弹幕 + Bangumi 本集评论） | 5 大类折叠卡片设置 |
| :---: | :---: | :---: |
| <img src="img/screenshots/phone-browser.jpg" alt="手机端大目录快速索引" width="240" /> | <img src="img/screenshots/phone-player.jpg" alt="手机端弹幕与评论" width="240" /> | <img src="img/screenshots/phone-settings.jpg" alt="手机端折叠卡片设置" width="240" /> |

### Android TV 端（10-Foot 遥控器适配）

| 大目录浏览与方向右键快速跳转 | 10-Foot 双栏设置界面 |
| :---: | :---: |
| <img src="img/screenshots/tv-browser.jpg" alt="TV端快速跳转" width="420" /> | <img src="img/screenshots/tv-settings.jpg" alt="TV端设置界面" width="420" /> |

---

## 主要功能

### 播放器（Android 8.0+ 手机 & Android TV）
- **多来源直接播放**：支持本地目录、SMB2/3 局域网共享（边播边读不落盘）和 WebDAV（如 OpenList / AList / NAS），也支持从其他应用直接唤起播放。
- **继续观看与大目录浏览**：
  - 自动记录播放进度并保存观看位置的视频画面，点一下即可续播。
  - 遵循系统语言自然排序；遇到上百上千个文件夹的大目录时，手机端右侧会自动出现 `# A-Z` 索引条或可拖拽滚动轴，TV 端按遥控器**右键**即可呼出字母网格快速跳转。
- **高规格画质与全格式字幕**：
  - **非对称双核架构（100% 应用内播放，零外部播放器跳转）**：日常 95%+ 播放由增强型 **AndroidX Media3** 主核承接，`MediaCodec -> SurfaceView -> HWC` 零拷贝直出 4K HDR10 / HLG / 杜比视界（支持 DV Profile 7 经 MIT `libdovi` 实时转 8.1 或安全回退 HDR10），支持 HDMI 音频直通与 FFmpeg 音频软解、TV 无黑屏刷新率匹配；非 DV 设备上的 DV Profile 5、H.264 Hi10P、VC-1/RealVideo、RMVB/WMV/ASF/FLV 与有序章节 MKV 自动切换内置瘦身 **`libmpv`** 兼容核。
  - **独立字幕引擎**：内嵌/外挂 ASS 特效字幕（含并行 MKV 内嵌字体提取）、大体积蓝光 `.sup` PGS（按需二分流式读取不落盘）、DVD VobSub（`.idx+.sub`）与 SRT/VTT 均独立于视频解码管线，支持播放中无重启切换与 HDR 字幕/弹幕统一亮度压暗。
- **面向电视大屏的交互**：全站支持遥控器方向键，设置页分为清晰的 5 大类；对于精简掉系统文件选择器的电视盒子，也能直接添加并浏览本地路径。

### 两个 Android 构建版本
- **完整版（`full`）**：播放器 + 弹幕与 Bangumi 评论插件。自动结合文件特征与目录结构匹配弹幕和番剧单集评论/条目长评，支持楼中楼展开、剧透折叠、手动搜番换绑以及配置可选 HTTP/SOCKS5 网络代理。
- **纯净版（`pure`）**：纯播放器，编译与运行阶段均不包含弹幕、评论插件及对应网络匹配功能。

---

## 桌面端原版 `mpv` 插件使用说明

如果你想在电脑上用**原版 `mpv`（`>= 0.37`，Linux / macOS / Windows）**同时看弹幕和 Bangumi 评论，可以直接挂载本项目的桌面端插件，不需要修改或重编 `mpv`。

### 1. 准备插件文件

你可以从 Release 下载对应平台的压缩包，或本机安装 Go 1.22+ 后自行编译：

```bash
cd desktop-mpv-plugin/daemon
# Linux / macOS
go build -trimpath -ldflags="-s -w" -o ../uvu-mpv-daemon .

# Windows（隐藏后台黑框）
GOOS=windows GOARCH=amd64 go build -trimpath -ldflags="-s -w -H=windowsgui" -o ../uvu-mpv-daemon.exe .
```

### 2. 安装到 `mpv`

将 `desktop-mpv-plugin/uvu_plugin.lua`（重命名为 `main.lua`）与编译好的 `uvu-mpv-daemon` 放进同一个脚本子目录：

- **Linux / macOS**：`~/.config/mpv/scripts/uvu/`
  ```bash
  mkdir -p ~/.config/mpv/scripts/uvu
  cp desktop-mpv-plugin/uvu_plugin.lua ~/.config/mpv/scripts/uvu/main.lua
  cp desktop-mpv-plugin/uvu-mpv-daemon ~/.config/mpv/scripts/uvu/uvu-mpv-daemon
  ```
- **Windows**：`%APPDATA%\mpv\scripts\uvu\`（放入 `main.lua` 与 `uvu-mpv-daemon.exe`）

也可以不安装，直接命令行临时挂载测试：

```bash
mpv --script=desktop-mpv-plugin/uvu_plugin.lua /path/to/video.mkv
```

### 3. 常用快捷键

| 按键 | 功能 |
|---|---|
| `Shift+D` | 开启 / 关闭弹幕 |
| `Shift+C` | 打开 / 关闭画内 Bangumi 评论抽屉（支持切换单集短评 / 条目长评） |
| `Shift+M` | 打开手动选番菜单（直接用方向键或数字 `1`–`8` 选择，无需依赖输入法） |
| `Alt+[` / `Alt+]` | 弹幕时间偏移 `-0.5s` / `+0.5s` |
| 抽屉/菜单内 | `↑/↓` 移动，`←/→` 或 `Tab` 切标签，`Enter` 展开/确认，`P` 显示剧透，`K` 呼出自定义关键词输入，`R` 刷新，`Esc` 关闭 |

> **关于弹幕与主字幕共存**：当视频当前没有开启字幕时，插件使用字幕层挂载弹幕；一旦视频开启了任意内封/外挂主字幕（ASS / SRT / VTT / PGS），插件会自动切至 OSD 坐标叠字模式，不会顶掉你原本正在看的字幕。

### 4. 可选配置与网络代理

如需配置网络代理（支持 `http://host:port` 或 `socks5://host:port`）或调整弹幕样式、数据源，可在 `mpv` 配置目录新建 `script-opts/uvu_plugin.json`（例如 `~/.config/mpv/script-opts/uvu_plugin.json`）：

```json
{
  "networkProxyUrl": "http://127.0.0.1:7890",
  "bangumiSourcePreset": "GATEWAY",
  "danmakuEnabled": true,
  "danmakuOpacity": 0.88,
  "danmakuFontSize": 38
}
```

也支持通过环境变量临时覆盖（如 `UVU_NETWORK_PROXY`、`UVU_BANGUMI_SOURCE_PRESET`）。更多细节见 [desktop-mpv-plugin/README.md](desktop-mpv-plugin/README.md)。

---

## 技术实现与构建说明

<details>
<summary>展开查看模块划分、跨端架构与构建入口</summary>

### 仓库模块

| 目录 | 职责 |
|---|---|
| `player-core/` | 纯净播放器内核：Media3 主核 + 瘦身 `libmpv` 兼容核、零重复 C11 JNI 桥（复用 AAR 内 FFmpeg 9.0.2 / `libass 0.17.5` + MIT `libdovi`）、独立字幕引擎、SMB/WebDAV/本地媒体源、SQLDelight 播放记录、手机与 TV UI、`PlayerExtension` SPI |
| `plugin-anime-core/` | 纯 JVM 插件核心：弹弹 play 匹配签名、结构化媒体身份提取、Bangumi 归因与 BBCode 解析、弹幕防碰撞布局 |
| `plugin-anime/` | Android 扩展插件：通过 `ServiceLoader` 动态注入的弹幕（Atlas 渲染）与 Bangumi 评论抽屉 |
| `androidApp/` | Android & Android TV 应用壳工程（`full` / `pure` 双构建变体，`minSdk = 26`，`arm64-v8a` + `armeabi-v7a`） |
| `desktop-mpv-plugin/` | 桌面原版 `mpv` 插件：`uvu_plugin.lua` 桥接脚本 + Go 守护进程 `daemon/`（通过 `--input-ipc-server` 通信） |
| `spec/` & `scripts/` | 跨端 JSON Schema、黄金测试夹具、`check-parity.sh` 联动校验脚本与无头 `mpv` 集成测试 |

### 架构要点
- `:player-core` 与 `:plugin-anime` 无编译期耦合，`:androidApp` 通过 `PlayerExtension` SPI + `ServiceLoader` 动态挂载插件。
- Kotlin（Android 插件）与 Go（桌面 `mpv` 守护进程）以 `spec/` 作为共同行为契约，通过 `./scripts/check-parity.sh` 与 `spec/parity-matrix.md` 防止两端匹配和解析逻辑漂移。
- 详细编译环境、Android Release 签名、`libmpv` 双 ABI 重编及测试命令请查阅 [BUILD.md](BUILD.md) 与 [spec/parity-matrix.md](spec/parity-matrix.md)。

</details>

---

## 许可证与致谢

本项目以 [GNU General Public License v3](LICENSE)（GPLv3）发布，衍生自开源项目 [UnU-Player](https://github.com/weiyongzenqi/UnU-Player)：

```text
Copyright (C) 2026  BeingNoAbility <beingnoability@gmail.com>
Derived from UnU-Player (https://github.com/weiyongzenqi/UnU-Player)
Copyright (C) 2026  weiyongzenqi
```

- 二进制发行版包含 GPL 组件（`mpv`、`FFmpeg`），整体遵循 GPLv3；第三方依赖许可清单见应用内「设置 → 存储、诊断与关于 → 关于」及 [THIRD-PARTY-LICENSES.txt](THIRD-PARTY-LICENSES.txt)。
- 特别感谢上游项目 [UnU-Player](https://github.com/weiyongzenqi/UnU-Player)（`weiyongzenqi`）以及开源项目与服务：[AndroidX Media3](https://github.com/androidx/media)、[libdovi / dovi_tool](https://github.com/quietvoid/dovi_tool)、[mpv](https://github.com/mpv-player/mpv)、[FFmpeg](https://ffmpeg.org/)、[libass](https://github.com/libass/libass)、[libplacebo](https://code.videolan.org/videolan/libplacebo)、[dav1d](https://code.videolan.org/videolan/dav1d)、[Mbed TLS](https://github.com/Mbed-TLS/mbedtls)、[libmpv-android](https://github.com/jarnedemeulemeester/libmpv-android)、[mpv-android](https://github.com/mpv-android/mpv-android)、[弹弹 play](https://www.dandanplay.com/)、[Bangumi](https://bgm.tv/)、[Kotlin](https://kotlinlang.org/)、[Jetpack Compose](https://developer.android.com/compose)、[OkHttp](https://square.github.io/okhttp/)、[Ktor](https://ktor.io/)、[SMBJ](https://github.com/hierynomus/smbj)、[RE2/J](https://github.com/google/re2j)、[SQLDelight](https://sqldelight.github.io/sqldelight/)、[Coil](https://coil-kt.github.io/coil/)。部分前期弹幕设计参考了 [NipaPlay-Reload](https://github.com/AimesSoft/NipaPlay-Reload)。
