#!/usr/bin/env bash
# 仅供隔离的 Android 模拟器使用，不在连接的真机上安装或授权。
set -euo pipefail
cd "$(dirname "$0")/../app/android"
serial=${1:?请指定 Android 模拟器序列号，例如 emulator-5580}
[[ $serial =~ ^emulator-[0-9]+$ ]] || exit 2
device=(adb -s "$serial")
timeout 90 "${device[@]}" wait-for-device
[[ $("${device[@]}" shell getprop ro.kernel.qemu | tr -d '\r') == 1 ]] || exit 2
pkg=io.github.djasdh.hermes_go
../../tooling/build-apk.sh --debug -f x64 --keep-daemon -- --no-pub
./gradlew :app:testX64DebugUnitTest --tests "$pkg.hermes.*" \
  :app:assembleX64DebugAndroidTest -Ptarget-platform=android-x64 --console=plain -q
apk=../build/app/outputs/apk
"${device[@]}" install -r ../build/app/outputs/flutter-apk/app-x64-debug.apk
"${device[@]}" install -r "$apk/androidTest/x64/debug/app-x64-debug-androidTest.apk"
if (( $("${device[@]}" shell getprop ro.build.version.sdk | tr -d '\r') >= 33 )); then
  "${device[@]}" shell pm grant "$pkg" android.permission.POST_NOTIFICATIONS
fi
result=$("${device[@]}" shell am instrument -w -r -e class "$pkg.hermes.HermesNotificationDeviceTest" \
  "$pkg.test/android.test.InstrumentationTestRunner")
printf '%s\n' "$result"
grep -Eq 'OK \([1-9][0-9]* tests?\)' <<< "$result"
