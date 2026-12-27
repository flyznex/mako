#!/bin/sh
# Usage: scripts/perf.sh measure [label] | record <label> | smoke
# Env: RUNS (10), BG_SECS (5),
#      METRICS (subset of "cold resume scroll wscroll type wtype bg pss"; skipped cells print "-";
#               the w* variants measure an already-running launcher, which is how a HOME app actually lives),
#      TYPE_PAUSE (0; seconds between keys, above 0.3 so the search debounce fires and results render),
#      COMPILE (0; 1 installs the packaged baseline profile and compiles with it, as an idle device would)
set -eu

SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
if [ -z "$SDK" ]; then
  for d in "$HOME/Android/Sdk" "$HOME/android-sdk" "$HOME/Library/Android/sdk"; do
    if [ -d "$d" ]; then SDK="$d"; break; fi
  done
fi
ADB="$SDK/platform-tools/adb"
EMU="$SDK/emulator/emulator"
[ -x "$ADB" ] || { echo "adb not found at '$ADB'; set ANDROID_SDK_ROOT" >&2; exit 2; }
AVD="${AVD:-Pixel_4a_API_34}"
PKG=io.github.flyznex.mako
ACT=com.rama.mako.activities.MainActivity
RUNS="${RUNS:-10}"
BG_SECS="${BG_SECS:-5}"
TYPE_PAUSE="${TYPE_PAUSE:-0}"
COMPILE="${COMPILE:-0}"
METRICS="${METRICS:-cold resume scroll wscroll type wtype bg pss}"
RESULTS=docs/superpowers/perf/results.md

a() { "$ADB" shell "$@" | tr -d '\r'; }

median() {
  sort -n | awk '{v[NR]=$1} END{ if (NR==0) {print "NA"; exit} print (NR%2) ? v[(NR+1)/2] : (v[NR/2]+v[NR/2+1])/2 }'
}

