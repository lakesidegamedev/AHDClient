#!/usr/bin/env bash
# Run inside the emulator runner: install, launch, watch for 45s, report.
# Exit 1 means the app is not proven to launch. The output says whether the
# app stopped while the emulator was alive, or the emulator itself went away.
set -u
pkg=net.lakesidegames.ahdclient
mkdir -p probe
# Every device call is bounded: a dead emulator must end the check, not the job.
a() { timeout 40 adb "$@"; }
alive() { [ "$(timeout 10 adb get-state 2>/dev/null | tr -d '\r')" = "device" ]; }
apksigner=$(ls "$ANDROID_HOME"/build-tools/*/apksigner | sort -V | tail -1)
# Pull-request builds have no release keystore, so their APK is unsigned and
# the emulator refuses it. Sign a copy with a throwaway debug key; the code
# under test is unchanged.
if ! "$apksigner" verify app.apk >/dev/null 2>&1; then
  keytool -genkeypair -keystore launch-test.jks -storepass launchtest -keypass launchtest \
    -alias launchtest -keyalg RSA -keysize 2048 -validity 1 -dname "CN=launch test" >/dev/null 2>&1
  "$apksigner" sign --ks launch-test.jks --ks-pass pass:launchtest --key-pass pass:launchtest app.apk
  echo "APK was unsigned; signed with a throwaway key for the launch test"
fi
a logcat -c
if ! timeout 180 adb install -r -g app.apk; then echo "RESULT: install failed (not a launch result)"; exit 1; fi
# Keep the log on the runner so it survives an emulator crash.
timeout 90 adb logcat > probe/launch-logcat.txt 2>/dev/null &
logger=$!
a shell am start -W -n "$pkg/.MainActivity"
pid=""
for second in 5 10 15 20 25 30 35 40 45; do
  sleep 5
  if ! alive || [ "$(a shell echo up | tr -d '\r')" != "up" ]; then
    echo "RESULT: emulator went away about ${second}s after launch (app pid was ${pid:-unknown})"
    kill "$logger" 2>/dev/null
    grep -E "AndroidRuntime|FATAL|Fatal signal|tombstone|panicked|lowmemorykiller|lmkd" probe/launch-logcat.txt | tail -40
    exit 1
  fi
  pid=$(a shell pidof "$pkg" | tr -d '\r')
  echo "process after ${second}s: ${pid:-NOT RUNNING}"
  if [ -z "$pid" ]; then
    # The emulator can die between the two calls; only blame the app when the device still answers.
    [ "$(a shell echo up | tr -d '\r')" = "up" ] && break
    echo "RESULT: emulator went away about ${second}s after launch"
    kill "$logger" 2>/dev/null
    exit 1
  fi
  if [ "$second" = 10 ] || [ "$second" = 30 ]; then a exec-out screencap -p > "probe/launch-${second}s.png"; fi
done
echo "=== crash buffer ==="
a logcat -d -b crash
kill "$logger" 2>/dev/null
echo "=== app, runtime and native crash lines ==="
grep -E "AndroidRuntime|FATAL|DEBUG|libc|tombstone|RustStdoutStderr|panicked|ahdclient|Tauri|chromium|WebView" probe/launch-logcat.txt | tail -400
if [ -z "$pid" ]; then echo "RESULT: crashed or exited on launch"; exit 1; fi
echo "RESULT: running"
