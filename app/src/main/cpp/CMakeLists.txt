cmake_minimum_required(VERSION 3.22.1)
project(putair_cpp LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

# Locate prebuilt Rust core shared library compiled via cargo-ndk
set(RUST_LIB_PATH "${CMAKE_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}/libputair_rust.so")
set(RUST_INCLUDE_DIR "${CMAKE_SOURCE_DIR}/../../../../rust_core/include")

if(NOT EXISTS "${RUST_LIB_PATH}")
    message(FATAL_ERROR
        "Missing prebuilt Rust library: ${RUST_LIB_PATH}. "
        "Compile Rust first with: cargo ndk -t arm64-v8a -t armeabi-v7a -o app/src/main/jniLibs build --manifest-path rust_core/Cargo.toml --release"
    )
endif()

add_library(putair_rust SHARED IMPORTED)
set_target_properties(putair_rust PROPERTIES
    IMPORTED_LOCATION "${RUST_LIB_PATH}"
    IMPORTED_SONAME "libputair_rust.so"
)

add_library(putair_cpp SHARED
    fd_streamer.cpp
    telemetry_engine.cpp
    rclone_loader.cpp
    local_fs_posix.cpp
    jni_bridge.cpp
)

target_include_directories(putair_cpp PRIVATE
    "${CMAKE_SOURCE_DIR}"
    "${RUST_INCLUDE_DIR}"
)

target_compile_options(putair_cpp PRIVATE
    -O3
    -flto
    -fvisibility=hidden
    -ffunction-sections
    -fdata-sections
    -Wall
    -Wextra
    -Wno-unused-parameter
)

# Enforce 16 KB ELF LOAD segment alignment required on Android 16/17 devices + LTO dead-code stripping
target_link_options(putair_cpp PRIVATE
    -flto
    "-Wl,--gc-sections"
    "-Wl,-z,max-page-size=16384"
    "-Wl,-z,common-page-size=16384"
)

find_library(log-lib log)
find_library(android-lib android)
find_library(dl-lib dl)

target_link_libraries(putair_cpp
    putair_rust
    ${log-lib}
    ${android-lib}
    ${dl-lib}
)