apk_path() { ls app/build/outputs/apk/release/*.apk | head -1; }

ANIM_KEYS="window_animation_scale transition_animation_scale animator_duration_scale"
ANIM_SAVED=""

# Animations are turned off to measure, but on a real phone that is the user's setting,
# not ours: remember it and hand it back however the run ends.
disable_animations() {
  for s in $ANIM_KEYS; do
    v=$(a settings get global "$s")
    case "$v" in null | "") v=1 ;; esac
    ANIM_SAVED="$ANIM_SAVED$s=$v "
  done
  # INT/TERM must stop the run, not just restore and keep measuring; the second
  # restore from the EXIT trap is a no-op because the first one clears ANIM_SAVED.
  trap restore_animations EXIT
  trap 'restore_animations; exit 130' INT TERM
  for s in $ANIM_KEYS; do a settings put global "$s" 0; done
}

restore_animations() {
  [ -n "$ANIM_SAVED" ] || return 0
  for kv in $ANIM_SAVED; do
    a settings put global "${kv%%=*}" "${kv#*=}" || true
  done
  ANIM_SAVED=""
}

# Gesture coordinates follow the screen instead of the AVD. The percentages reproduce the
# old hardcoded 540/1800/600 on the 1080x2340 Pixel 4a, so recorded rows stay comparable.
detect_screen() {
  size=$(a wm size | awk -F': *' '/Override size/ {o=$2} /Physical size/ {p=$2} END {print (o != "" ? o : p)}')
  SW=${size%%x*}
  SH=${size##*x}
  case "$SW$SH" in *[!0-9]* | "") echo "cannot parse screen size from 'wm size': '$size'" >&2; exit 2 ;; esac
  SX=$((SW / 2))
  SY_LOW=$((SH * 77 / 100))
  SY_HIGH=$((SH * 26 / 100))
}

# Boots the AVD only when nothing is attached; a plugged-in phone is used as-is.
ensure_emulator() {
  if ! "$ADB" get-state >/dev/null 2>&1; then
    "$EMU" -avd "$AVD" -no-snapshot-save -no-audio -no-boot-anim >/dev/null 2>&1 &
    "$ADB" wait-for-device
  fi
  until [ "$(a getprop sys.boot_completed)" = 1 ]; do sleep 2; done
  disable_animations
  detect_screen
}

install_release() {
  sh ./gradlew :app:assembleRelease -q
  "$ADB" install -r "$(apk_path)" >/dev/null
  if [ "$COMPILE" = 1 ]; then
    a cmd package compile --reset "$PKG" | grep -q Success || { echo "compile reset failed" >&2; exit 1; }
    a am broadcast -a androidx.profileinstaller.action.INSTALL_PROFILE \
      "$PKG/androidx.profileinstaller.ProfileInstallReceiver" | grep -q 'result=1' || { echo "profile install failed" >&2; exit 1; }
    sleep 2
    a cmd package compile -m speed-profile -f "$PKG" | grep -q Success || { echo "profile compile failed" >&2; exit 1; }
  fi
}

cold_start() {
  i=0
  while [ "$i" -lt "$RUNS" ]; do
    a am force-stop "$PKG"
    a am start -W -n "$PKG/$ACT" | awk '/TotalTime/{print $2}'
    i=$((i + 1))
    sleep 1
  done | median
}

# TotalTime (ms) to bring an already-running launcher back to the front. The process is
# started once and then kept alive across runs: a HOME app is resident, so this -- not
# cold_start -- is the path a user actually pays for, every time they press Home.
resume_ms() {
  a am force-stop "$PKG"
  a am start -W -n "$PKG/$ACT" >/dev/null
  sleep 2
  i=0
  while [ "$i" -lt "$RUNS" ]; do
    a monkey -p com.android.settings -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1
    sleep 2
    a am start -W -n "$PKG/$ACT" | awk '/TotalTime/{print $2}'
    i=$((i + 1))
    sleep 1
  done | median
}

# Swipe up until the IME is shown: the first swipe(s) only scroll the list, the one
# that starts at the list bottom focuses search (needs MainActivity swipe-up + search enabled).
focus_search() {
  n=0
  until a dumpsys input_method | grep -q 'mInputShown=true'; do
    # Giving up quietly would leave `type` measuring an unfocused screen and reporting it
    # as a result, so a screen the swipes cannot reach has to be an error.
    [ "$n" -lt 5 ] || {
      echo "focus_search: no IME after 5 swipes at x=$SX ($SY_LOW -> $SY_HIGH); is search enabled?" >&2
      exit 2
    }
    a input swipe "$SX" "$SY_LOW" "$SX" "$SY_HIGH" 150
    sleep 1
    n=$((n + 1))
  done
}

# $1 = scroll | type ; one pass of the gesture the metric measures
interact() {
  n=0
  if [ "$1" = scroll ]; then
    while [ "$n" -lt 5 ]; do
      a input swipe "$SX" "$SY_LOW" "$SX" "$SY_HIGH" 150
      a input swipe "$SX" "$SY_HIGH" "$SX" "$SY_LOW" 150
      n=$((n + 1))
    done
  else
    while [ "$n" -lt 8 ]; do
      a input text a
      sleep "$TYPE_PAUSE"
      a input keyevent KEYCODE_DEL
      sleep "$TYPE_PAUSE"
      n=$((n + 1))
    done
  fi
}

# $1 = scroll | type ; $2 = 1 to measure a warm launcher ; prints "<jank%> <p90> <p95>" (medians)
gfx() {
  mode=$1
  warm=${2:-0}
  tmp="${TMPDIR:-/tmp}/mako-gfx.$$"
  : > "$tmp"

  # Warm: start once and burn an unmeasured pass, so the icon cache, the prepared search
  # text and the theme palette are populated the way they are on a resident launcher.
  if [ "$warm" = 1 ]; then
    a am force-stop "$PKG"
    a am start -W -n "$PKG/$ACT" >/dev/null
    sleep 1
    if [ "$mode" = type ]; then focus_search; fi
    interact "$mode"
  fi

  i=0
  while [ "$i" -lt "$RUNS" ]; do
    if [ "$warm" = 0 ]; then
      a am force-stop "$PKG"
      a am start -W -n "$PKG/$ACT" >/dev/null
      sleep 1
      # type needs the search field focused; scroll must NOT open the keyboard (swipes would hit it)
      if [ "$mode" = type ]; then focus_search; fi
    fi
    a dumpsys gfxinfo "$PKG" reset >/dev/null
    interact "$mode"
    a dumpsys gfxinfo "$PKG" | awk '
      /Janky frames:/ { gsub(/[()%]/, "", $4); j = $4 }
      /90th percentile:/ { gsub(/ms/, "", $3); p90 = $3 }
      /95th percentile:/ { gsub(/ms/, "", $3); p95 = $3 }
      END { print j, p90, p95 }' >> "$tmp"
    i=$((i + 1))
  done
  for col in 1 2 3; do awk -v c="$col" '{print $c}' "$tmp" | median; done | tr '\n' ' '
  rm -f "$tmp"
}

sched_ns() { a "cat /proc/$1/task/*/schedstat" | awk '{s += $1} END{print s}'; }

# CPU time (microseconds) the covered launcher burns in BG_SECS
bg_cpu_us() {
  i=0
  while [ "$i" -lt "$RUNS" ]; do
    a am force-stop "$PKG"
    a am start -W -n "$PKG/$ACT" >/dev/null
    sleep 2
    a monkey -p com.android.settings -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1
    sleep 2
    pid=$(a pidof "$PKG")
    t0=$(sched_ns "$pid")
    sleep "$BG_SECS"
    t1=$(sched_ns "$pid")
    echo $(((t1 - t0) / 1000))
    i=$((i + 1))
  done | median
}

pss_kb() {
  i=0
  while [ "$i" -lt "$RUNS" ]; do
    a am force-stop "$PKG"
    a am start -W -n "$PKG/$ACT" >/dev/null
    sleep 3
    a dumpsys meminfo "$PKG" | awk '/TOTAL PSS:/{print $3; exit} /^ *TOTAL +[0-9]/{print $2; exit}'
    i=$((i + 1))
  done | median
}

row() {
  label=$1
  want() { case " $METRICS " in *" $1 "*) return 0 ;; *) return 1 ;; esac; }
  cold=-; res=-; sc="- - -"; wsc="- - -"; ty="- - -"; wty="- - -"; bg=-; pss=-
  want cold && cold=$(cold_start)
  want resume && res=$(resume_ms)
  want scroll && sc=$(gfx scroll)
  want wscroll && wsc=$(gfx scroll 1)
  want type && ty=$(gfx type)
  want wtype && wty=$(gfx type 1)
  want bg && bg=$(bg_cpu_us)
  want pss && pss=$(pss_kb)
  size=$(wc -c < "$(apk_path)" | tr -d ' ')
  # New columns are appended, never inserted: rows recorded before the warm metrics existed
  # keep every one of their cells under the right header.
  echo "| $label | $cold | $(echo $sc | sed 's/ / | /g') | $(echo $ty | sed 's/ / | /g') | $bg | $pss | $size | $res | $(echo $wsc | sed 's/ / | /g') | $(echo $wty | sed 's/ / | /g') |"
}

