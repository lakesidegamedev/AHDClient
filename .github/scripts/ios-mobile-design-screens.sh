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

if [ "$phase" != menus ] && [ "$phase" != menus-and-motion ]; then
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

capture_ready() {
  local name=$1
  shift
  local container marker
  container=$(xcrun simctl get_app_container "$device" "$bundle" data) || return
  [ -n "$container" ] || return 1
  marker="$container/Library/Caches/ahd-design-ready"
  xcrun simctl terminate "$device" "$bundle" 2>/dev/null || true
  rm -f "$marker"
  xcrun simctl launch "$device" "$bundle" "$@" || return
  for _ in {1..45}; do
    if [ -f "$marker" ]; then
      sleep 3
      xcrun simctl io "$device" screenshot "$out/$name.png"
      return
    fi
    sleep 2
  done
  printf 'The %s screen did not finish loading.\n' "$name" >&2
  return 1
}

if [ "$phase" = home ]; then
  capture_ready home -AHDDockPreview signedout
  exit 0
fi

capture_motion() {
  capture_ready loading -AHDDockPreview loading || return
  xcrun simctl io "$device" recordVideo --codec=h264 "$out/loading.mp4" &
  local recorder=$!
  sleep 6
  kill -INT "$recorder" || return
  wait "$recorder" || test -s "$out/loading.mp4"
}

if [ "$phase" = motion ]; then
  capture_motion
  exit 0
fi

if [ "$phase" = menus ] || [ "$phase" = recapture ] || [ "$phase" = menus-and-motion ]; then
  result=0
  capture_ready briefing -AHDDockPreview briefing || result=1
  capture_ready ask -AHDDockPreview signedout -AHDAskPreview signedout || result=1
  capture_ready settings -AHDDockPreview settings || result=1
  capture more -AHDDockPreview more || result=1
  if [ "$phase" != recapture ]; then
    capture state-menu -AHDDockPreview sheet || result=1
  fi
  if [ "$phase" = menus-and-motion ]; then
    capture_motion || result=1
  fi
  exit "$result"
fi

capture home -AHDDockPreview signedout
capture briefing -AHDDockPreview briefing
capture ask -AHDAskPreview signedout
capture guest-more -AHDDockPreview guestmore
capture more -AHDDockPreview more
capture settings -AHDDockPreview settings
capture state-menu -AHDDockPreview sheet
