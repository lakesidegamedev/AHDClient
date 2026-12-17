#!/usr/bin/env bash
# Screenshot and probe the native dock. The preview link
# (ahdclient://dock?preview=collapsed|expanded|state|more|signedout|launcher|alerts|reminder) draws the dock with canned
# figures and no network, so every run shows the same thing. The link only exists in the
# unsigned pull request build (BuildConfig.DOCK_PREVIEW); a store build ignores it. Then drive it the
# way a player would (drag up, Back, tap the strip) and read the accessibility
# tree to check what is on screen. Prints DOCK lines for the log; never fails
# the job: screenshots and probes are evidence, not a gate. Writes to probe/.
set -u
pkg=net.lakesidegames.ahdclient
mkdir -p probe
a() { timeout 40 adb "$@"; }
shot() { a exec-out screencap -p > "probe/dock-$1.png"; }

size=$(a shell wm size | sed -n 's/.*: *\([0-9]*x[0-9]*\).*/\1/p' | tail -1)
width=${size%x*}; height=${size#*x}
width=${width:-1080}; height=${height:-2400}

dump() {
  a shell uiautomator dump /sdcard/dock-ui.xml >/dev/null 2>&1
  a shell cat /sdcard/dock-ui.xml > probe/dock-ui.xml 2>/dev/null
}

# has "<prefix>": is a node with that content description on screen?
has() {
  python3 - "$1" <<'PY'
import re, sys
xml = open("probe/dock-ui.xml", encoding="utf-8", errors="ignore").read()
sys.exit(0 if any(f'content-desc="{sys.argv[1]}' in n for n in re.findall(r"<node [^>]*>", xml)) else 1)
PY
}

# center_exact "<description>": the same for a node whose whole description matches (a tab, not a row that starts with its name).
center_exact() {
  python3 - "$1" <<'PY'
import re, sys
xml = open("probe/dock-ui.xml", encoding="utf-8", errors="ignore").read()
for n in re.findall(r"<node [^>]*>", xml):
    if f'content-desc="{sys.argv[1]}"' in n:
        m = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', n)
        if m:
            x1, y1, x2, y2 = map(int, m.groups())
            print((x1 + x2) // 2, (y1 + y2) // 2)
            break
PY
}

# center "<prefix>": print the x y centre of the first node whose description starts so.
center() {
  python3 - "$1" <<'PY'
import re, sys
xml = open("probe/dock-ui.xml", encoding="utf-8", errors="ignore").read()
for n in re.findall(r"<node [^>]*>", xml):
    if f'content-desc="{sys.argv[1]}' in n:
        m = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', n)
        if m:
            x1, y1, x2, y2 = map(int, m.groups())
            print((x1 + x2) // 2, (y1 + y2) // 2)
            break
PY
}

check() {
  if "${@:2}"; then echo "DOCK ok: $1"; else echo "DOCK FAILED: $1"; fi
}
absent() { ! has "$1"; }

preview() {
  a shell am start -W -n "$pkg/.MainActivity" -a android.intent.action.VIEW -d "ahdclient://dock?preview=$1" >/dev/null
  # The preview puts the dock over a placeholder game page (or the launcher), which takes a moment.
  sleep 6
}

# The Ask screenshots leave their sheet open over the app: close it, then
# bring the app back (it may have exited on the second Back; this relaunches it).
a shell input keyevent 4; sleep 2
a shell input keyevent 4; sleep 2
a shell am start -W -n "$pkg/.MainActivity" >/dev/null
sleep 12
# The sign-in walk can leave the keyboard up; it rightly hides the dock.
if a shell dumpsys input_method 2>/dev/null | grep -q "mInputShown=true"; then
  a shell input keyevent 4
  sleep 2
fi
a shell cmd uimode night yes >/dev/null 2>&1
sleep 2

preview collapsed
shot 1-collapsed
dump
for tab in Company "New York" "United States" Actions "More, 3 unread" "Status. Next turn"; do check "collapsed shows '$tab'" has "$tab"; done
check "collapsed hides the sheet rows" absent "Campaign funds"

# Drag the dock up the way a thumb would. It starts on the status strip, clear
# of the system gesture zone along the bottom edge (a swipe from there goes Home).
read -r gx gy < <(center "Status.") || true
a shell input swipe "$((width / 2))" "${gy:-$((height - 120))}" "$((width / 2))" "$((height * 35 / 100))" 350
sleep 2
shot 2-dragged-open
dump
check "drag up opens the status sheet" has "Campaign funds"
check "sheet lists corporate cash" has "Corporate cash"
check "sheet lists the inbox" has "Notifications, 3 unread"

# Back closes the sheet before leaving the app.
a shell input keyevent 4
sleep 2
dump
check "Back closes the sheet" absent "Campaign funds"
check "Back kept the app open" has "New York"

# Tap the strip to open, tap it again to close.
read -r x y < <(center "Status.") || true
if [ -n "${x:-}" ]; then
  a shell input tap "$x" "$y"; sleep 2
  shot 3-tapped-open
  dump
  check "tapping the strip opens the sheet" has "Campaign funds"
  read -r x y < <(center "Status.") || true
  [ -n "${x:-}" ] && a shell input tap "$x" "$y"; sleep 2
  dump
  check "tapping the strip again closes it" absent "Campaign funds"
else
  echo "DOCK FAILED: no strip to tap"
fi

# A menu tab opens its own sheet from the same surface; tapping it again closes it.
dump
read -r x y < <(center_exact "New York") || true
if [ -n "${x:-}" ]; then
  a shell input tap "$x" "$y"; sleep 2
  shot 4-state-sheet
  dump
  check "State tab opens its menu" has "State economy"
  check "State menu lists elections" has "Elections"
  read -r x y < <(center_exact "New York") || true
  [ -n "${x:-}" ] && a shell input tap "$x" "$y"; sleep 2
  dump
  check "State tab again closes its menu" absent "State economy"
else
  echo "DOCK FAILED: no State tab to tap"
fi

# The More sheet: the app's own rows first.
preview more
shot 5-more-sheet
dump
for row in Briefing "Inbox, 3 unread" Ask "Game settings" "App settings" "Phone alerts"; do check "More lists '$row'" has "$row"; done
check "More lists the Inbox once (the game's Notifications row is dropped)" absent "Notifications ("
a shell input keyevent 4
sleep 2
dump
check "Back closes the More sheet" absent "App settings"

# The one-time alerts question, as a bottom sheet over the dock. Back closes it without changing anything.
preview alerts
shot 14-alerts-sheet
dump
has_text() { grep -q "text=\"$1\"" probe/dock-ui.xml; }
check "alerts sheet shows its title" has_text "Get alerts for votes, offers and attacks?"
check "alerts sheet shows Turn on alerts" has_text "Turn on alerts"
check "alerts sheet shows Not now" has_text "Not now"
a shell input keyevent 4
sleep 2
dump
check "Back closes the alerts sheet" absent "Get alerts for votes"

# The manager sheet with the turn reminder switch (on in the preview, buttons inert).
preview reminder
shot 18-turn-reminder
dump
check "reminder sheet shows the switch label" has "Remind me when a new turn starts"
check "reminder sheet shows Turn off alerts" has "Turn off alerts"
a shell input keyevent 4
sleep 2
dump
check "Back closes the reminder sheet" absent "Remind me when a new turn starts"

# Signed out or an older game: Game, Briefing, Ask, More and no status.
preview signedout
shot 6-signed-out
dump
for tab in Game Briefing Ask More; do check "signed-out dock shows '$tab'" has "$tab"; done
check "signed-out dock hides the game's tabs" absent "Company"
check "signed-out dock hides the status strip" absent "Status."

# The launcher screen: the dock stays, the status strip does not.
preview light
shot more-light-game-dark-phone
preview launcher
shot 12-launcher
dump
check "launcher dock keeps the tabs" has "Company"
check "launcher dock hides the status strip" absent "Status."

# The finished look, dark and light system themes.
preview expanded
shot 7-expanded-dark
a shell cmd uimode night no >/dev/null 2>&1
sleep 3
preview expanded
shot 8-expanded-light
preview collapsed
shot 9-collapsed-light
dump
check "light theme keeps the dock" has "New York"

# Largest font scale: nothing should clip or overlap.
a shell settings put system font_scale 1.6
sleep 2
preview collapsed
shot 10-collapsed-large-font
preview more
shot 11-more-large-font
a shell settings put system font_scale 1.0
a shell cmd uimode night no >/dev/null 2>&1
# Landscape: under 480 dp tall the status strip goes and the turn timer leads the More sheet.
a shell settings put system accelerometer_rotation 0
a shell settings put system user_rotation 1
sleep 3
preview collapsed
shot 16-landscape-collapsed
dump
check "landscape dock keeps the tabs" has "Company"
check "landscape dock hides the status strip" absent "Status."
preview more
shot 17-landscape-more
dump
check "landscape More leads with the next turn" has "Next turn"
a shell settings put system user_rotation 0
a shell settings put system accelerometer_rotation 1
sleep 3
# The widget picker samples, normal and large font (what a player sees under Widgets).
a shell am start -W -n "$pkg/.MainActivity" -a android.intent.action.VIEW -d "ahdclient://widgets" >/dev/null
sleep 4
shot 14-widgets
a shell settings put system font_scale 1.3
sleep 2
a shell am start -W -n "$pkg/.MainActivity" -a android.intent.action.VIEW -d "ahdclient://widgets" >/dev/null
sleep 4
shot 15-widgets-large-font
a shell settings put system font_scale 1.0
a shell input keyevent 4; sleep 2
# No connection: opening a game page shows the cannot-reach screen over the page, dock still there.
a shell svc wifi disable >/dev/null 2>&1
a shell svc data disable >/dev/null 2>&1
sleep 3
a shell am start -W -n "$pkg/.MainActivity" -a android.intent.action.VIEW -d "ahdclient://page/notifications" >/dev/null
sleep 8
shot 13-offline
dump
check "offline shows the cannot-reach title" has_text "Cannot reach the game"
check "offline shows Retry" has_text "Retry"
check "offline shows Back to launcher" has_text "Back to launcher"
a shell svc wifi enable >/dev/null 2>&1
a shell svc data enable >/dev/null 2>&1
sleep 6
# Crash and app log lines, so a lost emulator or a dock exception is visible next to the checks.
a logcat -d -v time -t 800 AndroidRuntime:E AHDClient:V '*:S' > probe/dock-logcat.txt 2>/dev/null || true
echo "Emulator state: $(a get-state 2>&1 | head -1)"
echo "Dock screenshots: $(ls probe/dock-*.png 2>/dev/null | tr '\n' ' ')"
exit 0