smoke() {
  ensure_emulator
  a am force-stop "$PKG"
  a am start -W -n "$PKG/$ACT" >/dev/null
  sleep 1
  focus_search
  a input text "${SMOKE_QUERY:-camer}"
  sleep 2
  if a dumpsys activity activities | grep -E 'ResumedActivity' | grep -q "${SMOKE_PKG:-com.android.camera2}"; then
    echo "SMOKE PASS"
  else
    echo "SMOKE FAIL"
    exit 1
  fi
}

case "${1:-}" in
  measure)
    ensure_emulator; install_release; row "${2:-adhoc}" ;;
  record)
    [ -n "${2:-}" ] || { echo "usage: $0 record <label>" >&2; exit 2; }
    ensure_emulator; install_release
    mkdir -p "$(dirname "$RESULTS")"
    if [ ! -f "$RESULTS" ]; then
      printf '%s\n' \
        "| label | cold ms | scroll jank % | scroll p90 | scroll p95 | type jank % | type p90 | type p95 | bg cpu us/${BG_SECS}s | PSS KB | APK bytes | resume ms | warm scroll jank % | warm scroll p90 | warm scroll p95 | warm type jank % | warm type p90 | warm type p95 |" \
        "|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|" > "$RESULTS"
    fi
    r=$(row "$2")
    echo "$r" | tee -a "$RESULTS" ;;
  smoke) smoke ;;
  *) echo "usage: $0 measure [label] | record <label> | smoke" >&2; exit 2 ;;
esac
