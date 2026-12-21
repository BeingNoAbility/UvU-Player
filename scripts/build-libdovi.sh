#!/usr/bin/env bash
set -euo pipefail

# Cross-compile MIT-licensed quietvoid/dovi_tool (dolby_vision C-API) into
# tools/libdovi/{arm64-v8a,armeabi-v7a}/libdovi.so with 16KB page alignment & SONAME.
DOVI_TAG="2.3.4"
REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT_ROOT="$REPO_ROOT/tools/libdovi"

if [ -n "${ANDROID_NDK_HOME:-}" ] && [ -d "$ANDROID_NDK_HOME" ]; then
  NDK_DIR="$ANDROID_NDK_HOME"
elif [ -d "$REPO_ROOT/tools/android-sdk/ndk/29.0.14206865" ]; then
  NDK_DIR="$REPO_ROOT/tools/android-sdk/ndk/29.0.14206865"
elif [ -n "${ANDROID_HOME:-}" ] && [ -d "$ANDROID_HOME/ndk/29.0.14206865" ]; then
  NDK_DIR="$ANDROID_HOME/ndk/29.0.14206865"
else
  echo "ERROR: Android NDK 29.0.14206865 not found. Set ANDROID_NDK_HOME." >&2
  exit 1
fi

HOST_TAG="$(uname -s | tr '[:upper:]' '[:lower:]')-$(uname -m)"
TOOLCHAIN="$NDK_DIR/toolchains/llvm/prebuilt/$HOST_TAG"
if [ ! -d "$TOOLCHAIN" ]; then
  TOOLCHAIN="$NDK_DIR/toolchains/llvm/prebuilt/linux-x86_64"
fi
STRIP_BIN="$TOOLCHAIN/bin/llvm-strip"
READELF_BIN="$(command -v readelf || echo "$TOOLCHAIN/bin/llvm-readelf")"

WORK_DIR="$(mktemp -d)"
trap 'rm -rf "$WORK_DIR"' EXIT

echo "[build-libdovi] Cloning quietvoid/dovi_tool @ $DOVI_TAG..."
git clone --depth 1 --branch "$DOVI_TAG" https://github.com/quietvoid/dovi_tool.git "$WORK_DIR/dovi_tool"

CRATE_DIR="$WORK_DIR/dovi_tool/dolby_vision"
python3 - "$CRATE_DIR/Cargo.toml" <<'PY'
import sys
path = sys.argv[1]
txt = open(path, "r", encoding="utf-8").read()
if 'crate-type' not in txt:
    txt = txt.replace(
        "[lib]\ndoctest = false",
        '[lib]\nname = "dovi"\ncrate-type = ["cdylib"]\ndoctest = false'
    )
if "[profile.release]" not in txt:
    txt += '\n[profile.release]\nopt-level = "z"\nlto = true\ncodegen-units = 1\npanic = "abort"\n'
open(path, "w", encoding="utf-8").write(txt)
PY

build_abi() {
  local RUST_TARGET="$1"
  local ANDROID_ABI="$2"
  local LINKER_BIN="$3"
  local CARGO_TARGET_ENV="$4"

  echo "[build-libdovi] Building $ANDROID_ABI ($RUST_TARGET)..."
  mkdir -p "$OUT_ROOT/$ANDROID_ABI"

  env \
    "${CARGO_TARGET_ENV}=${LINKER_BIN}" \
    RUSTFLAGS="-C panic=abort -C link-arg=-Wl,-soname,libdovi.so -C link-arg=-Wl,-z,max-page-size=16384" \
    cargo build \
      --manifest-path "$CRATE_DIR/Cargo.toml" \
      --release \
      --target "$RUST_TARGET" \
      --features capi

  local BUILT_SO="$WORK_DIR/dovi_tool/target/$RUST_TARGET/release/libdovi.so"
  if [ ! -f "$BUILT_SO" ]; then
    BUILT_SO="$CRATE_DIR/target/$RUST_TARGET/release/libdovi.so"
  fi
  cp "$BUILT_SO" "$OUT_ROOT/$ANDROID_ABI/libdovi.so"
  "$STRIP_BIN" --strip-unneeded "$OUT_ROOT/$ANDROID_ABI/libdovi.so"

  echo "[build-libdovi] Verifying $ANDROID_ABI/libdovi.so:"
  ls -lh "$OUT_ROOT/$ANDROID_ABI/libdovi.so"
  "$READELF_BIN" -d "$OUT_ROOT/$ANDROID_ABI/libdovi.so" | grep -E "SONAME|NEEDED"
  "$READELF_BIN" -l "$OUT_ROOT/$ANDROID_ABI/libdovi.so" | grep -E "LOAD"
  nm -D "$OUT_ROOT/$ANDROID_ABI/libdovi.so" | grep -E "dovi_(parse_unspec62_nalu|convert_rpu_with_mode|write_unspec62_nalu|rpu_free|data_free)"
}

build_abi \
  "aarch64-linux-android" \
  "arm64-v8a" \
  "$TOOLCHAIN/bin/aarch64-linux-android26-clang" \
  "CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER"

build_abi \
  "armv7-linux-androideabi" \
  "armeabi-v7a" \
  "$TOOLCHAIN/bin/armv7a-linux-androideabi26-clang" \
  "CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER"

echo "[build-libdovi] Done! Outputs in $OUT_ROOT"
