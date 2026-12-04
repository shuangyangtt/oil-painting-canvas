#!/bin/bash
# 编译 release APK 并安装到 USB 连着的手机（多台设备时：./install.sh <序列号>）
set -e
cd "$(dirname "$0")"
./gradlew -q assembleRelease
S=${1:+-s $1}
adb $S install -r app/build/outputs/apk/release/app-release.apk
adb $S shell am start -n app.projector.remote/.MainActivity
