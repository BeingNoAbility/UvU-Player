cmake_minimum_required(VERSION 3.22.1)
project(uvu_media3_bridge LANGUAGES C)

add_library(uvu_media3_bridge SHARED
    uvu_bridge_init.c
)

target_include_directories(uvu_media3_bridge PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/include
)

target_compile_options(uvu_media3_bridge PRIVATE
    -std=c11
    -O2
    -Wall
    -Wextra
    -Wno-unused-parameter
    -fvisibility=hidden
)

target_link_options(uvu_media3_bridge PRIVATE
    -Wl,-z,max-page-size=16384
)

find_library(log-lib log)
find_library(jnigraphics-lib jnigraphics)

target_link_libraries(uvu_media3_bridge
    ${log-lib}
    ${jnigraphics-lib}
    dl
)
