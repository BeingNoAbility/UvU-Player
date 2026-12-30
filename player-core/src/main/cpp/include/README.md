# Third-Party C ABI Headers (Read-Only Declarations)

This directory contains **only** the minimal third-party C header files (`.h`) required at compile time by UvU-Player's thin C11 JNI bridge (`../uvu_ffmpeg_audio.c`, `../uvu_libass_jni.c`, `../uvu_libass_render.c`). **Zero third-party `.c` implementation sources are included.**

## Why These Headers Are Present

UvU-Player consumes prebuilt runtime native libraries (`libavcodec.so`, `libavutil.so`, `libswresample.so`, `libmpv.so`) from the immutable Maven Central artifact `dev.jdtech.mpv:libmpv:1.1.0`. Because that AAR ships `.so` binaries without C headers or Prefab metadata, our JNI bridge resolves symbols dynamically via `dlopen`/`dlsym` and includes these exact upstream ABI headers to guarantee compile-time struct layout and constant parity (checked with `_Static_assert` and runtime major-version guards).

## Included Upstream Headers & Licenses

| Subdirectory | Upstream Project & Version | Files | License | Consumer |
| --- | --- | --- | --- | --- |
| `libavcodec/`, `libavutil/`, `libswresample/` | [FFmpeg](https://ffmpeg.org/) `n9.0.2` (`libavcodec 63`, `libavutil 61`, `libswresample 7`) | 31 minimal transitive `.h` files | LGPL-2.1-or-later | `../uvu_ffmpeg_audio.c` |
| `ass/` | [libass](https://github.com/libass/libass) `0.17.5` (`0x01705000`) | 2 `.h` files (`ass.h`, `ass_types.h`) | ISC | `../uvu_libass_jni.c`, `../uvu_libass_render.c` |

Unused FFmpeg headers (desktop hardware-acceleration headers, crypto utilities, etc.) have been pruned, and this directory is marked `linguist-vendored` in `/.gitattributes`.

## Updating Headers

If `dev.jdtech.mpv:libmpv` is upgraded to a newer FFmpeg or libass release, refresh only the exact transitive header closure matching the new AAR's ABI versions (`scripts/verify-libmpv-aar.sh` verifies exported symbols and SONAME/version tags across both `arm64-v8a` and `armeabi-v7a`).
