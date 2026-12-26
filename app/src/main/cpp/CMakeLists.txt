# SPDX-License-Identifier: GPL-2.0-only
# Copyright (C) 2026 denartes
cmake_minimum_required(VERSION 3.22.1)
project(nomadprobe LANGUAGES C CXX)

add_library(nomadprobe SHARED native_probe.cpp)
target_compile_features(nomadprobe PRIVATE cxx_std_17)

add_executable(nomad_apk_exec apk_exec.c)
set_target_properties(nomad_apk_exec PROPERTIES
    RUNTIME_OUTPUT_DIRECTORY "${CMAKE_CURRENT_BINARY_DIR}/apkExecutable")
add_custom_command(TARGET nomad_apk_exec POST_BUILD
    COMMAND "${CMAKE_COMMAND}" -E make_directory
        "${CMAKE_CURRENT_SOURCE_DIR}/../../../build/generated/nativeProbeJniLibs/arm64-v8a"
    COMMAND "${CMAKE_COMMAND}" -E copy "$<TARGET_FILE:nomad_apk_exec>"
        "${CMAKE_CURRENT_SOURCE_DIR}/../../../build/generated/nativeProbeJniLibs/arm64-v8a/libnomad_apk_exec.so")
