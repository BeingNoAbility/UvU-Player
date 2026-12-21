#!/usr/bin/env bash
set -euo pipefail

# Verifies the resolved Maven Central dev.jdtech.mpv:libmpv:1.1.0 AAR and tracked tools/libdovi/.so:
# 1. Exact SHA-256 checksum of libmpv-1.1.0.aar
# 2. All 31 ass_* symbols + ass_fontconfig_add_provider + pl_shader_dovi_reshape + pl_opengl_create
#    exported GLOBAL DEFAULT in libmpv.so on both arm64-v8a and armeabi-v7a
# 3. All 29 FFmpeg audio bridge symbols + LIBAVCODEC_63 / LIBAVUTIL_61 / LIBSWRESAMPLE_7 on both ABIs
# 4. 16 KB (0x4000) PT_LOAD alignment on ALL arm64-v8a .so files (libmpv AAR + tools/libdovi)
# 5. libvulkan.so absent from libmpv.so DT_NEEDED on both ABIs

EXPECTED_SHA256="20fd972e70d8e73bf8900d911f3ae0eeae354606baeb0fe58caa1a6380e196aa"
ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
AAR_PATH=""

while [[ $# -gt 0 ]]; do
  case "$1" in
    --aar)
      AAR_PATH="${2:-}"
      shift 2
      ;;
    *)
      echo "Usage: $0 [--aar <path-to-libmpv-1.1.0.aar>]" >&2
      exit 2
      ;;
  esac
done

if [[ -z "$AAR_PATH" ]]; then
  AAR_PATH="$(cd "$ROOT_DIR" && ./gradlew --no-daemon -q :player-core:printLibmpvAarPath | tail -n 1 | tr -d '\r')"
fi

if [[ ! -f "$AAR_PATH" ]]; then
  echo "FAIL: libmpv AAR not found at '$AAR_PATH'" >&2
  exit 1
fi

READELF_BIN="$(command -v readelf || true)"
if [[ -z "$READELF_BIN" && -n "${ANDROID_HOME:-}" ]]; then
  READELF_BIN="$(find "${ANDROID_HOME}/ndk" -name llvm-readelf -type f 2>/dev/null | head -n 1 || true)"
fi
if [[ -z "$READELF_BIN" ]]; then
  echo "FAIL: neither readelf nor NDK llvm-readelf found in PATH / ANDROID_HOME" >&2
  exit 1
fi

echo "[1/5] Checking SHA-256 of $AAR_PATH..."
ACTUAL_SHA256="$(sha256sum "$AAR_PATH" | awk '{print $1}')"
if [[ "$ACTUAL_SHA256" != "$EXPECTED_SHA256" ]]; then
  echo "FAIL: SHA-256 mismatch!" >&2
  echo "  expected: $EXPECTED_SHA256" >&2
  echo "  actual:   $ACTUAL_SHA256" >&2
  exit 1
fi
echo "  OK SHA-256 = $ACTUAL_SHA256"

TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT
unzip -q "$AAR_PATH" 'jni/arm64-v8a/*.so' 'jni/armeabi-v7a/*.so' -d "$TMP_DIR"

ASS_SYMS=(
  ass_library_version ass_library_init ass_library_done ass_set_fonts_dir
  ass_set_extract_fonts ass_set_message_cb ass_add_font ass_clear_fonts
  ass_renderer_init ass_renderer_done ass_set_frame_size ass_set_storage_size
  ass_set_margins ass_set_use_margins ass_set_pixel_aspect ass_set_font_scale
  ass_set_hinting ass_set_line_position ass_set_fonts
  ass_set_selective_style_override_enabled ass_set_selective_style_override
  ass_set_cache_limits ass_render_frame ass_new_track ass_free_track
  ass_process_codec_private ass_process_chunk ass_set_check_readorder
  ass_configure_prune ass_flush_events ass_read_memory
  ass_fontconfig_add_provider
)

AVCODEC_SYMS=(
  avcodec_version avcodec_find_decoder_by_name avcodec_alloc_context3
  avcodec_free_context avcodec_open2 avcodec_flush_buffers
  avcodec_send_packet avcodec_receive_frame
  av_packet_alloc av_new_packet av_packet_unref av_packet_free
)

AVUTIL_SYMS=(
  avutil_version av_frame_alloc av_frame_unref av_frame_free
  av_malloc av_freep av_channel_layout_default av_channel_layout_copy
  av_channel_layout_uninit av_channel_layout_compare av_get_bytes_per_sample
)

