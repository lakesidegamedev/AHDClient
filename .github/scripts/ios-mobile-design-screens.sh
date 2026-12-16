#!/usr/bin/env bash
set -euo pipefail

app=$1
bundle=${2:-net.lakesidegames.ahdclient}
phase=${3:-all}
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

if [ "$phase" = boot ]; then
  nohup xcrun simctl boot "$device" </dev/null >"${RUNNER_TEMP:-/tmp}/ahd-simulator-boot.log" 2>&1 &
  exit 0
fi

if [ "$phase" != menus ]; then
  xcrun simctl bootstatus "$device" -b
  xcrun simctl install "$device" "$app"
fi

capture() {
  local name=$1
  shift
  xcrun simctl terminate "$device" "$bundle" 2>/dev/null || true
  xcrun simctl launch "$device" "$bundle" "$@"
  sleep 12
  xcrun simctl io "$device" screenshot "$out/$name.png"
}

if [ "$phase" != menus ]; then
  capture home -AHDDockPreview signedout
fi
if [ "$phase" = home ]; then
  exit 0
fi
capture briefing -AHDDockPreview briefing
capture ask -AHDAskPreview signedout
capture guest-more -AHDDockPreview guestmore
capture more -AHDDockPreview more
capture settings -AHDDockPreview settings
capture state-menu -AHDDockPreview sheet
