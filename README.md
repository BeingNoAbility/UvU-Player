# UvU-Player

<p align="left">
  <img src="img/icon.png" alt="UvU-Player Logo" width="84" />
</p>

一款安静、直接的 **Android 手机 / Android TV 视频播放器**，采用简洁的目录浏览与双核播放设计，并可选配**弹幕与 Bangumi 剧集评论扩展**。

没有海报墙、没有信息流推荐，打开即可直接浏览并播放本地、SMB2/3 与 WebDAV 中的高清视频；同时支持作为外部播放器被其他应用直接调起。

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

## 下载与版本选择

UvU-Player 适用于 **Android 8.0+（API 26+）** 手机、平板与 Android TV，提供中文与英文界面。Releases 按**功能版本**与 **CPU 架构（ABI）** 独立分包（同时提供 `SHA256SUMS.txt` 校验文件）：

| 构建版本 | 包含内容 | 适用人群 |
| --- | --- | --- |
| **完整版（`full`）** | 核心播放器 + 弹幕扩展（默认装配本地旁挂与弹弹 play 源）+ 评论扩展（默认装配 Bangumi 番组计划源） | 看番剧/视频时需要弹幕与剧集评论的用户 |
| **纯净版（`pure`）** | 仅包含核心播放器，编译与运行阶段均不包含任何弹幕/评论扩展及第三方数据源 | 只需要本地 / NAS 纯粹观影体验的用户 |

| 安装包架构（ABI） | 文件名示例 | 适用设备 |
| --- | --- | --- |
| **`arm64-v8a`** | `UvU-Player-<版本>-full-arm64-v8a.apk`<br>`UvU-Player-<版本>-pure-arm64-v8a.apk` | 绝大多数 Android 手机、平板及 64 位 Android TV |
| **`armeabi-v7a`** | `UvU-Player-<版本>-full-armeabi-v7a.apk`<br>`UvU-Player-<版本>-pure-armeabi-v7a.apk` | 32 位 Android TV、电视盒子及老旧 ARMv7 设备 |

> GitHub Releases 版本使用独立包名 `io.github.beingnoability.uvuplayer.github`，可与 Google Play 纯净版（`io.github.beingnoability.uvuplayer`）同机共存，并通过 `.uvubak` 加密备份互通配置。

---

## 核心播放与媒体浏览

### 多来源直连与目录浏览
- **本地与外置存储**：支持系统文件选择器（SAF）添加本地目录；面向精简掉系统文件选择器的电视盒子，支持直接选取或输入本机与 USB 目录路径。
- **SMB2/3 局域网共享**：应用层直连边播边读不落盘，支持访客/匿名与 NTLM 凭据、局域网设备发现以及可选 SMB3 传输加密。
- **WebDAV**：兼容 OpenList、AList 与各类私有 NAS，支持 Basic/Digest 鉴权、按连接独立配置自签 HTTPS 证书与自定义请求头。
- **清爽的大目录体验**：支持列表/网格视图、目录收藏快捷入口、系统语言自然排序、递归目录搜索（可调深度）与自动进入季度子目录；面对数百上千条目的大目录，手机端右侧提供 `# A-Z` 索引条与可拖拽滚动轴，TV 端按遥控器**右键**呼出字母网格快速跳转。
- **继续观看**：自动保存播放进度与视频画面缩略图，支持一键续播、从头播放与记录搜索。

### 高规格画质与双核架构
全部视频均在应用内闭环播放，按容器与编码特性确定性路由双内核：
- **AndroidX Media3 主核**：承接绝大多数常规播放，通过 `MediaCodec → SurfaceView → HWC` 零拷贝直出 4K HDR10、HLG 与杜比视界（支持 DV Profile 8.1、硬件 DV Profile 5，以及通过 `libdovi` 将 DV Profile 7 实时转换为 8.1 或安全回退 HDR10），支持 HLS（`.m3u8`）与 DASH（`.mpd`）自适应流、HDMI 音频源码直通（自动/强制/关闭）、内置 FFmpeg 音频软解、音频偏移、软件音量增益、夜间响度平衡及 TV 刷新率匹配（仅无黑屏 / 强制匹配 / 关闭）。
- **内置 `libmpv` 兼容核**：自动接管非杜比视界设备上的 DV Profile 5（`libplacebo` 色彩重塑）、H.264 10-bit（Hi10P）、VC-1 / RealVideo、无硬件解码设备上的 AV1（`dav1d` 多线程软解）、RMVB / WMV / ASF / FLV 与有序章节/片段链接 MKV；播放中支持单次手动切换内核，遇到解码异常时自动回落。

