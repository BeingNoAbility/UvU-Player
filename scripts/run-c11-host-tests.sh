#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

TMP_BIN="$(mktemp /tmp/uvu_c11_host_tests.XXXXXX)"
TMP_PROBE_SRC="$(mktemp /tmp/uvu_asan_probe.XXXXXX.c)"
TMP_PROBE_BIN="$(mktemp /tmp/uvu_asan_probe.XXXXXX)"
trap 'rm -f "$TMP_BIN" "$TMP_PROBE_SRC" "$TMP_PROBE_BIN"' EXIT

COMMON_WARN_FLAGS=(
  -std=c11 -O1 -g -fno-omit-frame-pointer
  -Wall -Wextra -Werror -Wshadow -Wformat=2 -Wstrict-prototypes -Wundef
)

SOURCES=(
  player-core/src/main/cpp/uvu_libass_core.c
  player-core/src/main/cpp/uvu_ffmpeg_audio_core.c
  player-core/src/main/cpp/uvu_dovi_core.c
  player-core/src/test/cpp/test_native_core.c
  player-core/src/test/cpp/test_native_v13_core.c
)

# Always enforce strict Clang C11 front-end warnings whenever clang is installed.
if command -v clang >/dev/null 2>&1; then
  clang "${COMMON_WARN_FLAGS[@]}" -Iplayer-core/src/main/cpp -fsyntax-only "${SOURCES[@]}"
fi

printf 'int main(void) { return 0; }\n' > "$TMP_PROBE_SRC"

CC_SAN=""
if command -v clang >/dev/null 2>&1 && \
   clang -std=c11 -fsanitize=address,undefined -fno-sanitize-recover=all \
     "$TMP_PROBE_SRC" -o "$TMP_PROBE_BIN" >/dev/null 2>&1; then
  CC_SAN="clang"
elif command -v gcc >/dev/null 2>&1 && \
     gcc -std=c11 -fsanitize=address,undefined -fno-sanitize-recover=all \
       "$TMP_PROBE_SRC" -o "$TMP_PROBE_BIN" >/dev/null 2>&1; then
  CC_SAN="gcc"
else
  echo "ERROR: Neither clang nor gcc has host ASan+UBSan runtime libraries installed." >&2
  exit 1
fi

echo "[c11-host-tests] Building ASan/LSan/UBSan test binary with ${CC_SAN}..."
"$CC_SAN" "${COMMON_WARN_FLAGS[@]}" \
  -fsanitize=address,undefined -fno-sanitize-recover=all \
  -Iplayer-core/src/main/cpp \
  "${SOURCES[@]}" \
  -o "$TMP_BIN" -lm

ASAN_OPTIONS=detect_leaks=1:abort_on_error=1 \
UBSAN_OPTIONS=print_stacktrace=1:halt_on_error=1 \
  "$TMP_BIN"