SWRESAMPLE_SYMS=(
  swresample_version swr_alloc_set_opts2 swr_init swr_convert
  swr_get_out_samples swr_free
)

check_exported_syms() {
  local so_path="$1"
  local tag="$2"
  shift 2
  local dynsyms
  dynsyms="$("$READELF_BIN" -Ws --dyn-syms "$so_path" | awk '$5=="GLOBAL" && $6=="DEFAULT" && $7!="UND" { sub(/@.*/, "", $8); print $8 }')"
  local missing=0
  for sym in "$@"; do
    if ! grep -qx "$sym" <<< "$dynsyms"; then
      echo "FAIL [$tag]: missing GLOBAL DEFAULT symbol '$sym' in $so_path" >&2
      missing=$((missing + 1))
    fi
  done
  if [[ "$missing" -gt 0 ]]; then
    exit 1
  fi
}

echo "[2/5] Checking 31 ass_* + ass_fontconfig_add_provider + libplacebo DV5 symbols & no libvulkan.so..."
for abi in arm64-v8a armeabi-v7a; do
  mpv_so="$TMP_DIR/jni/$abi/libmpv.so"
  test -f "$mpv_so"
  check_exported_syms "$mpv_so" "$abi/libmpv" "${ASS_SYMS[@]}" pl_shader_dovi_reshape pl_opengl_create
  local_dyn="$("$READELF_BIN" -dW "$mpv_so")"
  if grep -q "libvulkan.so" <<< "$local_dyn"; then
    echo "FAIL [$abi]: unexpected libvulkan.so in DT_NEEDED of $mpv_so" >&2
    exit 1
  fi
  echo "  OK [$abi] 32 libass/fontconfig syms + pl_shader_dovi_reshape + pl_opengl_create + no libvulkan.so"
done

echo "[3/5] Checking 29 FFmpeg audio symbols & major version tags (63/61/7)..."
for abi in arm64-v8a armeabi-v7a; do
  avc="$TMP_DIR/jni/$abi/libavcodec.so"
  avu="$TMP_DIR/jni/$abi/libavutil.so"
  swr="$TMP_DIR/jni/$abi/libswresample.so"
  check_exported_syms "$avc" "$abi/libavcodec" "${AVCODEC_SYMS[@]}"
  check_exported_syms "$avu" "$abi/libavutil" "${AVUTIL_SYMS[@]}"
  check_exported_syms "$swr" "$abi/libswresample" "${SWRESAMPLE_SYMS[@]}"
  avc_syms="$("$READELF_BIN" -Ws --dyn-syms "$avc")"
  avu_syms="$("$READELF_BIN" -Ws --dyn-syms "$avu")"
  swr_syms="$("$READELF_BIN" -Ws --dyn-syms "$swr")"
  grep -q "LIBAVCODEC_63" <<< "$avc_syms" || { echo "FAIL [$abi]: LIBAVCODEC_63 not found" >&2; exit 1; }
  grep -q "LIBAVUTIL_61" <<< "$avu_syms" || { echo "FAIL [$abi]: LIBAVUTIL_61 not found" >&2; exit 1; }
  grep -q "LIBSWRESAMPLE_7" <<< "$swr_syms" || { echo "FAIL [$abi]: LIBSWRESAMPLE_7 not found" >&2; exit 1; }
  echo "  OK [$abi] 29/29 FFmpeg audio syms + LIBAVCODEC_63 / LIBAVUTIL_61 / LIBSWRESAMPLE_7"
done

echo "[4/5] Checking 16 KB (0x4000) PT_LOAD alignment on ALL arm64-v8a .so files..."
check_16k() {
  local so_path="$1"
  local bad
  bad="$("$READELF_BIN" -lW "$so_path" | awk '$1=="LOAD" { align=$NF; if (align != "0x4000" && align != "0x10000") print align }')"
  if [[ -n "$bad" ]]; then
    echo "FAIL: non-16KB PT_LOAD alignment ($bad) in $so_path" >&2
    exit 1
  fi
}
for so in "$TMP_DIR"/jni/arm64-v8a/*.so "$ROOT_DIR/tools/libdovi/arm64-v8a/libdovi.so"; do
  test -f "$so"
  check_16k "$so"
done
echo "  OK all arm64-v8a .so files (libmpv AAR + libdovi.so) are 0x4000 (16 KB) aligned"

echo "[5/5] Checking tools/libdovi/armeabi-v7a/libdovi.so presence..."
test -f "$ROOT_DIR/tools/libdovi/armeabi-v7a/libdovi.so"
echo "ALL libmpv 1.1.0 & libdovi ARTIFACT CHECKS PASSED!"
