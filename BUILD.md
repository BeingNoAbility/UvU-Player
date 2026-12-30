# 构建、验证与调试指南

本文档面向开发者与贡献者，说明 UvU-Player（Android 手机 / Android TV 播放器与扩展模块）的开发环境、9 模块依赖边界、原生制品校验、测试与契约门禁、Release 构建签名以及真机调试工具。

---

## 1. 环境要求

| 工具 / 组件 | 版本 / 规格 | 用途 |
| --- | --- | --- |
| **JDK** | **JDK 21**（推荐 Temurin 21） | Gradle（9.4.1 / AGP 9.1.0 / Kotlin 2.3.21）与全模块编译单测 |
| **Android SDK** | `compileSdk = 37`（`platforms;android-37.0`）<br>`targetSdk = 36` / `minSdk = 26` | 满足 `dev.jdtech.mpv:libmpv:1.1.0` AAR 元数据要求并构建应用 |
| **Android NDK** | **`29.0.14206865`**（NDK 29） | 编译 `:player-core` C11 JNI 桥（`libuvu_media3_bridge.so`） |
| **CMake** | **`3.22.1`** | 驱动 `player-core/src/main/cpp/CMakeLists.txt` 构建 |
| **Python 3 + `jsonschema`** | `python3-jsonschema` | 运行 `./scripts/check-contracts.sh` 校验 `spec/schemas/*.json` 与投影输出（`scripts/adb-debug.py`、`scripts/mutation_test.py`、`scripts/verify-artifacts.py` 仅依赖 Python 3 标准库） |
| **宿主 C 编译器** | `clang` 或 `gcc`（含 ASan/UBSan） | 运行 `./scripts/run-c11-host-tests.sh` 执行 C11 原生核心宿主内存安全单测 |
| **ELF / 校验工具** | `readelf`（或 NDK `llvm-readelf`）、`unzip`、`sha256sum` | 运行 `./scripts/verify-libmpv-aar.sh` 校验原生制品 |
| **Rust 工具链**（可选） | `aarch64-linux-android`、`armv7-linux-androideabi` | 仅在需要通过 `./scripts/build-libdovi.sh` 重新交叉编译 `libdovi.so` 时需要 |

Ubuntu / Debian 安装 `python3-jsonschema`、`clang` 与 SDK 组件示例：

```bash
sudo apt-get update && sudo apt-get install -y --no-install-recommends python3-jsonschema clang

"${ANDROID_HOME}/cmdline-tools/latest/bin/sdkmanager" \
  "platforms;android-37.0" \
  "ndk;29.0.14206865" \
  "cmake;3.22.1"
```

> - 本地 Android SDK 路径通过根目录 `local.properties`（`sdk.dir=...`，已加入 `.gitignore`）或 `ANDROID_HOME` 环境变量提供。
> - 低内存机器可在 `./gradlew` 命令中追加 `--no-daemon --max-workers=1` 降低构建峰值内存。

---

## 2. 9 模块依赖拓扑与零耦合边界

仓库在 `settings.gradle.kts` 中包含 9 个 Gradle 模块，按「核心内核 / 扩展宿主 / 纯 JVM 数据源 / 应用壳」严格分层：

| 模块 | 插件类型 | 允许依赖的仓内模块 | 核心职责 |
| --- | --- | --- | --- |
| `:player-core-spi` | Android 库 | 无 | 领域无关的 `PlayerExtension` / `MediaSourceProvider` 契约、流式字节源与 `SessionSignalBus`（仅暴露 `ktor-core` 抽象，不含 Media3 / libmpv / NDK / SMBJ / SQLDelight） |
| `:player-core-ui-kit` | Android 库 | `:player-core-spi` | 手机与 10-Foot TV 共用 Material 3 UI 与 D-Pad 焦点组件 |
| `:player-core` | Android 库 | `:player-core-spi`、`:player-core-ui-kit` | Media3 主核 + `libmpv` 兼容核、C11 JNI 桥、独立字幕引擎、本地/SMB/WebDAV/外部源、SQLDelight `UvuPureDatabase`、`.uvubak` 备份、TV 扫码助手与手机/TV 界面 |
| `:ext-source-spi` | 纯 JVM 库 | 无 | 纯 JVM 弹幕/评论源 SPI、媒体身份与集数解析、声明式设置 Schema 及 `META-INF/proguard/ext-source-spi.pro` |
| `:ext-danmaku` | Android 库 | `:ext-source-spi`、`:player-core-spi`、`:player-core-ui-kit` | 通用弹幕扩展宿主（Atlas 渲染、内置本地旁挂源、多源优先级回落与能力自适应 UI） |
| `:ext-comment` | Android 库 | `:ext-source-spi`、`:player-core-spi`、`:player-core-ui-kit` | 通用评论扩展宿主（单活多源切换、防 SSRF 图片管道、评论面板与声明式设置） |
| `:source-dandanplay` | 纯 JVM 库 | `:ext-source-spi` | 弹弹 play 弹幕源实现，通过 `META-INF/services/` 注册 `DanmakuSourceFactory` |
| `:source-bangumi` | 纯 JVM 库 | `:ext-source-spi` | Bangumi 番组计划评论源实现，通过 `META-INF/services/` 注册 `CommentSourceFactory` |
| `:androidApp` | Android 应用 | `:player-core`；仅 `fullImplementation` 接入 `:ext-danmaku`、`:ext-comment`、`:source-dandanplay`、`:source-bangumi` | 手机/TV 壳工程，托管 `MainActivity`、`PlayerActivity`、`ExternalPlayerActivity` 与 `full`/`pure`/`play` 三变体装配 |

