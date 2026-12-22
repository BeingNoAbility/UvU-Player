# 构建与验证说明

本文档说明如何从源码构建并验证 UvU-Player（Android 手机 / Android TV 播放器与插件）。

---

## 环境要求

- **JDK 21**（Android Gradle 构建与纯 JVM 模块 `:ext-source-spi` / `:source-dandanplay` / `:source-bangumi` 单测必需）
- **Android SDK**（`compileSdk = 37`，含 `platforms;android-37.0` / NDK `29.0.14206865` / CMake `3.22.1` / Build Tools `37.0.0`，用于 `:player-core` C11 JNI 桥编译与消费 Maven Central `libmpv:1.1.0`）
- **Rust + `aarch64-linux-android` / `armv7-linux-androideabi`**（仅在需要重新交叉编译 `tools/libdovi/` 时需要）
- **Python 3 + `jsonschema`**（可选，用于本地执行 `./scripts/check-contracts.sh` 契约校验与 `scripts/adb-debug.py` 真机调试）

> 本地低内存环境可添加 `--no-daemon --max-workers=1` 降低 Gradle 内存占用。

---

## 1. Android `libmpv` 双 ABI 内核与原生制品校验

Android 端兼容内核与共享 FFmpeg `9.0.2` / `libass 0.17.5` 原生库直接从 **Maven Central** 解析不可变制品 `dev.jdtech.mpv:libmpv:1.1.0`（上游 [`jarnedemeulemeester/libmpv-android`](https://github.com/jarnedemeulemeester/libmpv-android) `v1.1.0`，含 `mpv 0.42.0`、`FFmpeg 9.0.2`、`libass 0.17.5`、`libplacebo 7.387.0`、`dav1d 1.5.4` 与 `Mbed TLS`，双 ABI 16 KB 对齐、无闲置 Vulkan/OpenSSL 包袱），无需在 Git 仓库提交大型二进制 AAR。

- 每次 `:player-core` 构建自动执行纯 JVM 任务 `verifyLibmpvArtifactSha256` 校验精确 SHA-256。
- CI 与本地发版前可执行 `./scripts/verify-libmpv-aar.sh`，一次性校验 `libmpv-1.1.0.aar` 的 SHA-256、全部 31 个 `ass_*` + `ass_fontconfig_add_provider`、29 个 FFmpeg `63/61/7` 符号、`pl_shader_dovi_reshape` / `pl_opengl_create`、`arm64-v8a` 全量 16 KB 对齐及无 `libvulkan.so` 依赖。
- 若未来上游升级隐藏 `libass` 符号或破坏 ABI，可随时启用兜底预案：基于官方 `mpv-android` / `libmpv-android` 构建精简版 CI AAR 并发布至 GitHub Releases。
- 如需重新交叉编译 MIT 许可的 `tools/libdovi/{arm64-v8a,armeabi-v7a}/libdovi.so`（Dolby Vision Profile 7 → 8.1 RPU 转换库），可执行 `./scripts/build-libdovi.sh`。

---

## 2. 构建 Android & Android TV 应用（`full` / `pure` 变体）

`:androidApp` 在 `distribution` 维度定义了两个 product flavor：
- **`full`**（默认）：通过 `META-INF/services/` 装配并动态加载 `:ext-danmaku`、`:ext-comment` 扩展宿主以及 `:source-dandanplay`、`:source-bangumi` 纯 JVM 数据源。
- **`pure`**：纯净播放器构建（`BuildConfig.PURE_PLAYER = true`），编译期与运行期均不包含任何 `:ext-*` 或 `:source-*` 模块及相关 UI/依赖。

### 单元测试与 Android Lint

```bash
./gradlew --no-daemon \
  :ext-source-spi:test \
  :source-dandanplay:test \
  :source-bangumi:test \
  :player-core-spi:testDebugUnitTest \
  :player-core-ui-kit:testDebugUnitTest \
  :player-core:testDebugUnitTest \
  :ext-danmaku:testDebugUnitTest \
  :ext-comment:testDebugUnitTest \
  :androidApp:testPureDebugUnitTest \
  :androidApp:testFullDebugUnitTest \
  :player-core-spi:lintDebug \
  :player-core-ui-kit:lintDebug \
  :player-core:lintDebug \
  :ext-danmaku:lintDebug \
  :ext-comment:lintDebug \
  :androidApp:lintDebug
```

### Debug APK

```bash
./gradlew --no-daemon :androidApp:assembleFullDebug :androidApp:assemblePureDebug
```

输出路径（按 ABI 分包以大幅减小单机安装包体积）：
- `androidApp/build/outputs/apk/full/debug/androidApp-full-arm64-v8a-debug.apk`
- `androidApp/build/outputs/apk/full/debug/androidApp-full-armeabi-v7a-debug.apk`
- `androidApp/build/outputs/apk/pure/debug/androidApp-pure-arm64-v8a-debug.apk`
- `androidApp/build/outputs/apk/pure/debug/androidApp-pure-armeabi-v7a-debug.apk`

### Release APK（R8 压缩与混淆）

Release 构建默认开启 `isMinifyEnabled = true` 与 `isShrinkResources = true`（通过 `player-core-spi/consumer-rules.pro`、`ext-danmaku/consumer-rules.pro`、`ext-comment/consumer-rules.pro` 与纯 JVM `ext-source-spi/src/main/resources/META-INF/proguard/ext-source-spi.pro` 自动保留全部 `ServiceLoader` 实现与 SPI 模型），需要在用户级 `~/.gradle/gradle.properties` 中提供正式签名属性：
- `uvu.storeFile`
- `uvu.storePassword`
- `uvu.keyAlias`
- `uvu.keyPassword`

```bash
./gradlew --no-daemon :androidApp:assembleFullRelease :androidApp:assemblePureRelease
```

若仅需在本地无正式密钥的情况下验证 R8 / Release 打包链路，可在**单次命令**显式传入调试签名开关（切勿写入 `gradle.properties`，亦不得对外分发该产物）：

```bash
./gradlew --no-daemon \
  :androidApp:assembleFullRelease \
  :androidApp:assemblePureRelease \
  -Puvu.allowDebugReleaseSigning=true
```

---

## 3. 插件契约与黄金回归夹具校验

```bash
# 校验 spec/schemas/*.json、spec/fixtures/*.json（零孤立夹具）与 Android 插件 SPI/设置投影
./scripts/check-contracts.sh
```

---

## 目录约定

| 路径 | 用途 | 入库 |
|---|---|---|
| `tools/libdovi/` | 交叉编译双 ABI MIT `libdovi.so`（16KB 对齐） | ✅ |
| `scripts/verify-libmpv-aar.sh` | Maven Central `libmpv:1.1.0` SHA-256 / 符号 / 16KB 门禁脚本 | ✅ |
| `scripts/check-contracts.sh` | Android 插件 SPI / 设置 Schema 与黄金回归夹具校验脚本 | ✅ |
| `scripts/adb-debug.py` | Android / Android TV 真机调试与量化体检 CLI（不入 APK） | ✅ |
| `tools/downloads/`、`tools/tmp/` | 本地临时下载与测试目录（用完清理） | ❌ |
| `spec/` | 插件 SPI / 设置 JSON Schema 与黄金回归测试夹具 | ✅ |
