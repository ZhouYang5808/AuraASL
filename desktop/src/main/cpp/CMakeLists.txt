cmake_minimum_required(VERSION 3.18)
project(auraasldesktop C)

add_library(auraasldesktop SHARED pty.c)
target_compile_options(auraasldesktop PRIVATE -O2 -Wall)

if (NOT ANDROID_ABI STREQUAL "arm64-v8a")
    message(FATAL_ERROR "只支持 arm64-v8a")
endif()
