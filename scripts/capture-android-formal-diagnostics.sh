#!/usr/bin/env bash
set -u

api="${1:-unknown}"
out="app/build/formal-diagnostics"
mkdir -p "$out"
report="$out/api-${api}-diagnostics.txt"
sdk_root="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-/usr/local/lib/android/sdk}}"
emulator="$sdk_root/emulator/emulator"

{
  echo "Android Formal diagnostics for API $api"
  date -u '+captured_at=%Y-%m-%dT%H:%M:%SZ'
  uname -a
  id
  if [[ -e /dev/kvm ]]; then stat -c '/dev/kvm: type=%F mode=%a owner=%U group=%G' /dev/kvm; else echo '/dev/kvm: missing'; fi
  if [[ -r /dev/kvm && -w /dev/kvm ]]; then echo '/dev/kvm: readable+writable'; else echo '/dev/kvm: not readable+writable'; fi
  python3 - <<'PY'
from pathlib import Path
flags=set()
for line in Path('/proc/cpuinfo').read_text(errors='replace').splitlines():
    if line.startswith(('flags:', 'Features:')):
        flags.update(line.split(':',1)[1].split()); break
print('CPU virtualization flags:', ','.join(sorted(flags & {'vmx','svm'})) or 'none')
PY
  if [[ -x "$emulator" ]]; then timeout 10s "$emulator" -version 2>&1; timeout 10s "$emulator" -accel-check 2>&1; else echo "Android Emulator missing: $emulator"; fi
  if command -v adb >/dev/null 2>&1; then
    timeout 10s adb devices -l 2>&1 || echo 'adb devices command failed or timed out'
    timeout 10s adb get-state 2>&1 || echo 'adb get-state failed or timed out'
    timeout 10s adb shell getprop sys.boot_completed 2>&1 || echo 'sys.boot_completed unavailable or timed out'
    timeout 10s adb shell getprop ro.build.version.sdk 2>&1 || echo 'Android API level unavailable or timed out'
    timeout 20s adb logcat -d -t 3000 -v threadtime > "$out/api-${api}-logcat.txt" 2>&1 || echo 'adb logcat failed or timed out; see the Formal workflow step log'
  else
    echo 'adb unavailable'
  fi
  if [[ -f app/build/formal-diagnostics/test-summary.json ]]; then cat app/build/formal-diagnostics/test-summary.json; fi
  for f in app/build/outputs/androidTest-results/connected/**/TEST-*.xml; do
    [[ -f "$f" ]] && echo "Test XML: $f"
  done
} > "$report" 2>&1 || true

echo "Diagnostics written under $out (API $api)."
