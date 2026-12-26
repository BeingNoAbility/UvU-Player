cmake_minimum_required(VERSION 3.22.1)
project(uvu_media3_bridge C)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)

add_library(
    uvu_media3_bridge
    SHARED
    uvu_bridge_init.c
    uvu_ffmpeg_audio_core.c
    uvu_ffmpeg_audio.c
    uvu_libass_core.c
    uvu_libass_render.c
    uvu_libass_jni.c
    uvu_dovi_core.c
    uvu_dovi.c
)

target_include_directories(
    uvu_media3_bridge
    PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/include
)

target_compile_options(
    uvu_media3_bridge
    PRIVATE
    -Wall
    -Wextra
    -Werror
    -Wshadow
    -Wformat=2
    -Wstrict-prototypes
    -Wundef
    -O2
)

target_link_options(
    uvu_media3_bridge
    PRIVATE
    -Wl,-z,max-page-size=16384
)

find_library(log-lib log)
find_library(dl-lib dl)
find_library(jnigraphics-lib jnigraphics)
find_library(m-lib m)

target_link_libraries(
    uvu_media3_bridge
    ${log-lib}
    ${dl-lib}
    ${jnigraphics-lib}
    ${m-lib}
)
