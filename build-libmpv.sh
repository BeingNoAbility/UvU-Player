#!/bin/bash
# =============================================================
# 重编双 ABI libmpv-android AAR (arm64-v8a + armeabi-v7a, Vulkan HDR + OpenSSL + AAudio + CR-017)
#
# 功能: 自动准备 libmpv-android 源码 → 打 Vulkan / 双 ABI / OpenSSL / CR-017 补丁
#       → 编译 armeabi-v7a 与 arm64-v8a 双架构 → 校验双 ABI 产物 → 写入本地 Maven
#
# 使用:
#   ./build-libmpv.sh              # 自动: 已有 ../libmpv-android 就用, 否则克隆 custom-r10
#   ./build-libmpv.sh --latest     # 克隆默认仓库 main 最新 commit 再编译
#   ./build-libmpv.sh --clone      # 强制重新克隆 custom-r10(删旧的)
#   ./build-libmpv.sh --upstream   # 使用上游 jarnedemeulemeester/libmpv-android v1.0.0
#   ./build-libmpv.sh --existing   # 只用已有 ../libmpv-android, 不克隆
#   ./build-libmpv.sh --clean      # 清理编译缓存后重编(不重新克隆)
#   ./build-libmpv.sh --help       # 帮助
#
# 前提: tools/jdk21 + tools/android-sdk (含 NDK 29.0.14206865, CMake 4.1.2, build-tools 37.0.0)
# =============================================================

set -euo pipefail

# ─── 常量 ──────────────────────────────────────────────────
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
LIBMPV_REPO="https://github.com/weiyongzenqi/libmpv-android.git"
LIBMPV_TAG="custom-r10"
LIBMPV_LOCAL="$SCRIPT_DIR/../libmpv-android"
TARGET_DIR="$SCRIPT_DIR/tools/libmpv/maven/dev/jdtech/mpv/libmpv/1.0.0"
TARGET_AAR="$TARGET_DIR/libmpv-1.0.0.aar"
TARGET_POM="$TARGET_DIR/libmpv-1.0.0.pom"
AAR_SRC="$LIBMPV_LOCAL/libmpv/build/outputs/aar/libmpv-release.aar"
BS="$LIBMPV_LOCAL/buildscripts"
BUILD_LOG="$BS/build-$(date +%Y%m%d-%H%M%S).log"
SECURITY_PATCH="$SCRIPT_DIR/tools/libmpv/patches/cr-017-disable-raw-logcat.patch"
TARGET_ABIS=("arm64-v8a" "armeabi-v7a")

# ─── 输出 ──────────────────────────────────────────────────
RED='\033[0;31m'; GREEN='\033[0;32m'; YELLOW='\033[1;33m'; CYAN='\033[0;36m'; NC='\033[0m'
info()  { echo -e "${CYAN}[INFO]${NC}  $*"; }
ok()    { echo -e "${GREEN}[OK]${NC}    $*"; }
warn()  { echo -e "${YELLOW}[WARN]${NC}  $*"; }
err()   { echo -e "${RED}[ERR]${NC}   $*"; }
die()   { err "$*"; exit 1; }
step()  { echo ""; echo -e "${GREEN}── $* ──${NC}"; }

# ─── 参数 ──────────────────────────────────────────────────
MODE="auto"; CLEAN=false; USE_LATEST=false
for arg in "$@"; do
    case "$arg" in
        --clone)    MODE="clone" ;;
        --latest)   USE_LATEST=true; MODE="clone" ;;
        --upstream) LIBMPV_REPO="https://github.com/jarnedemeulemeester/libmpv-android.git"; LIBMPV_TAG="v1.0.0" ;;
        --existing) MODE="existing" ;;
        --clean)    CLEAN=true ;;
        --help|-h)  head -22 "$0" | tail -20; exit 0 ;;
        *) die "未知参数: $arg (--help 查看用法)" ;;
    esac
done

# ═══════════════════════════════════════════════════════════
# Phase 1: 环境检测
# ═══════════════════════════════════════════════════════════
step "Phase 1: 环境检测"

export PATH="$HOME/.local/bin:$PATH"
export ACLOCAL_PATH="/usr/share/aclocal${ACLOCAL_PATH:+:$ACLOCAL_PATH}"

