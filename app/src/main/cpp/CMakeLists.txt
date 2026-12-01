cmake_minimum_required(VERSION 3.22.1)
project(putair_cpp LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

# Locate prebuilt Rust core shared library compiled via cargo-ndk
set(RUST_LIB_PATH "${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}/libputair_rust.so")
set(RUST_INCLUDE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../../../rust_core/include")

add_library(putair_rust SHARED IMPORTED)
set_target_properties(putair_rust PROPERTIES
    IMPORTED_LOCATION "${RUST_LIB_PATH}"
)

add_library(putair_cpp SHARED
    fd_streamer.cpp
    telemetry_engine.cpp
    jni_bridge.cpp
)

target_include_directories(putair_cpp PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}"
    "${RUST_INCLUDE_DIR}"
)

target_compile_options(putair_cpp PRIVATE
    -O3
    -fvisibility=hidden
    -Wall
    -Wextra
    -Wno-unused-parameter
)

find_library(log-lib log)
find_library(android-lib android)

target_link_libraries(putair_cpp
    putair_rust
    ${log-lib}
    ${android-lib}
)
