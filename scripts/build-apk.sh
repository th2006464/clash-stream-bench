#!/bin/bash
# 一键构建 debug APK：Go bridge (gomobile AAR) + Android (Gradle)
# 依赖：Go 1.26+、gomobile、JDK 17、Android SDK (platform-34) 与 NDK 26.x
set -euo pipefail
cd "$(dirname "$0")/.."

export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
export ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-$ANDROID_HOME/ndk/26.1.10909125}"
export PATH="$JAVA_HOME/bin:$PATH:$(go env GOPATH)/bin"

echo "== 1/3 Go 测试与 vet =="
(cd bridge/go && go vet ./... && go test ./...)

echo "== 2/3 gomobile bind（arm64-v8a） =="
mkdir -p app/libs
(cd bridge/go && gomobile bind -target=android/arm64 -androidapi 26 \
    -ldflags="-s -w" -o ../../app/libs/bridge.aar .)

echo "== 3/3 Gradle assembleDebug =="
./gradlew testDebugUnitTest assembleDebug

echo "APK: app/build/outputs/apk/debug/app-debug.apk"