由 `./scripts/check-contracts.sh` 强制守卫的架构红线：
1. `:player-core-spi`、`:player-core-ui-kit`、`:player-core` 对 `:ext-*` 与 `:source-*` 零依赖。
2. `:ext-source-spi` 保持纯 JVM 且零 Android / Compose / `ktor-okhttp` / 具体平台引用。
3. `:ext-danmaku` 与 `:ext-comment` 互不依赖、不依赖 `:source-*`，且 `src/main` 中不含任何具体弹幕或评论平台符号。
4. `:source-dandanplay` 与 `:source-bangumi` 保持纯 JVM，不引入 Android 插件或生产态 `ktor-okhttp` 依赖。
5. `:player-core-spi` 中所有接口级 `@Composable` 方法不声明默认参数值，避免 R8 跨模块虚方法签名分派失配。

---

## 3. 原生制品与 JNI 桥（`libmpv 1.1.0` 与 `libdovi`）

### `libmpv 1.1.0`（Maven Central 不可变制品）
- `:player-core` 直接从 Maven Central 解析 `dev.jdtech.mpv:libmpv:1.1.0`（上游 [`jarnedemeulemeester/libmpv-android`](https://github.com/jarnedemeulemeester/libmpv-android) `v1.1.0`），内含 `mpv 0.42.0`、`FFmpeg 9.0.2`、`libass 0.17.5`、`libplacebo 7.387.0`、`dav1d 1.5.4` 与 `Mbed TLS`，双 ABI 均为 16 KB 页对齐且不携带 `libvulkan.so` 依赖。
- `:player-core` 通过 CMake（`player-core/src/main/cpp/CMakeLists.txt`，C11，启用 `-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON` 与 `-Wl,-z,max-page-size=16384`）编译轻量级 JNI 桥 `libuvu_media3_bridge.so`，动态复用 `libmpv` 内的 FFmpeg 音频解码与 `libass` 字幕渲染，并桥接 `libdovi`。
- 每次执行 `:player-core` 构建或 `check` 时，Gradle 自动运行 `:player-core:verifyLibmpvArtifactSha256` 核对 `libmpv-1.1.0.aar` 的精确 SHA-256。

### `libdovi`（MIT 许可双 ABI 原生库）
- Dolby Vision Profile 7 → 8.1 RPU 转换库（基于 `quietvoid/dovi_tool` `2.3.4`）以双 ABI 形式追踪在 `tools/libdovi/{arm64-v8a,armeabi-v7a}/libdovi.so`（16 KB 页对齐），由 `:player-core` 的 `jniLibs` 直接打包。
- 如需重新交叉编译，可执行：

```bash
./scripts/build-libdovi.sh
```

### 原生制品门禁脚本

```bash
# 自动定位 Gradle 解析缓存中的 libmpv-1.1.0.aar 并执行全量校验
./scripts/verify-libmpv-aar.sh

# 也可手动指定本地 AAR 路径
./scripts/verify-libmpv-aar.sh --aar /path/to/libmpv-1.1.0.aar
```

该脚本验证以下 5 项：
1. `libmpv-1.1.0.aar` 的精确 SHA-256 校验和。
2. 双 ABI `libmpv.so` 导出的全部 31 个 `ass_*` 符号、`ass_fontconfig_add_provider`、`pl_shader_dovi_reshape` 与 `pl_opengl_create`，以及 `DT_NEEDED` 不包含 `libvulkan.so`。
3. 双 ABI `libavcodec.so` / `libavutil.so` / `libswresample.so` 导出的 29 个音频桥接符号及 `LIBAVCODEC_63` / `LIBAVUTIL_61` / `LIBSWRESAMPLE_7` 版本标签。
4. 全部 `arm64-v8a` `.so` 文件（含 `libmpv` AAR 与 `tools/libdovi/arm64-v8a/libdovi.so`）的 `PT_LOAD` 16 KB（`0x4000`）页对齐。
5. `tools/libdovi/armeabi-v7a/libdovi.so` 存在性。

---

## 4. 严格门禁、测试、Lint、SQLDelight 与契约校验

### 一键三级门禁（与 CI `reusable-verify-gates.yml` 完全一致）

```bash
# Gate 1（<15s）：tools/arch-guard（UG-01..UG-20 架构与代码严苛度规则）+ C11 ASan/UBSan + Schema 契约
./scripts/verify-gates.sh --gate fast

# Gate 2：全 9 模块零警告单测 + 6 模块零警告 Lint + SQLDelight 迁移 + androidTest 编译 + 实时投影契约 + libmpv AAR
./scripts/verify-gates.sh --gate full

# Gate 3：74 变异体沙箱 100%-Kill 变异测试
./scripts/verify-gates.sh --gate mutation

# 串联执行全部三级门禁
./scripts/verify-gates.sh --gate all
```

### 全量单元测试、Android Lint 与数据库迁移校验

以下命令与 `./scripts/verify-gates.sh --gate full` 及 `.github/workflows/reusable-verify-gates.yml` 保持一致（`MissingTranslation` 与 `StringFormatInvalid` 均作为 Lint 错误触发失败）：

```bash
./gradlew --no-daemon \
  :player-core-spi:testDebugUnitTest \
  :player-core-ui-kit:testDebugUnitTest \
  :ext-source-spi:test \
  :ext-danmaku:testDebugUnitTest \
  :ext-comment:testDebugUnitTest \
  :source-dandanplay:test \
  :source-bangumi:test \
  :player-core:testDebugUnitTest \
  :androidApp:testPureDebugUnitTest \
  :androidApp:testPlayDebugUnitTest \
  :androidApp:testFullDebugUnitTest \
  :player-core-spi:lintDebug \
  :player-core-ui-kit:lintDebug \
  :ext-danmaku:lintDebug \
  :ext-comment:lintDebug \
  :player-core:lintDebug \
  :androidApp:lintDebug \
  :player-core:verifySqlDelightMigration \
  :player-core:assembleDebugAndroidTest \
  :androidApp:assembleFullDebugAndroidTest
```

> `:androidApp:lintDebug` 会同时执行 `lintFullDebug`、`lintPureDebug` 与 `lintPlayDebug`。

### 架构边界、Schema 与黄金夹具契约校验

```bash
# 完整执行（含模块边界检查、Schema/夹具校验、Kotlin 投影单测与实时 JSON Schema 验证）
./scripts/check-contracts.sh

# 若刚运行过上方全量 Gradle 单测，可跳过重复 Gradle 阶段直接校验实时投影产物
./scripts/check-contracts.sh --skip-gradle
```

该脚本覆盖 4 个阶段：
1. 9 模块编译期零耦合边界与 `:player-core-spi` `@Composable` 接口无默认参数门禁。
2. `spec/schemas/*.json`（Draft 2020-12 合法性）与 `spec/fixtures/*.json`（全部 10 份黄金回归夹具零孤立校验）。
3. 触发 `:player-core-spi`、`:ext-source-spi`、`:ext-danmaku`、`:ext-comment`、`:source-dandanplay`、`:source-bangumi` 回归与投影测试。
4. 使用 `spec/schemas/{plugin-spi,ext-danmaku,ext-comment}.schema.json` 校验各自模块的实时 canonical 投影输出。

---

## 5. 构建 `full` / `pure` / `play` 变体与 Release 签名

`:androidApp` 在 `distribution` 维度定义三个 flavor，并按渠道与构建类型隔离 `applicationId`（默认 APK 分包模式按 `arm64-v8a`、`armeabi-v7a` 双 ABI 输出，`versionCode` 自动按 ABI 偏移：`armeabi-v7a` 为 `base * 10 + 1`，`arm64-v8a` 为 `base * 10 + 2`）：
- **`play`**（Google Play 纯净版）：`io.github.beingnoability.uvuplayer`（`BuildConfig.PURE_PLAYER = true`，通过 `androidApp/src/play/AndroidManifest.xml` 移除 `READ_MEDIA_VIDEO` / `READ_MEDIA_IMAGES`）；配合 `-Puvu.playBundle=true` 关闭 `splits.abi` 并输出含原生崩溃符号表的双 ARM `.aab`（详见 `play-store/PLAY_CONSOLE_CHECKLIST.md`）。
- **`full`**（默认，GitHub 完整版）：`io.github.beingnoability.uvuplayer.github`，通过 `ServiceLoader` 动态装配 `:ext-danmaku`、`:ext-comment`、`:source-dandanplay` 与 `:source-bangumi`。
- **`pure`**（GitHub 纯净版）：`io.github.beingnoability.uvuplayer.github`（`BuildConfig.PURE_PLAYER = true`、`versionNameSuffix = "-pure"`），编译期与运行期均不包含任何扩展或数据源模块，与 `full` 同包名可互覆盖。
- **`debug` 构建隔离**：全部 `debug` 构建自动附加 `applicationIdSuffix = ".debug"`、`versionNameSuffix = "-debug"` 并将启动器名称覆写为 `UvU Debug`（`androidApp/src/debug/res/values/strings.xml`），实机调试时与正式版物理共存、不污染正式版数据：
  - `fullDebug` / `pureDebug`：`io.github.beingnoability.uvuplayer.github.debug`
  - `playDebug`：`io.github.beingnoability.uvuplayer.debug`

### Debug APK

```bash
./gradlew --no-daemon :androidApp:assembleFullDebug :androidApp:assemblePureDebug
```

输出路径：
- `androidApp/build/outputs/apk/full/debug/androidApp-full-arm64-v8a-debug.apk`
- `androidApp/build/outputs/apk/full/debug/androidApp-full-armeabi-v7a-debug.apk`
- `androidApp/build/outputs/apk/pure/debug/androidApp-pure-arm64-v8a-debug.apk`
- `androidApp/build/outputs/apk/pure/debug/androidApp-pure-armeabi-v7a-debug.apk`

### Release APK（R8 压缩混淆与签名校验）

Release 构建默认开启 `isMinifyEnabled = true` 与 `isShrinkResources = true`。R8 保留规则分散在各模块消费者配置中自动合并生效：
- `player-core-spi/consumer-rules.pro`（`PlayerExtension` / `MediaSourceProvider` SPI v1 与 DTO）
- `player-core/consumer-rules.pro`（`libmpv` JNI、`UvuFfmpegAudioBridge`、`UvuLibAssBridge`、`UvuDoviBridge`、Media3 HLS/DASH 反射工厂、`kotlinx.serialization`、Navigation 路由）
- `ext-source-spi/src/main/resources/META-INF/proguard/ext-source-spi.pro`（纯 JVM `ServiceLoader` 工厂与模型）
- `ext-danmaku/consumer-rules.pro` 与 `ext-comment/consumer-rules.pro`（扩展入口与数据源工厂）
- `androidApp/proguard-rules.pro`（宿主注解与泛型签名属性）

所有 `pre*ReleaseBuild` 任务均挂载前置校验 `verifyReleaseSigning`，未配置正式签名且未显式开启本地调试签名时会在 R8 前立即报错中止。

#### 正式发布签名

在用户级 `~/.gradle/gradle.properties` 中配置以下四项属性（切勿提交至版本库），或在单次构建命令中以 `-P` 传入：
- `uvu.storeFile`：keystore 文件绝对路径
- `uvu.storePassword`：keystore 密码
- `uvu.keyAlias`：签名密钥别名
- `uvu.keyPassword`：密钥密码

```bash
./gradlew --no-daemon :androidApp:assembleFullRelease :androidApp:assemblePureRelease
```

#### 本地 R8 烟测（无正式 keystore）

仅需在本地验证 R8 混淆与 Release 打包链路时，可在**单次命令**中显式传入调试签名开关（切勿写入 `gradle.properties`，亦不得对外分发该产物）：

```bash
./gradlew --no-daemon \
  :androidApp:assembleFullRelease \
  :androidApp:assemblePureRelease \
  -Puvu.allowDebugReleaseSigning=true
```

Release APK 与 R8 映射输出路径：
- `androidApp/build/outputs/apk/full/release/androidApp-full-arm64-v8a-release.apk`
- `androidApp/build/outputs/apk/full/release/androidApp-full-armeabi-v7a-release.apk`
- `androidApp/build/outputs/apk/pure/release/androidApp-pure-arm64-v8a-release.apk`
- `androidApp/build/outputs/apk/pure/release/androidApp-pure-armeabi-v7a-release.apk`
- `androidApp/build/outputs/mapping/{fullRelease,pureRelease}/mapping.txt`
- `androidApp/build/outputs/mapping/{fullRelease,pureRelease}/seeds.txt`

> GitHub Actions 发版工作流（`.github/workflows/release.yml`）通过仓库 Secrets `ANDROID_KEYSTORE_BASE64`、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD` 签署正式版 APK 并生成 `SHA256SUMS.txt`。

#### Google Play 正式 `.aab`（`play` flavor）

因 AGP 中 `splits.abi` 与 `bundle` 互斥，构建 Google Play `.aab` 时需传入 `-Puvu.playBundle=true`（自动保留原始 `versionCode`、限定双 ARM ABI、关闭语言分包以保留应用内中英切换，并嵌入 `SYMBOL_TABLE` 原生崩溃符号表）：

```bash
./gradlew --no-daemon :androidApp:bundlePlayRelease \
  -Puvu.playBundle=true \
  -Puvu.storeFile=/path/to/uvu-play-upload.jks \
  -Puvu.storePassword='...' \
  -Puvu.keyAlias='uvu-play-upload' \
  -Puvu.keyPassword='...'
```

输出路径：`androidApp/build/outputs/bundle/playRelease/androidApp-play-release.aab`。对应的 CI 自动构建工作流为 `.github/workflows/play-release.yml`（使用 `PLAY_UPLOAD_KEYSTORE_*` Secrets）。

---

## 6. 真机调试脚本与 `UvUDiag` 诊断开关

### `UvUDiag` 结构化播放诊断开关

`PlaybackDiagLog` 受 `Log.isLoggable("UvUDiag", Log.DEBUG)` 严格门控：
- **默认静默**：普通 Release 包默认返回 `false`，零日志、零心跳、零性能开销。
- **免重编实时开关**：在任意已连接设备（包括 R8 Release 包）上通过 `adb` 动态启停；开启后以 `INFO` 级别输出，绕过部分 Android TV 厂商 `logd` 过滤三方 `DEBUG` 日志的策略。
- **严格脱敏**：仅输出纯技术枚举与数值指标，不包含任何 URL、IP、主机名、账号密码、文件路径或媒体标题。

```bash
# 开启诊断并实时查看
adb shell setprop log.tag.UvUDiag DEBUG
adb logcat -s UvUDiag

# 关闭诊断
adb shell setprop log.tag.UvUDiag WARN
```

`UvUDiag` 输出 5 类单行结构化事件：
- `ROUTE`：双核路由结果（`engine`、`profile`、`container`、`hdr`、`reason`）
- `DECODER`：音视频解码器信息（`video` 硬/软解、`audio` 直通或软解、分辨率/帧率、`hdr`）
- `SUB`：字幕引擎状态（`engine`、`surface`、`fonts`、`hdr_dim`）
- `FALLBACK`：异常回落轨迹（`from`、`to`、`stage`、`profile`）
- `HEALTH`：播放健康采样（`engine`、`pos_ms`、`dropped`、`buf_ms`）

### `scripts/adb-debug.py` 真机调试 CLI

`scripts/adb-debug.py` 是基于 Python 3 标准库的 Android / Android TV 真机调试与量化体检 CLI（不打入 APK）。

使用规范与保护机制：
- 脚本中不包含任何硬编码设备地址或凭据；可直接向 `<dev>` 位置参数传入 `adb devices` 中的设备序列号，或在本地 shell 设置 `UVU_ADB_PHONE` / `UVU_ADB_TV` 环境变量后使用 `phone` / `tv` 别名。
- 默认目标包名为 `debug`（`io.github.beingnoability.uvuplayer.github.debug`），可通过 `--pkg <alias|packageId>` 或 `UVU_PKG` 环境变量切换（支持 `debug` / `play-debug` / `github` / `play` 别名）；`install` 命令亦会根据 APK 文件名自动推断目标包名并按完整类名拉起 `MainActivity`。
- 仅执行覆盖安装（`adb install -r`），禁止 `pm clear` 与 `KEYCODE_SLEEP`，保护真机既有媒体源配置并防止设备意外休眠。
- 性能采集与画面录制严格分离：Pass 1 使用 `probe-perf` 做无干扰纯量化体检，Pass 2 再使用 `shot` / `record` 做视觉取证。

常用子命令：

```bash
# 可选：在本地终端声明设备别名（不要写入仓库文件）
export UVU_ADB_PHONE="<phone-adb-serial>"
export UVU_ADB_TV="<tv-adb-serial>"

# 1. 覆盖安装 Debug APK（与正式版共存）并开启 UvUDiag、拉起首页
python3 scripts/adb-debug.py install phone \
  androidApp/build/outputs/apk/full/debug/androidApp-full-arm64-v8a-debug.apk \
  --diag --launch

# 也可显式指定目标包名别名（debug | play-debug | github | play）
python3 scripts/adb-debug.py --pkg github inspect phone --limit 40

# 2. 独立开关 UvUDiag
python3 scripts/adb-debug.py diag tv on
python3 scripts/adb-debug.py diag tv off

# 3. 检查前台 Activity、UI 节点、当前焦点及近期 UvUDiag
python3 scripts/adb-debug.py inspect tv --limit 40

# 4. 等待特定日志或 UI 文案
python3 scripts/adb-debug.py wait-log phone --match "DECODER engine=" --timeout 15
python3 scripts/adb-debug.py wait-ui tv --text "继续观看" --timeout 10

# 5. 手机点按文案 / TV 遥控器方向键序列（支持 up/down/left/right/center/ok/enter/back/home/menu/playpause）
python3 scripts/adb-debug.py tap-text phone "设置"
python3 scripts/adb-debug.py dpad tv down,right,center --delay 0.35 --inspect

# 6. Pass 1 纯量化体检（meminfo PSS/RSS/Native/Graphics、CPU、SurfaceFlinger 帧间隔、gfxinfo、UvUDiag）
python3 scripts/adb-debug.py probe-perf tv --sec 20

# 7. Pass 2 视觉取证（截图与短录屏）
python3 scripts/adb-debug.py shot phone --out tools/tmp/phone.png
python3 scripts/adb-debug.py record tv --sec 8 --out tools/tmp/tv.mp4

# 8. 断言默认 Release 模式下 mpv logcat 零原始日志/路径/令牌泄漏
python3 scripts/adb-debug.py verify-cr017 tv
```

---

## 7. 关键目录约定

| 路径 | 用途 | 版本库追踪 |
| --- | --- | --- |
| `spec/schemas/` | 插件 SPI 与扩展设置 JSON Schema（Draft 2020-12） | 追踪 |
| `spec/fixtures/` | 弹幕/评论/身份解析与匹配黄金回归测试夹具 | 追踪 |
| `tools/libdovi/` | 交叉编译的双 ABI MIT `libdovi.so`（16 KB 页对齐） | 追踪 |
| `tools/arch-guard/` | 全仓静态架构与严苛度校验器（`UG-01..UG-20` 20 条规则与自测） | 追踪 |
| `scripts/verify-gates.sh` | 一键三级门禁脚本（`fast` / `full` / `mutation` / `all`） | 追踪 |
| `scripts/run-c11-host-tests.sh` | C11 原生核心 ASan/LSan/UBSan 宿主测试构建与运行脚本 | 追踪 |
| `scripts/mutation_test.py` | 74 变异体沙箱 100%-Kill 变异测试脚本 | 追踪 |
| `scripts/verify-artifacts.py` | R8 Release APK 与 Play AAB 签名/manifest/产物完整性验证脚本 | 追踪 |
| `scripts/check-contracts.sh` | 9 模块零耦合边界、Schema、黄金夹具与实时投影门禁脚本 | 追踪 |
| `scripts/verify-libmpv-aar.sh` | Maven Central `libmpv:1.1.0` SHA-256、符号与 16 KB 对齐门禁脚本 | 追踪 |
| `scripts/build-libdovi.sh` | 从上游 `quietvoid/dovi_tool` 交叉编译双 ABI `libdovi.so` 的脚本 | 追踪 |
| `scripts/adb-debug.py` | Android 手机 / Android TV 真机调试与量化体检 CLI | 追踪 |
| `tools/tmp/`、`tools/downloads/` | 本地临时截图、录屏与下载缓存目录（用后清理） | 忽略 |