# JDK
if [[ -x "$SCRIPT_DIR/tools/jdk21/bin/java" ]]; then
    export JAVA_HOME="$SCRIPT_DIR/tools/jdk21"
    export PATH="$JAVA_HOME/bin:$PATH"
    ok "JDK 21: $(java -version 2>&1 | head -1)"
elif [[ -n "${JAVA_HOME:-}" ]] && [[ -x "$JAVA_HOME/bin/java" ]]; then
    export PATH="$JAVA_HOME/bin:$PATH"
    ok "JDK: $(java -version 2>&1 | head -1)"
else
    die "未找到 tools/jdk21/bin/java 或有效的 JAVA_HOME"
fi

# Android SDK
if [[ -d "$SCRIPT_DIR/tools/android-sdk/platforms" ]]; then
    export ANDROID_HOME="$SCRIPT_DIR/tools/android-sdk"
elif [[ -n "${ANDROID_HOME:-}" ]] && [[ -d "$ANDROID_HOME/platforms" ]]; then
    true
else
    die "未找到 tools/android-sdk/platforms 或 ANDROID_HOME"
fi
export PATH="$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/cmake/4.1.2/bin:$PATH"
ok "Android SDK: $ANDROID_HOME"

# NDK r29
NDK_DIR=$(find "$ANDROID_HOME/ndk" -maxdepth 1 -type d -name "29.0*" 2>/dev/null | sort -V | tail -1 || true)
if [[ -n "$NDK_DIR" ]]; then
    ok "NDK: $NDK_DIR"
else
    info "NDK 29 未安装, 将尝试由 download-sdk.sh 下载"
fi

# 系统工具
for cmd in git wget ninja gperf autoconf automake libtoolize nasm pkg-config unzip python3; do
    command -v "$cmd" &>/dev/null || die "缺少 $cmd, 请先安装所需构建工具"
done

# meson (需要 >= 1.6.1)
command -v meson &>/dev/null || die "缺少 meson (>= 1.6.1)"
MESON_VER=$(meson --version)
MESON_NUM=$(echo "$MESON_VER" | awk -F. '{print $1*10000+$2*100+$3}')
[[ "$MESON_NUM" -ge 10601 ]] || die "meson $MESON_VER 太旧(需 >= 1.6.1)"
ok "meson: $MESON_VER, ninja: $(ninja --version), gperf: $(gperf --version | head -n1)"

# ═══════════════════════════════════════════════════════════
# Phase 2: 获取源码
# ═══════════════════════════════════════════════════════════
step "Phase 2: 获取 libmpv-android 源码"

if $USE_LATEST; then
    info "克隆 $LIBMPV_REPO main 分支最新 commit..."
    rm -rf "$LIBMPV_LOCAL"
    git clone "$LIBMPV_REPO" "$LIBMPV_LOCAL"
    ok "克隆完成: $(cd "$LIBMPV_LOCAL" && git log --oneline -1)"
else
    case "$MODE" in
        clone)
            info "克隆 $LIBMPV_REPO ($LIBMPV_TAG)..."
            rm -rf "$LIBMPV_LOCAL"
            git clone "$LIBMPV_REPO" "$LIBMPV_LOCAL" --branch "$LIBMPV_TAG" --depth 1
            ok "克隆完成: $LIBMPV_TAG"
            ;;
        existing)
            [[ -d "$BS" ]] || die "$LIBMPV_LOCAL 不存在或不完整"
            ok "使用已有: $LIBMPV_LOCAL"
            ;;
        auto)
            if [[ -d "$BS/scripts" ]]; then
                ok "检测到已有: $LIBMPV_LOCAL"
            else
                info "未检测到源码, 自动克隆 $LIBMPV_TAG..."
                git clone "$LIBMPV_REPO" "$LIBMPV_LOCAL" --branch "$LIBMPV_TAG" --depth 1
                ok "克隆完成"
            fi
            ;;
    esac
fi

# ═══════════════════════════════════════════════════════════
# Phase 3: 应用 Vulkan + 双 ABI 补丁
# ═══════════════════════════════════════════════════════════
step "Phase 3: 应用 Vulkan 与双 ABI 补丁"