### 独立多格式字幕引擎
- **全格式覆盖**：支持内嵌与外挂 ASS / SSA 特效字幕（含并行 MKV 内嵌字体提取与导入 `.ttf` / `.otf` / `.ttc` 自定义字体）、大体积蓝光 `.sup` PGS（按需流式二分读取不落盘）、DVD VobSub（`.idx` + `.sub`）、SRT / WebVTT 与 MP4 `tx3g`。
- **灵活控轨与观感调节**：独立于视频解码管线，播放中切换字幕无需重载视频；支持自动挂载同目录字幕（简中优先 / 繁中优先 / 严格同名）、文本双语副字幕、时间偏移、字号/颜色/位置/描边/粗体/背景底框/ASS 样式策略调节、音轨与内封字幕正则自动选轨，以及 HDR 场景下的字幕与弹幕统一亮度压暗。

### 手机与 10-Foot TV 交互
- **手机端**：支持单击显隐控制栏、三区双击快退/播停/快进（支持连点累加）、水平拖动带章节名预览、左右侧上下滑动调亮度与音量、可自定义长按倍速、双指缩放、防误触锁屏、画中画（PiP）、截取视频画面保存至相册、定时关闭（15/30/60 分钟或播完本集）、章节列表、选集队列与实时技术信息面板。
- **Android TV 端**：全界面适配遥控器方向键，设置页采用 10-Foot 双栏布局并按 5 大类组织（`界面与常规`、`播放与音频`、`字幕`、`扩展插件`、`存储与关于`），配合手机扫码助手免去遥控器输入长地址与密码的繁琐。

---

## 外部播放器调起与直链互操作

UvU-Player 提供独立的外部拉起播放入口（`ExternalPlayerActivity`），直接运行在调用方任务栈顶：
- **轻快无干扰**：无需冷启动首页，按返回键一步直回调用方；原生保活 `content://` 临时授权；全进程保持单一活跃播放引擎避免硬件解码器争抢；外部播放默认不写入「继续观看」记录。
- **多协议与分享拉起**：
  - `ACTION_VIEW`：支持 `content://`、`file://`、`http://`、`https://`（含视频 MIME、HLS `.m3u8`、DASH `.mpd` 及常见视频扩展名），以及 `smb://`、`webdav://`、`webdavs://`、`dav://`、`davs://` 局域网/网盘直链。
  - `ACTION_SEND`：支持从其他应用分享视频文件（`video/*`）或合规媒体播放链接（`text/plain`）。
- **常见调用方协议兼容**：适配文件管理器、媒体库客户端及第三方追番应用的标准 Intent 参数，包括标题（`title`）、起播位置（`position` / `from_start`）、自定义 HTTP 请求头（`headers` / `http_headers`）、多集播放列表（`video_list`）、外挂字幕（`subs` / `subs.name` / `subtitles_location`）、双核外挂音轨（`audios` / `audios.name`）、外挂 XML / JSON 弹幕（`danmaku` / `danmaku_url`）、作品外部元数据线索，以及退出时通过 `return_result` 回传播放位置、总时长与结束原因。
- **直链与凭据安全防线**：当外部 `smb://` 或 `webdav(s)://` / `dav(s)://` 直链命中本机已保存连接时，弹出防点击劫持的显式确认对话框（TV 端默认聚焦「取消」），经用户确认后才注入已保存凭据；未命中或自带凭据的直链仅在纯内存临时会话中使用，不落盘、不写入历史。

---

## 弹幕与评论扩展（完整版 `full`）

