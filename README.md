# UvU-Player

**简体中文** | [English](README.en.md)

<p align="left">
  <img src="img/icon.png" alt="UvU-Player Logo" width="84" />
</p>

一款安静、直接的 **Android 手机 / 平板 / Android TV 视频播放器**。

没有信息流推荐、没有广告、没有强制刮削海报墙——打开手机目录、家里的 NAS 或网盘，点开就能直接看；想看番剧时，也可以在完整版里顺手开启弹幕和剧集评论。

---

## 界面预览

### Android 手机端

| 清爽大目录浏览与快速定位 | 播放界面（弹幕 + 剧集评论） | 清晰的分组设置 |
| :---: | :---: | :---: |
| <img src="img/screenshots/phone-browser.jpg" alt="手机端目录浏览" width="240" /> | <img src="img/screenshots/phone-player.jpg" alt="手机端播放界面" width="240" /> | <img src="img/screenshots/phone-settings.jpg" alt="手机端设置界面" width="240" /> |

### Android TV 端（遥控器大屏适配）

| 大目录浏览与方向右键快速跳转 | 电视双栏设置界面 |
| :---: | :---: |
| <img src="img/screenshots/tv-browser.jpg" alt="TV端目录浏览" width="420" /> | <img src="img/screenshots/tv-settings.jpg" alt="TV端设置界面" width="420" /> |

---

## 下载怎么选？