# 补丁 1: libplacebo vulkan=enabled
if grep -q '\-Dvulkan=disabled' "$BS/scripts/libplacebo.sh"; then
    sed -i 's/-Dvulkan=disabled/-Dvulkan=enabled/' "$BS/scripts/libplacebo.sh"
    ok "[1/4] libplacebo.sh: vulkan=disabled → enabled"
elif grep -q '\-Dvulkan=enabled' "$BS/scripts/libplacebo.sh"; then
    ok "[1/4] libplacebo.sh: vulkan=enabled (已应用)"
else
    warn "[1/4] libplacebo.sh: 未找到 vulkan 配置行"
fi

# 补丁 2: mpv.sh 保持 vulkan=auto & aaudio=auto (不强行改写多行参数避免断行异常)
if grep -q '\-Dvulkan=disabled' "$BS/scripts/mpv.sh"; then
    sed -i 's/-Dvulkan=disabled/-Dvulkan=enabled/' "$BS/scripts/mpv.sh"
    ok "[2/4] mpv.sh: vulkan=disabled → enabled"
else
    ok "[2/4] mpv.sh: 使用 meson auto 检测 vulkan + aaudio"
fi

# 补丁 3: depinfo shaderc
if grep -q '^dep_libplacebo=(shaderc)' "$BS/include/depinfo.sh"; then
    ok "[3/4] depinfo.sh: dep_libplacebo=(shaderc) (已应用)"
else
    sed -i 's/^dep_libplacebo=()/dep_libplacebo=(shaderc)/' "$BS/include/depinfo.sh"
    ok "[3/4] depinfo.sh: dep_libplacebo=(shaderc)"
fi

# 确保 shaderc.sh 提前建好 prefix include/lib 目录
if ! grep -q 'mkdir -p "\$prefix_dir/include"' "$BS/scripts/shaderc.sh"; then
    sed -i '/cp -r include\/\* "\$prefix_dir\/include"/i mkdir -p "$prefix_dir/include" "$prefix_dir/lib"' "$BS/scripts/shaderc.sh"
    ok "shaderc.sh: 增加 prefix include/lib 目录创建保障"
fi

# 补丁 4: libmpv/build.gradle.kts 双 ABI (arm64-v8a + armeabi-v7a)
python3 - "$LIBMPV_LOCAL/libmpv/build.gradle.kts" <<'PY'
import re, sys
from pathlib import Path

p = Path(sys.argv[1])
text = p.read_text(encoding='utf-8')
target_block = '        ndk {\n            abiFilters += listOf("arm64-v8a", "armeabi-v7a")\n        }'
if 'listOf("arm64-v8a", "armeabi-v7a")' in text:
    print('[OK] build.gradle.kts: abiFilters 双架构 (arm64-v8a + armeabi-v7a) 已配置')
elif 'abiFilters' in text:
    new_text = re.sub(r'abiFilters\s*\+=.*', 'abiFilters += listOf("arm64-v8a", "armeabi-v7a")', text)
    assert new_text != text, 'failed to update abiFilters'
    p.write_text(new_text, encoding='utf-8')
    print('[OK] build.gradle.kts: abiFilters 已升级为双架构')
else:
    anchor = 'consumerProguardFiles("proguard-rules.pro")'
    assert anchor in text, f'anchor not found in {p}'
    p.write_text(text.replace(anchor, anchor + '\n' + target_block, 1), encoding='utf-8')
    print('[OK] build.gradle.kts: 新增双架构 abiFilters (arm64-v8a + armeabi-v7a)')
PY

# ═══════════════════════════════════════════════════════════
# Phase 3b: 应用 OpenSSL + GitHub 镜像补丁
# ═══════════════════════════════════════════════════════════
step "Phase 3b: 应用 OpenSSL 与镜像源补丁"

# 补丁 5: depinfo.sh — mbedtls→openssl 版本/依赖/ffmpeg 后端
if grep -q '^v_openssl=' "$BS/include/depinfo.sh"; then
    ok "[5/9] depinfo.sh: v_openssl 已存在"
else
    sed -i 's/^v_mbedtls=.*/v_openssl=3.5.0/' "$BS/include/depinfo.sh"
    sed -i 's/^dep_mbedtls=()/dep_openssl=()/' "$BS/include/depinfo.sh"
    sed -i 's/^dep_ffmpeg=(mbedtls /dep_ffmpeg=(openssl /' "$BS/include/depinfo.sh"
    ok "[5/9] depinfo.sh: mbedtls→openssl"
