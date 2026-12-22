# UvU-Player

<p align="left">
  <img src="img/icon.png" alt="UvU-Player Logo" width="84" />
</p>

一个安静、好用的 **Android 手机 / Android TV 视频播放器**，以及一套配套的**弹幕与 Bangumi 评论插件**。

没有海报墙、没有多余推荐流，打开就能直接浏览并播放本地、SMB 和 WebDAV 里的视频；需要看弹幕和番剧评论时可以装完整版（`full`），不需要时也有完全不含插件的纯净版（`pure`）。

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
- **完整版（`full`）**：播放器 + 独立弹幕扩展（`:ext-danmaku`）与独立评论扩展（`:ext-comment`），默认装配纯 JVM 弹弹 play 弹幕源（`:source-dandanplay`）与 Bangumi 评论源（`:source-bangumi`）。自动结合文件流式指纹与目录结构匹配弹幕与评论，支持楼中楼展开、剧透折叠、手动搜番/置空换绑以及可选 HTTP/SOCKS5 网络代理。
- **纯净版（`pure`）**：纯播放器，编译与运行阶段均不包含弹幕、评论扩展及任何第三方数据源。

---

## 桌面端原版 `mpv` 插件

> [!NOTE]
> 原先位于本仓库内的桌面端原版 `mpv` 外挂插件（Linux / macOS / Windows）已迁出交由独立团队单独维护与发版（历史归档快照见标签 `archive/desktop-mpv-final`）。本仓库专注 **Android 手机 / Android TV 播放器与播放器插件**——**Android 应用内置的 `libmpv` 兼容播放内核完全保留不受影响**。

---

## 技术实现与构建说明

<details>
<summary>展开查看模块划分、插件架构与构建入口</summary>

### 仓库模块（9 模块零耦合拓扑）

| 目录 | 职责 |
|---|---|
| `player-core-spi/` | 100% 领域无关的播放器扩展与媒体源契约（`PlayerExtension`、`MediaSourceProvider`、流式窗口读取、单飞摘要记忆化、`SessionSignalBus`） |
| `player-core-ui-kit/` | 手机 / 10-Foot TV 共用 Material 3 UI 与 D-Pad 焦点组件库 |
| `player-core/` | 纯净播放器内核：Media3 主核 + 瘦身 `libmpv` 兼容核、C11 JNI 桥（复用 Maven Central `libmpv:1.1.0` 内 FFmpeg 9.0.2 / `libass 0.17.5` + MIT `libdovi`）、独立字幕引擎、SMB/WebDAV/本地媒体源、SQLDelight 播放记录、加密备份、TV 扫码助手与手机/TV 界面 |
| `ext-source-spi/` | 纯 JVM 多源弹幕/评论契约与声明式设置 Schema（零 Android 依赖、零具体平台耦合） |
| `ext-danmaku/` | 通用弹幕扩展宿主（`PlayerExtension`）：Atlas 渲染引擎、内置本地旁挂弹幕源、多源优先级回落调度与能力自适应 UI |
| `ext-comment/` | 通用评论扩展宿主（`PlayerExtension`）：单活多源切换、防 SSRF 流式图片管道、双粒度评论面板与声明式设置 |
| `source-dandanplay/` | 纯 JVM 弹弹 play 弹幕源实现（`ServiceLoader` 装配） |
| `source-bangumi/` | 纯 JVM Bangumi 评论源实现（`ServiceLoader` 装配） |
| `androidApp/` | Android & Android TV 应用壳工程（`full` / `pure` 双构建变体，`minSdk = 26`，`arm64-v8a` + `armeabi-v7a`） |
| `spec/` & `scripts/` | 插件 SPI / 扩展设置 JSON Schema、黄金回归测试夹具、`check-contracts.sh` 9 模块零耦合门禁、`verify-libmpv-aar.sh` 原生制品门禁与 `adb-debug.py` 真机调试 CLI |

### 架构要点
- `:player-core*` 零依赖任何 `:ext-*` / `:source-*`，`:ext-danmaku` 与 `:ext-comment` 互不依赖且源码零耦合具体平台，`:androidApp` 在 `full` 变体通过 `ServiceLoader` 动态装配全部扩展与数据源，第三方弹幕源/评论源可直接平级接入。
- `spec/schemas/` 与 `spec/fixtures/` 配合 `./scripts/check-contracts.sh` 守卫 9 模块零耦合边界、SPI `@Composable` R8 安全门禁、Schema 投影与核心匹配/解析回归基线。
- 详细编译环境、Android Release 签名、`libmpv` 双 ABI 校验及测试命令请查阅 [BUILD.md](BUILD.md)。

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
