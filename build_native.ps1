# ==============================================================================
# put in air — Windows PowerShell Build Script (Rust cargo-ndk + C++20 NDK + APK)
# Run from the repository root in PowerShell:
#   .\build_native.ps1
# ==============================================================================
$ErrorActionPreference = "Stop"

Write-Host "[1/4] Verifying Rust Android cross-compilation targets..." -ForegroundColor Cyan
rustup target add aarch64-linux-android armv7-linux-androideabi

if (-not (Get-Command cargo-ndk -ErrorAction SilentlyContinue)) {
    Write-Host "[2/4] Installing cargo-ndk..." -ForegroundColor Cyan
    cargo install cargo-ndk
} else {
    Write-Host "[2/4] cargo-ndk already installed." -ForegroundColor Green
}

Write-Host "[3/4] Compiling 16 KB-aligned Rust core (libputair_rust.so) for arm64-v8a & armeabi-v7a..." -ForegroundColor Cyan
$env:RUSTFLAGS = "-C link-arg=-Wl,-z,max-page-size=16384 -C link-arg=-Wl,-z,common-page-size=16384"
cargo ndk `
    -t arm64-v8a `
    -t armeabi-v7a `
    -o app/src/main/jniLibs `
    build --manifest-path rust_core/Cargo.toml --release

Write-Host "[4/4] Building Android APK (triggers C++20 CMake libputair_cpp.so + libc++_shared.so + Compose shell)..." -ForegroundColor Cyan
.\gradlew.bat :app:assembleDebug -PenableNativeBuild=true

Write-Host "Build complete! Output APK: app\build\outputs\apk\debug\app-debug.apk" -ForegroundColor Green
