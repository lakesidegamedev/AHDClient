#!/usr/bin/env bash
set -euo pipefail

app=$1
bundle=${2:-net.lakesidegames.ahdclient}
out=iphone-mobile-design
mkdir -p "$out"
device=$(xcrun simctl list devices available --json | python3 -c '
import json
import sys

devices = [d for runtime, entries in json.load(sys.stdin)["devices"].items()
           if "iOS" in runtime for d in entries if d["name"].startswith("iPhone")]
phone = next((d for d in devices if d["name"] in ("iPhone 17", "iPhone 16")), None)
print((phone or devices[0])["udid"])
')

xcrun simctl boot "$device" || test "$(xcrun simctl getenv "$device" HOME)" != ""
xcrun simctl bootstatus "$device" -b
xcrun simctl ui "$device" appearance dark
xcrun simctl status_bar "$device" override --time "9:41" --dataNetwork wifi --wifiMode active --wifiBars 3 --cellularMode active --cellularBars 4 --batteryState unplugged --batteryLevel 100
xcrun simctl install "$device" "$app"

capture() {
  local name=$1
  shift
  xcrun simctl terminate "$device" "$bundle" 2>/dev/null || true
  xcrun simctl launch "$device" "$bundle" "$@"
  sleep 12
  xcrun simctl io "$device" screenshot "$out/$name.png"
}

capture home -AHDDockPreview signedout
capture briefing -AHDDockPreview briefing
capture ask -AHDAskPreview signedout
capture guest-more -AHDDockPreview guestmore
capture more -AHDDockPreview more
capture settings -AHDDockPreview settings
capture state-menu -AHDDockPreview sheet
