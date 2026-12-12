# SmoothLauncher build script (Windows / PowerShell)
# Builds the Rust JNI libs for all ABIs, then the release APK.
# Usage:  .\build.ps1            (release)
#         .\build.ps1 -Debug     (debug APK)
param([switch]$Debug)

$ErrorActionPreference = "Stop"
Set-Location $PSScriptRoot

Write-Host "==> Building Rust JNI libraries (arm64-v8a, armeabi-v7a, x86_64, x86)..."
cargo ndk -t arm64-v8a -t armeabi-v7a -t x86_64 -t x86 -o app/jniLibs build --release --lib
if ($LASTEXITCODE -ne 0) { throw "cargo ndk failed" }

if ($Debug) {
    Write-Host "==> Building debug APK..."
    .\gradlew.bat assembleDebug
    $apk = "app\build\outputs\apk\debug\app-debug.apk"
} else {
    Write-Host "==> Building release APK..."
    .\gradlew.bat assembleRelease
    $apk = "app\build\outputs\apk\release\app-release.apk"
}
if ($LASTEXITCODE -ne 0) { throw "gradle build failed" }

Write-Host ""
Write-Host "Done: $apk"
Write-Host "Install + set as default home:"
Write-Host "  adb install -r $apk"
Write-Host "  adb shell cmd role add-role-holder android.app.role.HOME com.smoothlauncher.app 0"
Write-Host "  adb shell am start -a android.intent.action.MAIN -c android.intent.category.HOME"
