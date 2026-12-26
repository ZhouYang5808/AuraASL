cmake_minimum_required(VERSION 3.18)
project(auraaslcore C)

set(CMAKE_C_STANDARD 11)

add_library(auraaslcore SHARED
        path.c
        mem.c
        elf.c
        super.c
        seccomp_filter.c
        session.c
        log.c
        jni.c)

target_compile_options(auraaslcore PRIVATE -O2 -Wall -Wextra -Wno-unused-parameter
        -Wno-sign-compare -fno-stack-protector)

# 只支持 64 位 ARM（Android 14 设备基本都是 arm64）
if (NOT ANDROID_ABI STREQUAL "arm64-v8a")
    message(FATAL_ERROR "auraaslcore 只支持 arm64-v8a")
endif()

target_link_libraries(auraaslcore log)