支持 **Android 8.0 及以上**的手机、平板与 Android TV，内置中文与英文界面。前往 [Releases](https://github.com/BeingNoAbility/UvU-Player/releases) 按下面两步选安装包即可：

1. **选功能版本**
   - **完整版（`full`）**：包含播放器本体 + 弹幕 + 剧集评论，适合追番、看动画或需要弹幕评论的用户。
   - **纯净版（`pure`）**：只有纯粹的本地 / 局域网 / 网盘播放器，不含任何弹幕、评论或在线社区模块。
2. **选设备架构**
   - **绝大多数手机、平板、64 位电视**：选带 **`arm64-v8a`** 的安装包。
   - **较老的 32 位电视盒子 / 电视**：选带 **`armeabi-v7a`** 的安装包。

> GitHub 发行版可与 Google Play 纯净版在同一台设备上共存，且两边可以通过加密备份文件自由迁移设置与记录。

---

## 好用的日常功能

### 打开就能播：手机、U 盘、NAS、网盘都支持
- **想看哪里的视频都行**：支持本机文件夹、电视盒子直连 U 盘/移动硬盘、家里电脑/NAS 局域网共享（SMB）以及 OpenList / AList / 私有 NAS 网盘（WebDAV）。
- **绝不改动你的片源**：所有添加进来的视频目录都严格只读，不会修改、重命名、删除你的影片，也不会在你的文件夹里生成杂七杂八的缓存文件。
- **几百上千集也好找**：支持列表模式与大封面网格模式（自动读取目录里的封面图）、收藏常用目录、自然集数排序、目录内搜索与自动进入单季子文件夹；大目录下手机右侧可按字母直接定位，电视端按遥控器**右键**即可弹出字母快速跳转。
- **继续观看**：自动记住看到哪一秒并保存画面缩略图，点开即可续播；如果你不需要保留观看足迹，也可以在设置里一键关闭记录历史。

### 画面、字幕与声音都省心
- **几乎啥片都能顺畅播**：4K HDR、杜比视界、蓝光原盘封装及各类老格式都能直接播；遇到罕见冷门音视频编码时会自动切换到内置兼容内核，尽量不黑屏、不无声，播放中也随时可以手动切换。
- **特效字幕与蓝光字幕全拿捏**：支持动漫常见的特效字幕（自动提取内嵌字体，也可导入自己的字体文件）、蓝光/DVD 图形字幕、同目录外挂字幕自动挂载、双语上下双字幕；字号、颜色、位置、时间微调都能实时改，看 HDR 影片时还能柔和压暗字幕和弹幕亮度，晚上看不刺眼。
- **耳机、电视喇叭、功放都好听**：支持把 5.1 / 7.1 多声道智能转换成适合耳机和电视双扬声器的立体声，并可选人声增强与夜间音量平衡；接家庭影院功放时支持音频源码直通，如果电视或功放不支持当前音轨，会自动切回本机解码出声，不再报错静音。

### 为追番与连续看剧打磨的小细节
- **按文件夹记住偏好**：不同番剧或剧集目录可以各自记住倍速、音轨、字幕轨和片头片尾跳过时间，换一部看互不干扰。
- **追番顺手工具**：支持一键跳过片头/片尾（自动识别视频章节，也可手动设定秒数）、A-B 区间循环复读、播完本集自动下一集/循环/退出、定时关闭、画面截图保存到相册与小窗画中画。
- **手机手势 & 电视遥控器**：
  - 手机支持双击快退/暂停/快进（连点累加）、滑动调进度/亮度/音量、自定义长按临时倍速、双指缩放与防误触锁屏。
  - Android TV 全界面适配遥控器方向键，并自带**手机扫码助手**——用手机浏览器扫电视二维码，就能直接给电视填 NAS 地址密码或传备份，不用再拿遥控器一个字母一个字母按。

### 弹幕与剧集评论（完整版）
- **开箱即用**：内置默认网关，装好即可自动匹配弹幕与分集评论，也可以随时切换官方直连、自建网关或导入本地弹幕文件。
- **观感克制好用**：进度条自带弹幕高能密度曲线，一眼看出名场面在哪；支持同屏上限、刷屏合并、关键词屏蔽、剧透折叠、楼中楼与评论配图查看；如果匹配不准或根本不想看，可以随时手动搜番、直接填 ID，或一键设为「无弹幕 / 无评论」。

### 也能当其他 App 的外部播放器
- 直接从文件管理器、网盘工具或追番 App 里点视频并选择用 UvU-Player 打开，不绕回首页、按返回键直接回到原 App。
- 自动接管调用方传来的同目录外挂字幕、外挂音轨、弹幕与续播进度，默认不污染你的「继续观看」记录。

### 跨设备同步与隐私
- **加密备份 & 独立云同步**：支持用口令加密导出/导入 `.uvubak` 备份文件，也支持单独配置 WebDAV 加密云同步（与只读媒体源完全隔离，电视端可扫码快速配置），轻松在手机和电视之间同步设置与观看进度。
- **安静克制**：无广告、无数据统计追踪；保存的网盘/NAS 密码由系统安全芯片加密保管；诊断日志默认关闭，导出反馈包时会自动抹去敏感信息。

---

## 技术细节与源码构建（默认折叠）

以下内容面向进阶用户、NAS/网关折腾玩家与开发者，日常使用无需了解。

<details>
<summary><strong>技术规格：双核播放、字幕引擎、音频与网络协议</strong></summary>

### 非对称双核播放与确定性路由
- **AndroidX Media3 主核**：承接绝大多数常规播放，经 `MediaCodec → SurfaceView → HWC` 零拷贝输出 4K HDR10、HLG 与杜比视界（支持 DV Profile 8.1、硬件 DV Profile 5，以及基于 MIT `libdovi` 的 DV Profile 7 实时转 8.1 / 安全回落 HDR10）；支持 HLS（`.m3u8`）与 DASH（`.mpd`）自适应流、HDMI 音频源码直通（自动 / 强制 / 关闭，直通初始化失败时原地降级内置 FFmpeg 软解 PCM 输出）、音频延迟、软件增益、夜间 DRC 以及 Android TV 刷新率匹配（仅无黑屏 / 强制匹配 / 关闭）。
- **内置 `libmpv 1.1.0` 兼容核**：播前轻量容器/音轨探测确定性接管非杜比视界设备的 DV Profile 5（`libplacebo` 色彩重塑）、H.264 10-bit（Hi10P）、VC-1 / RealVideo、无硬解设备的 AV1（`dav1d` 多线程软解）、RMVB / WMV / ASF / FLV、主核不支持的罕见音轨以及有序章节/片段链接 MKV；播放中支持单次手动双向切核，遇主核不支持的音视频轨自动回落。
- **MPV 回环代理优化**：本地回环 `LoopbackRangeBridge` 采用按单次播放、单条目隔离的 `HttpRangeSharedState`（原子共享跨源 302 CDN 直链与内容长度，CAS 驱逐与 ABA 防护、`429` 限流退避不放大源站请求、Seek `abort()` 不误清缓存）。

### 独立多格式字幕与音频管线
- **字幕引擎**：独立于视频解码管线，换轨不重载视频；集成 `libass 0.17.5` 渲染 ASS / SSA 特效字幕（支持并行 MKV 内嵌字体提取及导入 `.ttf` / `.otf` / `.ttc` 自定义字体），支持蓝光 `.sup` PGS（按需流式二分读取不落盘）、DVD VobSub（`.idx` + `.sub`）、SRT / WebVTT 与 MP4 `tx3g`；支持简/繁/严格同名自动选轨、双语副字幕、音轨与字幕正则自动匹配及 HDR 字幕/弹幕统一压暗。
- **音频处理**：基于 C11 JNI 复用 `libmpv` 内置 FFmpeg 9.0.2 实现 5.1/7.1 智能下混立体声与人声增强，并支持 AC-3 / E-AC-3 / DTS / TrueHD / FLAC 等多编码软解兜底。

### 媒体源协议与只读隔离
- **本地与外置存储**：支持 Android SAF（`ACTION_OPEN_DOCUMENT_TREE`）及无系统文件选择器设备上的直连本机/USB 目录路径；点击播放前在 IO 线程快速校验文件/SAF 可读性，失效文件零黑屏即时反馈。
- **SMB2/3**：基于 SMBJ 应用层边播边读不落盘，支持访客/匿名、NTLM 凭据、局域网 NSD 发现、可选 SMB3 传输加密及有界断网重连退避；媒体源严格 4 层只读隔离（不具备写接口、不发起写请求）。
- **WebDAV**：兼容 OpenList、AList 与私有 NAS，支持 Basic / Digest 鉴权、单连接独立自签 HTTPS 证书与自定义请求头，自动识别跨源 302 签名直链并在 `401/403/410` 过期时无感回源续链；所有媒体源同样严格只读。

</details>

<details>
<summary><strong>外部播放器协议、安全防线与加密备份规范</strong></summary>

### 外部拉起与 Intent 互操作（`ExternalPlayerActivity`）
- 独立宿主直接运行在调用方任务栈顶，按返回键一步直回调用方；全进程保持单一活跃播放引擎避免硬件解码器冲突；外部播放默认开启无痕策略（不写入继续观看与匹配历史）。
- **支持协议**：`ACTION_VIEW` 支持 `content://`、`file://`、`http(s)://`（视频 MIME、`.m3u8`、`.mpd` 及常见视频后缀）以及 `smb://`、`webdav(s)://`、`dav(s)://` 直链；`ACTION_SEND` 支持分享视频文件（`video/*`）与合规媒体链接（`text/plain`）。
- **标准参数兼容**：支持 `title`、`position` / `from_start`、`headers` / `http_headers`、`video_list`、`subs` / `subs.name` / `subtitles_location`、`audios` / `audios.name`、`danmaku` / `danmaku_url`、外部作品元数据线索，以及退出时经 `return_result` 回传播放位置、时长与结束原因；支持通过三因子校验为外部 `content://` 与本地回环代理发现同目录外挂字幕。

### 安全边界与隐私设计
- **凭据防混淆代理人**：外部 `smb://` 或 `webdav(s)://` / `dav(s)://` 命中本机已保存连接时，强制弹出显式确认框（TV 端默认聚焦「取消」），经用户确认才注入保存凭据；未命中或自带凭据的直链仅在纯内存临时会话中运行，绝不落盘。
- **请求头与目录隔离**：拦截对自家 `FileProvider` 及应用私有/系统受限路径的外部访问；HTTP 透传头走白名单清洗，跨源跳转自动剥离 `Authorization`、`Cookie`、`Proxy-Authorization`；评论配图管道强制 HTTPS、拦截私网/回环地址防 SSRF。
- **凭据存储、备份与扫码助手**：
  - 本地保存的 WebDAV / SMB 密码与扩展凭据统一由 Android Keystore（AES-256-GCM）加密存储；应用禁用系统云备份（`allowBackup="false"`）。
  - `.uvubak` 备份文件使用 PBKDF2-HMAC-SHA256（210,000 次迭代）+ AES-256-GCM 加密，可选是否包含密码与令牌；独立 WebDAV 加密备份同步同样加密上传，与只读媒体源彻底隔离。
  - TV 扫码助手仅绑定真实局域网网卡（自动排除 VPN 虚拟接口），采用一次性 Token + 6 位 PIN + 5 分钟超时自动关闭。
  - 支持配置全局扩展网络代理（`http://` / `socks5://`），仅作用于弹幕与评论源，不影响本地/局域网视频直连。
- **发行包名隔离**：GitHub Releases 使用 `io.github.beingnoability.uvuplayer.github`，Google Play 纯净版使用 `io.github.beingnoability.uvuplayer`，本地调试构建附加 `.debug` 后缀，互不覆盖。

</details>

<details>
<summary><strong>9 模块架构、SPI 插件体系与源码构建</strong></summary>

### 9 模块零耦合拓扑

| 模块目录 | 类型 | 职责 |
| --- | --- | --- |
| `player-core-spi/` | Android 库 | 领域无关的播放器扩展与媒体源 SPI（`PlayerExtension`、`MediaSourceProvider`、流式窗口读取、单飞指纹缓存、`SessionSignalBus`） |
| `player-core-ui-kit/` | Android 库 | 手机与 10-Foot TV 共用 Material 3 组件与 D-Pad 焦点交互库 |
| `player-core/` | Android 库 | 纯净播放器内核：Media3 主核与 `libmpv` 兼容核、C11 JNI 桥（复用 `libmpv` 内 FFmpeg / `libass` 与 `libdovi`）、独立字幕引擎、本地/SMB/WebDAV/外部媒体源、SQLDelight 播放库、`.uvubak` 加密备份与独立云同步、TV 扫码助手及手机/TV 界面 |
| `ext-source-spi/` | 纯 JVM 库 | 零 Android 依赖、零平台耦合的弹幕/评论源 SPI、媒体身份信号解析、连接测试契约与声明式设置 Schema |
| `ext-danmaku/` | Android 库 | 通用弹幕扩展宿主（Atlas 渲染、高能密度曲线、本地旁挂源、多源优先级回落） |
| `ext-comment/` | Android 库 | 通用评论扩展宿主（单活多源切换、防 SSRF 图片管道、竖屏伴生面板与侧边抽屉） |
| `source-dandanplay/` | 纯 JVM 库 | 弹弹 play 弹幕源实现（支持内置网关 / 自建 `cfdanban` / 官方直连 / 自定义 HTTPS，`ServiceLoader` 装配） |
| `source-bangumi/` | 纯 JVM 库 | Bangumi 番组计划评论源实现（支持内置网关 / 官方直连 / 自建 `cfdanban` / 自定义镜像，`ServiceLoader` 装配） |
| `androidApp/` | Android 应用 | 手机与 Android TV 应用壳工程（`full` / `pure` / `play` 变体，`minSdk = 26`，`arm64-v8a` / `armeabi-v7a` 分包） |

### 扩展装配与源码构建
- `:player-core*` 与 `:ext-*` / `:source-*` 编译期零耦合；`:ext-danmaku` 与 `:ext-comment` 互不依赖且不包含具体第三方平台硬编码；`full` 变体通过 `ServiceLoader` 动态装配扩展与数据源，第三方源可按 SPI 平级接入。
- 环境准备、原生制品校验、架构守卫与单测/契约门禁、Release 签名及真机调试说明请查阅 [BUILD.md](BUILD.md)。

</details>

---

## 赞助与支持

UvU-Player 为开源免费项目。如果它让你的日常观影和追番更省心，欢迎支持项目持续维护：

- **爱发电（Afdian）**：https://afdian.com/a/BeingNoAbility
- **Ko-fi**：https://ko-fi.com/beingnoability

---

## 许可证与致谢

本项目以 [GNU General Public License v3](LICENSE)（GPLv3）发布，衍生自开源项目 [UnU-Player](https://github.com/weiyongzenqi/UnU-Player)：

```text
Copyright (C) 2026  BeingNoAbility <beingnoability@gmail.com>
Derived from UnU-Player (https://github.com/weiyongzenqi/UnU-Player)
Copyright (C) 2026  weiyongzenqi
```

- 二进制发行版包含 GPL 组件（`mpv`、`FFmpeg`），整体遵循 GPLv3；完整第三方开源许可清单可在应用内「设置 → 存储、备份与关于 → 关于 UvU-Player 与开源致谢」（TV 端：「设置 → 存储与关于 → 关于 UvU-Player 与开源致谢」）或 [THIRD-PARTY-LICENSES.txt](THIRD-PARTY-LICENSES.txt) 查看。
- 感谢上游项目 [UnU-Player](https://github.com/weiyongzenqi/UnU-Player)（`weiyongzenqi`）以及以下开源项目与服务：[AndroidX Media3](https://github.com/androidx/media)、[libdovi / dovi_tool](https://github.com/quietvoid/dovi_tool)、[mpv](https://github.com/mpv-player/mpv)、[FFmpeg](https://ffmpeg.org/)、[libass](https://github.com/libass/libass)、[libplacebo](https://code.videolan.org/videolan/libplacebo)、[dav1d](https://code.videolan.org/videolan/dav1d)、[Mbed TLS](https://github.com/Mbed-TLS/mbedtls)、[libmpv-android](https://github.com/jarnedemeulemeester/libmpv-android)、[mpv-android](https://github.com/mpv-android/mpv-android)、[弹弹 play](https://www.dandanplay.com/)、[Bangumi](https://bgm.tv/)、[Kotlin](https://kotlinlang.org/)、[Jetpack Compose](https://developer.android.com/compose)、[OkHttp](https://square.github.io/okhttp/)、[Ktor](https://ktor.io/)、[SMBJ](https://github.com/hierynomus/smbj)、[RE2/J](https://github.com/google/re2j)、[SQLDelight](https://sqldelight.github.io/sqldelight/)、[Coil](https://coil-kt.github.io/coil/)。部分弹幕设计参考了 [NipaPlay-Reload](https://github.com/AimesSoft/NipaPlay-Reload)。
