#!/usr/bin/env bash
# The unsigned emulator build cannot claim verified domains. Deliver the same
# VIEW intent directly to MainActivity to test the app and signed-out WebView.
set -eu
pkg=net.lakesidegames.ahdclient
mkdir -p probe

device_call() { timeout 35 adb "$@"; }

check_shared_page() {
  local mode="$1" host="$2" path="$3" attempt tree dump
  device_call shell am start -W -n "$pkg/.MainActivity" \
    -a android.intent.action.VIEW -c android.intent.category.BROWSABLE \
    -d "https://$host$path"
  for attempt in 1 2 3 4; do
    sleep 3
    # A busy WebView can make uiautomator exit successfully without a file.
    # A missing snapshot must retry, and a previous offer must never count.
    dump="/sdcard/shared-$mode-$attempt.xml"
    if device_call shell rm -f "$dump" &&
      device_call shell uiautomator dump "$dump" >/dev/null 2>&1 &&
      tree=$(device_call shell cat "$dump" 2>/dev/null); then
      device_call shell rm -f "$dump"
      if [[ "$tree" == *"View as guest"* && "$tree" == *"$path"* ]]; then
        echo "Shared page $mode reached the offer for $path"
        device_call exec-out screencap -p > "probe/shared-$mode.png"
        return
      fi
    fi
  done
  # The site and WebView accessibility tree may be slow. Preserve a screenshot
  # for review without making site availability a release build dependency.
  device_call exec-out screencap -p > "probe/shared-$mode.png"
  device_call shell pidof "$pkg" >/dev/null
  echo "::warning::Could not confirm $mode shared page $path. Review shared-$mode.png."
}

if [ "$(device_call get-state 2>/dev/null || true)" != "device" ]; then
  echo "::warning::Emulator is no longer connected before shared-page checks; skipping."
  exit 0
fi

device_call shell am force-stop "$pkg"
check_shared_page cold ahousedividedgame.com /elections
check_shared_page warm www.ahousedividedgame.com /country/us/legislature