- **弹幕扩展**：
  - 采用 Atlas 纹理缓存引擎绘制弹幕，支持多源优先级回落——外部附带与同目录本地旁挂（XML / 标准 JSON）优先加载，随后按优先级尝试在线弹幕源（默认装配弹弹 play 源）。
  - 结合文件流式前缀指纹（不整文件下载）、目录结构与文件名线索自动匹配，支持同目录跨集复用、低置信度防误配保护、两步手动搜番/直填 ID、手动导入本地弹幕与「设为无弹幕」状态。
  - 提供不透明度、字号、滚动速度、显示区域（半屏 / 避字幕 / 全屏）、描边、粗体、同屏数量上限、重复刷屏合并、类型屏蔽、关键词屏蔽以及单集时间偏移（含源建议偏移同步）。
  - 弹弹 play 源支持内置网关开箱即用（官方发行版编译期注入，源码仓库零密钥），也可按需切换为自建 `cfdanban` 网关、官方直连（自备 AppId）或自定义 HTTPS 服务器。
- **评论扩展**：
  - 采用单活多源设计，默认装配 Bangumi 番组计划分集评论源，竖屏支持底部面板浏览、横屏与 TV 支持侧边抽屉展开。
  - 支持楼中楼回复展开/收起、BBCode 富文本、剧透内容折叠、排序切换（默认 / 最热 / 最新）以及评论配图按需加载、原图预览与保存（经防 SSRF 安全图片管道校验）。
  - 支持内置网关（故障自动回落官方）、Bangumi 官方直连、自建 `cfdanban` 网关与自定义镜像，提供一键刷新重试、手动搜索或按条目 ID 绑定、手动选集与「设为无评论」。
- **全局扩展网络代理**：可在设置中配置 `http://<host>:<port>` 或 `socks5://<host>:<port>` 代理，统一作用于弹幕与评论扩展请求，不影响本地 SMB / WebDAV 视频播放。

---

## 备份、跨端配置与隐私安全

- **口令加密备份（`.uvubak`）**：使用 PBKDF2-HMAC-SHA256（210,000 次迭代）与 AES-256-GCM 加密打包，完整导出或恢复应用设置、WebDAV / SMB 媒体源、收藏目录、播放历史与扩展配置，并可勾选是否包含媒体源密码与扩展令牌。手机端通过系统文件选择器一键导入导出。
- **TV 手机扫码助手**：在 Android TV 端开启后启动临时局域网配对服务（自动排除 VPN 等虚拟网卡，采用一次性访问令牌 + 6 位安全 PIN + 5 分钟超时自动关闭），手机浏览器扫码即可向电视推送 SMB / WebDAV 配置、上传或下载 `.uvubak` 加密备份、以及获取脱敏诊断包，全程无需遥控器输入密码。
- **隐私与安全**：
  - 无统计追踪、无广告，禁用系统云备份（`allowBackup="false"`）。
  - 本机保存的 WebDAV / SMB 密码及扩展凭据统一由 Android Keystore（AES-256-GCM）加密存储。
  - 支持关闭「记录观看历史」以隐藏「继续观看」并停止记录播放进度、缩略图与匹配历史。
  - 外部拉起内置自身 `FileProvider` 与应用私有/系统目录访问拦截、HTTP 请求头白名单清洗及跨域名防泄漏。
  - 诊断日志默认关闭；通过应用内导出诊断 `.zip` 时，所有设备信息、崩溃日志与日志片段均自动全链路脱敏。

---

## 技术架构与源码构建

<details>
<summary>展开查看 9 模块架构、SPI 扩展体系与源码构建入口</summary>

### 9 模块零耦合拓扑