fi

# 补丁 6: download-deps.sh — openssl clone + GitHub mirrors
if grep -q 'Mbed-TLS/mbedtls.git' "$BS/include/download-deps.sh"; then
    sed -i '/Mbed-TLS\/mbedtls.git/c\[ ! -d openssl ] && git clone --depth 1 --branch openssl-$v_openssl https://github.com/openssl/openssl.git openssl' \
        "$BS/include/download-deps.sh"
    ok "[6/9] download-deps.sh: mbedtls → openssl.git"
else
    ok "[6/9] download-deps.sh: openssl 已配置"
fi

if grep -q 'code.videolan.org' "$BS/include/download-deps.sh"; then
    sed -i 's|https://code.videolan.org/videolan/dav1d.git|https://github.com/videolan/dav1d.git|' \
        "$BS/include/download-deps.sh"
    sed -i 's|https://code.videolan.org/videolan/libplacebo.git|https://github.com/haasn/libplacebo.git|' \
        "$BS/include/download-deps.sh"
    ok "download-deps.sh: videolan.org → GitHub 镜像"
fi

# 补丁 7: ffmpeg.sh — --enable-mbedtls→--enable-openssl + libpostproc 安全软链
if grep -q 'mbedtls' "$BS/scripts/ffmpeg.sh"; then
    sed -i 's/mbedtls/openssl/g' "$BS/scripts/ffmpeg.sh"
    ok "[7/9] ffmpeg.sh: mbedtls→openssl"
else
    ok "[7/9] ffmpeg.sh: openssl (已应用)"
fi
if grep -q '^ln -sf "\$prefix_dir"/lib/libpostproc.so' "$BS/scripts/ffmpeg.sh"; then
    sed -i 's#^ln -sf "\$prefix_dir"/lib/libpostproc.so.*#[ -e "$prefix_dir"/lib/libpostproc.so ] \&\& ln -sf "$prefix_dir"/lib/libpostproc.so "$native_dir" || true#' \
        "$BS/scripts/ffmpeg.sh"
fi

# 补丁 8: openssl.sh (支持多架构独立 _build 目录，防止 armv7l / arm64 目标污染；修复 OpenSSL 3.5.0 android-arm 缺失 adr .Lrcon)
cat > "$BS/scripts/openssl.sh" << 'OPENSSL_EOF'
#!/bin/bash -e

. ../../include/depinfo.sh
. ../../include/path.sh

build=_build$ndk_suffix

if [ "$1" == "build" ]; then
	true
elif [ "$1" == "clean" ]; then
	rm -rf "$build"
	exit 0
else
	exit 255
fi

case "$ndk_triple" in
	aarch64-linux-android) osl_target=android-arm64 ;;
	arm-linux-androideabi) osl_target=android-arm ;;
	x86_64-linux-android)  osl_target=android-x86_64 ;;
	i686-linux-android)    osl_target=android-x86 ;;
	*) echo "openssl: 未知 arch $ndk_triple"; exit 1 ;;
esac

# OpenSSL 3.5.0 bug: android-arm 使用 perlasm_scheme="void"，但 aesv8-armx.pl 错误地判断
# `if ($flavour =~ /32/)` 而非 `if ($flavour !~ /64/)`，导致 32-bit ARM 丢失 `adr r3,.Lrcon`，
# 在支持 ARMv8 AES 指令的 32-bit 电视/设备上触发 SIGSEGV (fault addr 0xfffffffe)。
if grep -qF 'if ($flavour =~ /32/);' crypto/aes/asm/aesv8-armx.pl; then
	sed -i 's/if (\$flavour =~ \/32\/);/if (\$flavour !~ \/64\/);/' crypto/aes/asm/aesv8-armx.pl
fi

export ANDROID_NDK_ROOT="$DIR/sdk/android-sdk-$os/ndk/$v_ndk"
export ANDROID_API=26

mkdir -p "$build"
cd "$build"
../Configure "$osl_target" \
	-D__ANDROID_API__=26 \
	--prefix="$prefix_dir" \
	no-shared no-tests no-makedepend no-ssl3 no-comp

