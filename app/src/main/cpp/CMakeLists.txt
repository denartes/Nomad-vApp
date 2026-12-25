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

add_executable(nomad_cortex_process_launcher cortex_process_launcher.c)
target_compile_options(nomad_cortex_process_launcher PRIVATE -Wall -Wextra -Werror)
set_target_properties(nomad_cortex_process_launcher PROPERTIES
    RUNTIME_OUTPUT_DIRECTORY "${CMAKE_CURRENT_BINARY_DIR}/cortexProcessLauncher"
    OUTPUT_NAME "libnomad_cortex_process_launcher.so")
add_custom_command(TARGET nomad_cortex_process_launcher POST_BUILD
    COMMAND "${CMAKE_COMMAND}" -E make_directory
        "${CMAKE_CURRENT_SOURCE_DIR}/../../../build/generated/nativeProbeJniLibs/arm64-v8a"
    COMMAND "${CMAKE_COMMAND}" -E copy "$<TARGET_FILE:nomad_cortex_process_launcher>"
        "${CMAKE_CURRENT_SOURCE_DIR}/../../../build/generated/nativeProbeJniLibs/arm64-v8a/libnomad_cortex_process_launcher.so")
