#!/usr/bin/env bash
set -euo pipefail

mode="${1:-}"
sdk_root="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-/usr/local/lib/android/sdk}}"
emulator="$sdk_root/emulator/emulator"

case "$mode" in
  preflight)
    mkdir -p app/build/formal-diagnostics
    exec > >(tee app/build/formal-diagnostics/preflight.txt) 2>&1
    echo '=== GitHub-hosted Android Formal preflight ==='
    uname -a
    id
    if [[ ! -c /dev/kvm ]]; then echo 'ERROR: /dev/kvm is missing or is not a device' >&2; exit 1; fi
    stat -c '/dev/kvm: type=%F mode=%a owner=%U group=%G' /dev/kvm
    [[ -r /dev/kvm && -w /dev/kvm ]] || { echo 'ERROR: runner user cannot read and write /dev/kvm' >&2; exit 1; }
    python3 - <<'PY'
from pathlib import Path
cpuinfo=Path('/proc/cpuinfo').read_text(errors='replace')
flags=set()
for line in cpuinfo.splitlines():
    if line.startswith(('flags:', 'Features:')):
        flags.update(line.split(':',1)[1].split())
        break
virt=sorted(flags & {'vmx','svm'})
print('CPU virtualization flags:', ','.join(virt) if virt else 'none')
if not virt:
    print('Host CPU flags are not exposed inside this hosted runner VM; KVM device access and emulator -accel-check are the runtime capability checks.')
PY
    [[ -x "$emulator" ]] || { echo "ERROR: Android Emulator missing at $emulator" >&2; exit 1; }
    "$emulator" -version
    accel_output="$("$emulator" -accel-check 2>&1)" || { printf '%s\n' "$accel_output"; echo 'ERROR: emulator -accel-check failed' >&2; exit 1; }
    printf '%s\n' "$accel_output"
    grep -Eiq 'KVM.*(installed and usable|usable)|accel: 0' <<<"$accel_output" || { echo 'ERROR: Android Emulator did not confirm usable KVM acceleration' >&2; exit 1; }
    echo 'KVM hardware acceleration: usable'
    ;;
  test)
    mkdir -p app/build/formal-diagnostics
    adb wait-for-device
    booted=0
    for _ in $(seq 1 120); do
      state="$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')"
      if [[ "$state" == '1' ]]; then booted=1; break; fi
      sleep 1
    done
    [[ "$booted" == 1 ]] || { echo 'ERROR: sys.boot_completed did not reach 1 after adb connected' >&2; adb devices -l; exit 1; }
    echo 'adb state:'; adb get-state
    echo "sys.boot_completed=$state"
    adb shell getprop ro.build.version.sdk

    set +e
    ./gradlew --no-daemon --no-parallel :app:connectedDebugAndroidTest
    gradle_status=$?
    set -e

    python3 - "$gradle_status" <<'PY'
import glob,json,pathlib,sys,xml.etree.ElementTree as ET
status=int(sys.argv[1])
paths=sorted(glob.glob('app/build/outputs/androidTest-results/connected/**/TEST-*.xml',recursive=True))
tests=failures=errors=skipped=0
for path in paths:
    root=ET.parse(path).getroot()
    tests+=int(root.get('tests',0))
    failures+=int(root.get('failures',0))
    errors+=int(root.get('errors',0))
    skipped+=int(root.get('skipped',0))
summary={'test_xml_files':paths,'tests':tests,'failures':failures,'errors':errors,'skipped':skipped,'gradle_exit_code':status}
out=pathlib.Path('app/build/formal-diagnostics/test-summary.json')
out.parent.mkdir(parents=True,exist_ok=True)
out.write_text(json.dumps(summary,indent=2)+'\n')
print(f"Instrumentation results: tests={tests} failures={failures} errors={errors} skipped={skipped} gradle_exit_code={status}")
if status or tests < 1 or failures or errors or tests == skipped:
    raise SystemExit('Instrumentation did not execute and pass at least one test')
PY
    ;;
  *)
    echo "Usage: $0 {preflight|test}" >&2
    exit 2
    ;;
esac