| 模块目录 | 类型 | 职责 |
| --- | --- | --- |
| `player-core-spi/` | Android 库 | 领域无关的播放器扩展与媒体源契约（`PlayerExtension`、`MediaSourceProvider`、流式窗口读取、单飞摘要记忆化、`SessionSignalBus`） |
| `player-core-ui-kit/` | Android 库 | 手机与 10-Foot TV 共用 Material 3 组件与 D-Pad 焦点交互库 |
| `player-core/` | Android 库 | 纯净播放器内核：Media3 主核与 `libmpv` 兼容核、C11 JNI 桥（复用 `libmpv 1.1.0` 内 FFmpeg 9.0.2 / `libass 0.17.5` 与 MIT `libdovi`）、独立字幕引擎、本地/SMB/WebDAV/外部媒体源、SQLDelight 播放库、`.uvubak` 加密备份、TV 扫码助手及手机/TV 界面 |
| `ext-source-spi/` | 纯 JVM 库 | 零 Android 依赖、零具体平台耦合的弹幕/评论源 SPI、媒体身份解析与声明式设置 Schema |
| `ext-danmaku/` | Android 库 | 通用弹幕扩展宿主（`PlayerExtension`）：Atlas 渲染、内置本地旁挂源、多源优先级回落与能力自适应 UI |
| `ext-comment/` | Android 库 | 通用评论扩展宿主（`PlayerExtension`）：单活多源切换、防 SSRF 图片管道、评论面板与声明式设置 |
| `source-dandanplay/` | 纯 JVM 库 | 弹弹 play 弹幕源实现（`ServiceLoader` 装配） |
| `source-bangumi/` | 纯 JVM 库 | Bangumi 番组计划评论源实现（`ServiceLoader` 装配） |
| `androidApp/` | Android 应用 | 手机与 Android TV 应用壳工程（`full` / `pure` 双变体，`minSdk = 26`，`arm64-v8a` / `armeabi-v7a` 分包） |

### 扩展体系与构建入口
- `:player-core*` 与 `:ext-*` / `:source-*` 保持编译期零耦合；`:ext-danmaku` 与 `:ext-comment` 互不依赖且源码不引用具体第三方平台；`:androidApp` 在 `full` 变体中通过 `ServiceLoader` 动态装配扩展与数据源，第三方源可按 SPI 平级接入。
- 环境准备、原生制品校验、测试与契约门禁、Release 签名以及真机调试说明请查阅 [BUILD.md](BUILD.md)。

</details>

---

## 赞助与支持

UvU-Player 为开源免费项目。如果它对你的日常观影有所帮助，欢迎通过以下渠道支持项目持续维护与开发：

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

- 二进制发行版包含 GPL 组件（`mpv`、`FFmpeg`），整体遵循 GPLv3；完整第三方组件许可清单见应用内「设置 → 存储、备份与关于 → 关于 UvU-Player 与开源致谢」（TV 端为「设置 → 存储与关于 → 关于 UvU-Player 与开源致谢」）及 [THIRD-PARTY-LICENSES.txt](THIRD-PARTY-LICENSES.txt)。
- 感谢上游项目 [UnU-Player](https://github.com/weiyongzenqi/UnU-Player)（`weiyongzenqi`）以及以下开源项目与服务：[AndroidX Media3](https://github.com/androidx/media)、[libdovi / dovi_tool](https://github.com/quietvoid/dovi_tool)、[mpv](https://github.com/mpv-player/mpv)、[FFmpeg](https://ffmpeg.org/)、[libass](https://github.com/libass/libass)、[libplacebo](https://code.videolan.org/videolan/libplacebo)、[dav1d](https://code.videolan.org/videolan/dav1d)、[Mbed TLS](https://github.com/Mbed-TLS/mbedtls)、[libmpv-android](https://github.com/jarnedemeulemeester/libmpv-android)、[mpv-android](https://github.com/mpv-android/mpv-android)、[弹弹 play](https://www.dandanplay.com/)、[Bangumi](https://bgm.tv/)、[Kotlin](https://kotlinlang.org/)、[Jetpack Compose](https://developer.android.com/compose)、[OkHttp](https://square.github.io/okhttp/)、[Ktor](https://ktor.io/)、[SMBJ](https://github.com/hierynomus/smbj)、[RE2/J](https://github.com/google/re2j)、[SQLDelight](https://sqldelight.github.io/sqldelight/)、[Coil](https://coil-kt.github.io/coil/)。部分弹幕设计参考了 [NipaPlay-Reload](https://github.com/AimesSoft/NipaPlay-Reload)。