make -j"$cores" 2>/dev/null || make
make install_sw
OPENSSL_EOF
chmod +x "$BS/scripts/openssl.sh"
ok "[8/9] openssl.sh: 已就绪 (支持多架构独立构建目录 + android-arm aesv8-armx 修复)"

# 补丁 9: 删除 mbedtls.sh
if [[ -f "$BS/scripts/mbedtls.sh" ]]; then
    rm "$BS/scripts/mbedtls.sh"
    ok "[9/9] mbedtls.sh: 已删除"
else
    ok "[9/9] mbedtls.sh: 已无此文件"
fi

# ═══════════════════════════════════════════════════════════
# Phase 3c: 禁用绕过 AppLogger 的原始 logcat sink (CR-017)
# ═══════════════════════════════════════════════════════════
step "Phase 3c: 应用 Android 原生日志安全补丁 (CR-017)"

[[ -f "$SECURITY_PATCH" ]] || die "缺少 CR-017 补丁: $SECURITY_PATCH"
if git -C "$LIBMPV_LOCAL" apply --reverse --check "$SECURITY_PATCH" 2>/dev/null; then
    ok "[10/10] CR-017 原始 logcat sink 已禁用"
elif git -C "$LIBMPV_LOCAL" apply --check "$SECURITY_PATCH"; then
    git -C "$LIBMPV_LOCAL" apply "$SECURITY_PATCH"
    ok "[10/10] CR-017 原始 logcat sink 已禁用"
else
    die "CR-017 补丁与当前 libmpv-android 源码不兼容"
fi

# ═══════════════════════════════════════════════════════════
# Phase 4: 配置编译环境
# ═══════════════════════════════════════════════════════════
step "Phase 4: 配置编译环境"

mkdir -p "$BS/sdk/bin"
ln -sfn "$ANDROID_HOME" "$BS/sdk/android-sdk-linux"
ln -sf "$(command -v meson)" "$BS/sdk/bin/meson"
if [[ -x "$ANDROID_HOME/cmake/4.1.2/bin/cmake" ]]; then
    ln -sf "$ANDROID_HOME/cmake/4.1.2/bin/cmake" "$BS/sdk/bin/cmake"
fi
ln -sf "$(command -v ninja)" "$BS/sdk/bin/ninja"

if [[ ! -x "$BS/sdk/bin/gas-preprocessor.pl" ]]; then
    info "下载 gas-preprocessor.pl..."
    wget -q "https://github.com/FFmpeg/gas-preprocessor/raw/master/gas-preprocessor.pl" \
         -O "$BS/sdk/bin/gas-preprocessor.pl" || \
    die "gas-preprocessor.pl 下载失败"
fi
chmod +x "$BS/sdk/bin/gas-preprocessor.pl"
ok "编译环境就绪"

if $CLEAN; then
    info "清理双架构编译缓存..."
    (cd "$BS" && ./build.sh --arch armv7l clean 2>/dev/null || true)
    (cd "$BS" && ./build.sh --arch arm64 clean 2>/dev/null || true)
    rm -rf "$LIBMPV_LOCAL/libmpv/src/main/jniLibs" "$LIBMPV_LOCAL/libmpv/build"
fi

# ═══════════════════════════════════════════════════════════
# Phase 5: 下载依赖源码并应用上游补丁
# ═══════════════════════════════════════════════════════════
step "Phase 5: 下载依赖源码"

cd "$BS"
export IN_CI=1

if [[ ! -d "$ANDROID_HOME/ndk/29.0.14206865" ]] || \
   [[ ! -d "$ANDROID_HOME/cmake/4.1.2" ]] || \
   [[ ! -d "$ANDROID_HOME/build-tools/37.0.0" ]] || \
   [[ ! -d "$ANDROID_HOME/platforms/android-36" ]]; then
    info "补齐 Android SDK/NDK 组件..."
    yes | ./include/download-sdk.sh
fi

./include/download-deps.sh 2>&1 | tail -20
mkdir -p "$BS/deps/shaderc"
./patch.sh 2>&1 | tail -10 || true
ok "依赖源码就绪"

