#!/usr/bin/env bash
set -u

api="${1:-unknown}"
out='app/build/formal-diagnostics'
mkdir -p "$out"
report="$out/api-${api}-diagnostics.txt"
sdk_root="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-/usr/local/lib/android/sdk}}"
emulator="$sdk_root/emulator/emulator"

{
  printf 'Android Formal diagnostics for API %s\n' "$api"
  date -u '+captured_at=%Y-%m-%dT%H:%M:%SZ'
  uname -a
  id
  if [[ -e /dev/kvm ]]; then stat -c '/dev/kvm: type=%F mode=%a owner=%U group=%G' /dev/kvm; else echo '/dev/kvm: missing'; fi
  if [[ -r /dev/kvm && -w /dev/kvm ]]; then echo '/dev/kvm: readable+writable'; else echo '/dev/kvm: not readable+writable'; fi
  if [[ -x "$emulator" ]]; then
    timeout 10s "$emulator" -version 2>&1 || echo 'optional emulator version capture failed'
    timeout 10s "$emulator" -accel-check 2>&1 || echo 'optional accelerator capture failed'
  else
    echo "Android Emulator missing: $emulator"
  fi
  if command -v adb >/dev/null 2>&1; then
    timeout 10s adb devices -l 2>&1 || echo 'optional adb devices capture failed'
    timeout 10s adb get-state 2>&1 || echo 'optional adb state capture failed'
    timeout 10s adb shell getprop sys.boot_completed 2>&1 || echo 'optional boot-complete capture failed'
    timeout 10s adb shell getprop ro.build.version.sdk 2>&1 || echo 'optional API capture failed'
    timeout 20s adb logcat -d -t 3000 -v threadtime > "$out/api-${api}-logcat.txt" 2>&1 || echo 'optional logcat capture failed'
  else
    echo 'adb unavailable'
  fi
  if [[ -f "$out/connected-summary-api${api}.json" ]]; then cat "$out/connected-summary-api${api}.json"; fi
  find app/build/outputs/androidTest-results/connected -type f -name 'TEST-*.xml' -print 2>/dev/null || echo 'optional instrumentation XML listing failed'
} > "$report" 2>&1

printf 'Diagnostics written under %s (API %s).\n' "$out" "$api"