# ═══════════════════════════════════════════════════════════
# Phase 6: 编译双 ABI (armeabi-v7a + arm64-v8a)
# ═══════════════════════════════════════════════════════════
step "Phase 6: 编译双 ABI libmpv-android (armeabi-v7a + arm64-v8a)"
info "完整日志: $BUILD_LOG"

BUILD_START=$(date +%s)
cd "$BS"

{
    echo "=== [1/2] Building armeabi-v7a (armv7l) ==="
    ./build.sh --arch armv7l mpv
    echo "=== [2/2] Building arm64-v8a (arm64) + assembling AAR ==="
    ./build.sh --arch arm64
} 2>&1 | tee "$BUILD_LOG" | tail -40

BUILD_EXIT=${PIPESTATUS[0]}
BUILD_END=$(date +%s)
BUILD_MIN=$(( (BUILD_END - BUILD_START) / 60 ))

if [[ "$BUILD_EXIT" -ne 0 ]]; then
    err "编译失败(exit code $BUILD_EXIT), 完整日志: $BUILD_LOG"
    exit "$BUILD_EXIT"
fi

ok "双 ABI 编译完成, 耗时约 ${BUILD_MIN} 分钟"

# ═══════════════════════════════════════════════════════════
# Phase 7: 验证双 ABI 产物 + 写入本地 Maven
# ═══════════════════════════════════════════════════════════
step "Phase 7: 验证双 ABI 产物"

[[ -f "$AAR_SRC" ]] || die "未找到 AAR: $AAR_SRC"
AAR_SIZE=$(du -h "$AAR_SRC" | cut -f1)
ok "AAR: $AAR_SRC ($AAR_SIZE)"

TMP_DIR=$(mktemp -d)
trap "rm -rf $TMP_DIR" EXIT

for abi in "${TARGET_ABIS[@]}"; do
    mkdir -p "$TMP_DIR/$abi"
    unzip -j -o "$AAR_SRC" "jni/$abi/libmpv.so" "jni/$abi/libplayer.so" -d "$TMP_DIR/$abi/" >/dev/null 2>&1 \
        || die "AAR 缺少 jni/$abi/libmpv.so 或 libplayer.so"

    VK_COUNT=$(nm -D "$TMP_DIR/$abi/libmpv.so" 2>/dev/null | grep -c " vk" || true)
    NEEDS_VULKAN=$(readelf -d "$TMP_DIR/$abi/libmpv.so" 2>/dev/null | grep -c "libvulkan.so" || true)
    AAUDIO_STR=$(strings "$TMP_DIR/$abi/libmpv.so" 2>/dev/null | grep -c '^libaaudio.so$' || true)
    RAW_LOG_FORMATS=$(strings "$TMP_DIR/$abi/libplayer.so" 2>/dev/null | grep -Ec '^\[%s:%s\] %s$|^event: %s$' || true)

    ok "[$abi] vk符号=$VK_COUNT, libvulkan=$NEEDS_VULKAN, libaaudio=$AAUDIO_STR, raw_logcat=$RAW_LOG_FORMATS"

    [[ "$VK_COUNT" -gt 0 ]] && [[ "$NEEDS_VULKAN" -gt 0 ]] || die "[$abi] Vulkan 验证失败!"
    [[ "$AAUDIO_STR" -gt 0 ]] || die "[$abi] AAudio 后端未编入 libmpv.so!"
    [[ "$RAW_LOG_FORMATS" -eq 0 ]] || die "[$abi] libplayer.so 仍包含原始 mpv logcat sink!"
done

info "写入本地 Maven 仓库..."
mkdir -p "$TARGET_DIR"
cp "$AAR_SRC" "$TARGET_AAR"
cat > "$TARGET_POM" << 'POM_EOF'
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>
    <groupId>dev.jdtech.mpv</groupId>
    <artifactId>libmpv</artifactId>
    <version>1.0.0</version>
    <packaging>aar</packaging>
    <description>libmpv-android v1.0.0 (dual-ABI arm64-v8a + armeabi-v7a, Vulkan + OpenSSL + AAudio + CR-017) 预编译 AAR</description>
</project>
POM_EOF

ok "已写入 AAR: $TARGET_AAR ($(du -h "$TARGET_AAR" | cut -f1))"
ok "已写入 POM: $TARGET_POM"
