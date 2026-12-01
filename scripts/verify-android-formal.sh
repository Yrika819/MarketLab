#!/usr/bin/env bash
set -euo pipefail

mode="${1:-}"
api="${2:-}"
sdk_root="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-/usr/local/lib/android/sdk}}"
emulator="$sdk_root/emulator/emulator"
diagnostics="app/build/formal-diagnostics"
app_id='com.yrika819.marketlab'
test_class='com.yrika819.marketlab.persistence.VirtualLedgerProcessRecoveryInstrumentedTest'
runner='com.yrika819.marketlab.test/androidx.test.runner.AndroidJUnitRunner'

fail() { printf 'ERROR: %s\n' "$*" >&2; exit 1; }
require_command() { command -v "$1" >/dev/null 2>&1 || fail "required command not found: $1"; }

case "$mode" in
  preflight)
    mkdir -p "$diagnostics"
    exec > >(tee "$diagnostics/preflight.txt") 2>&1
    for command in uname id stat python3 grep tee awk seq sleep timeout find mv cat tr sort rm git; do require_command "$command"; done
    printf '%s\n' '=== Android Formal KVM preflight ==='
    uname -a
    id
    [[ -c /dev/kvm ]] || fail '/dev/kvm missing or not a character device'
    stat -c '/dev/kvm: type=%F mode=%a owner=%U group=%G' /dev/kvm
    [[ -r /dev/kvm && -w /dev/kvm ]] || fail 'runner user lacks read/write access to /dev/kvm'
    python3 - <<'PY'
from pathlib import Path
flags=set()
for line in Path('/proc/cpuinfo').read_text(errors='replace').splitlines():
    if line.startswith(('flags:', 'Features:')):
        flags.update(line.split(':', 1)[1].split())
print('CPU virtualization:', ','.join(sorted(flags & {'vmx', 'svm'})) or 'not exposed by the hosted VM')
PY
    [[ -x "$emulator" ]] || fail "Android Emulator missing: $emulator"
    "$emulator" -version
    acceleration="$($emulator -accel-check 2>&1)" || { printf '%s\n' "$acceleration"; fail 'emulator -accel-check failed'; }
    printf '%s\n' "$acceleration"
    grep -Eiq 'KVM.*(installed and usable|usable)|accel: 0' <<<"$acceleration" || fail 'emulator did not confirm usable KVM acceleration'
    ;;
  test)
    [[ "$api" == 26 || "$api" == 36 ]] || fail 'test mode requires API 26 or 36'
    for command in adb python3 timeout grep tee awk sleep find ps tr sort rm cat mv seq git; do require_command "$command"; done
    mkdir -p "$diagnostics"
    run_id="gh-${GITHUB_RUN_ID:-local}-${GITHUB_RUN_ATTEMPT:-1}-api${api}-$(python3 -c 'import uuid; print(uuid.uuid4().hex[:12])')"
    serial="${ANDROID_SERIAL:-}"
    if [[ -z "$serial" ]]; then
      device_listing="$(adb devices 2>&1)" || fail "ADB communication failure while listing devices: $device_listing"
      mapfile -t devices < <(awk 'NR > 1 && $2 == "device" { print $1 }' <<<"$device_listing")
      if [[ "${#devices[@]}" -eq 0 ]]; then
        if awk 'NR > 1 && $2 == "offline" { found=1 } END { exit !found }' <<<"$device_listing"; then
          fail 'Emulator offline while selecting the Formal device'
        fi
        fail 'no online emulator found from adb devices'
      fi
      [[ "${#devices[@]}" -eq 1 ]] || fail "expected one online emulator, found ${#devices[@]}"
      serial="${devices[0]}"
    fi
    adb_cmd=(adb -s "$serial")
    initial_boot_id=''
    context="$diagnostics/run-context-api${api}.json"
    summary="$diagnostics/process-stages-api${api}.json"
    head_sha="${MARKETLAB_HEAD_SHA:-${GITHUB_SHA:-$(git rev-parse HEAD)}}"
    printf '{"testRunId":"%s","githubRunId":"%s","runAttempt":"%s","headSha":"%s","apiLevel":"%s","serial":"%s"}\n' \
      "$run_id" "${GITHUB_RUN_ID:-local}" "${GITHUB_RUN_ATTEMPT:-1}" "$head_sha" "$api" "$serial" > "$context"
    printf 'run=%s api=%s serial=%s\n' "$run_id" "$api" "$serial" | tee "$diagnostics/host-api${api}.txt"

    wait_online() {
      local attempt state boot observed_boot
      for attempt in $(seq 1 40); do
        if state="$("${adb_cmd[@]}" get-state 2>/dev/null)"; then :; else state=''; fi
        if [[ "$state" == device ]]; then
          boot="$("${adb_cmd[@]}" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')"
          if [[ "$boot" == 1 ]]; then
            local current_api
            current_api="$("${adb_cmd[@]}" shell getprop ro.build.version.sdk | tr -d '\r')"
            [[ "$current_api" == "$api" ]] || fail "emulator API mismatch: expected $api got $current_api"
            observed_boot="$("${adb_cmd[@]}" shell cat /proc/sys/kernel/random/boot_id | tr -d '\r')"
            [[ -n "$observed_boot" ]] || fail 'emulator boot identity is unavailable'
            if [[ -n "$initial_boot_id" && "$observed_boot" != "$initial_boot_id" ]]; then
              fail "emulator rebooted during this Formal run; old account evidence is invalid (before=$initial_boot_id after=$observed_boot)"
            fi
            initial_boot_id="$observed_boot"
            printf 'device_ready serial=%s state=device boot=1 api=%s bootId=%s\n' \
              "$serial" "$current_api" "$observed_boot" >> "$diagnostics/host-api${api}.txt"
            return 0
          fi
        fi
        sleep 2
      done
      if [[ -z "$state" ]]; then
        if device_listing="$(adb devices 2>&1)"; then :; else device_listing=''; fi
        if awk -v serial="$serial" '$1 == serial && $2 == "offline" { found=1 } END { exit !found }' <<<"$device_listing"; then state=offline; fi
      fi
      if ! "${adb_cmd[@]}" devices -l >&2; then printf 'Optional ADB device listing unavailable.\n' >&2; fi
      if [[ "$state" == offline ]]; then fail 'Emulator offline after bounded ADB wait'; fi
      if [[ -z "$state" ]]; then fail 'ADB communication failure after bounded wait'; fi
      fail "emulator boot timeout (adb state=$state)"
    }
    verify_packages() {
      "${adb_cmd[@]}" shell pm path "$app_id" | grep -q '^package:' || fail "target package is missing: $app_id"
      "${adb_cmd[@]}" shell pm list instrumentation > "$diagnostics/instrumentation-api${api}.txt"
      grep -Fq "$runner" "$diagnostics/instrumentation-api${api}.txt" || fail "instrumentation runner not registered: $runner"
      printf 'package_ready serial=%s target=%s instrumentation=%s\n' "$serial" "$app_id" "$runner" >> "$diagnostics/host-api${api}.txt"
    }
    wait_online
    printf 'serial=%s state=%s boot=%s api=%s\n' "$serial" "$("${adb_cmd[@]}" get-state)" \
      "$("${adb_cmd[@]}" shell getprop sys.boot_completed | tr -d '\r')" "$api" | tee -a "$diagnostics/host-api${api}.txt"

    rm -rf app/build/outputs/androidTest-results/connected app/build/reports/androidTests/connected
    set +e
    timeout --signal=TERM --kill-after=10s 35m ./gradlew --no-daemon --no-parallel :app:connectedDebugAndroidTest
    gradle_status=$?
    set -e
    mapfile -t xml_files < <(find app/build/outputs/androidTest-results/connected -type f -name 'TEST-*.xml' -print 2>/dev/null | sort)
    [[ "${#xml_files[@]}" -gt 0 ]] || fail "connected instrumentation XML missing (Gradle exit $gradle_status)"
    python3 scripts/formal_android_evidence.py summarize-xml "$diagnostics/connected-summary-api${api}.json" "${xml_files[@]}"
    [[ "$gradle_status" -eq 0 ]] || fail "connected instrumentation failed with exit $gradle_status"

    test_apk="$(find app/build/outputs/apk -type f -name '*androidTest*.apk' -print -quit)"
    [[ -f app/build/outputs/apk/debug/app-debug.apk && -n "$test_apk" ]] || fail 'debug or androidTest APK missing'
    "${adb_cmd[@]}" install -r app/build/outputs/apk/debug/app-debug.apk | tee -a "$diagnostics/host-api${api}.txt"
    "${adb_cmd[@]}" install -r "$test_apk" | tee -a "$diagnostics/host-api${api}.txt"
    verify_packages

    account() { printf 'formal-%s-%s' "$1" "$run_id"; }
    pull_marker() {
      local stage="$1" account_id="$2" output="$3"
      "${adb_cmd[@]}" exec-out run-as "$app_id" cat "files/marketlab-formal-${run_id}-${stage}.json" > "$output" || fail "missing/unreadable marker for stage $stage"
      python3 scripts/formal_android_evidence.py validate-marker "$output" "$run_id" "$api" "$stage" "$account_id" >/dev/null
    }
    append_stage() {
      python3 scripts/formal_android_evidence.py append-stage "$summary" "$context" "$1" "$2" --host-json '{"serial":"'"$serial"'"}'
    }
    run_stage() {
      local method="$1" argument_stage="$2" marker_stage="$3" expected_account="$4"
      local output="$diagnostics/stage-${argument_stage}-api${api}.txt" adb_state classification
      printf 'stage_start stage=%s method=%s\n' "$argument_stage" "$method" >> "$diagnostics/host-api${api}.txt"
      wait_online
      verify_packages
      "${adb_cmd[@]}" shell am force-stop "$app_id"
      set +e
      timeout --signal=TERM --kill-after=5s 180 "${adb_cmd[@]}" shell am instrument -w -r \
        -e class "$test_class#$method" -e marketlab_process_stage "$argument_stage" \
        -e marketlab_formal_run_id "$run_id" -e marketlab_api_level "$api" \
        -e marketlab_boot_id "$initial_boot_id" \
        -e marketlab_github_run_id "${GITHUB_RUN_ID:-local}" -e marketlab_run_attempt "${GITHUB_RUN_ATTEMPT:-1}" -e marketlab_head_sha "$head_sha" \
        "$runner" > "$output" 2>&1
      local status=$?
      set -e
      if adb_state="$("${adb_cmd[@]}" get-state 2>/dev/null)"; then :; else adb_state=''; fi
      classification="$(python3 scripts/formal_android_evidence.py classify-stage "$adb_state" "$status" "$output")"
      printf 'instrumentation_exit stage=%s status=%s adb_state=%s classification=%s\n' \
        "$argument_stage" "$status" "${adb_state:-unknown}" "$classification" >> "$diagnostics/host-api${api}.txt"
      [[ "$classification" == instrumentation_success ]] || fail "instrumentation stage $argument_stage classified as $classification (exit $status; adb state=${adb_state:-unknown})"
      wait_online
      verify_packages
      local marker="$diagnostics/marker-${marker_stage}-api${api}.json"
      pull_marker "$marker_stage" "$expected_account" "$marker"
      append_stage "$marker" PASS
      printf 'stage_complete stage=%s marker=%s pid=%s revision=%s sequence=%s\n' \
        "$argument_stage" "$marker_stage" "$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["pid"])' "$marker")" \
        "$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["commitRevision"])' "$marker")" \
        "$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["inputSequence"])' "$marker")" >> "$diagnostics/host-api${api}.txt"
    }
    capture_interruption_diagnostics() {
      local label="$1" output status
      output="$diagnostics/${label}-logcat-api${api}.txt"
      if timeout 10s "${adb_cmd[@]}" logcat -d -v threadtime > "$output" 2>&1; then
        :
      else
        status=$?
        printf 'logcat capture failed with exit %s\n' "$status" >> "$output"
      fi
      output="$diagnostics/${label}-ps-api${api}.txt"
      if timeout 5s "${adb_cmd[@]}" shell ps -A > "$output" 2>&1; then
        :
      else
        status=$?
        printf 'process-list capture failed with exit %s\n' "$status" >> "$output"
      fi
    }
    process_is_running() {
      local pid="$1" label="$2" output status process_list
      output="$diagnostics/process-list-${label}-api${api}.txt"
      if process_list="$(timeout 5s "${adb_cmd[@]}" shell ps -A)"; then
        :
      else
        fail "ADB failed while reading process list at $label"
      fi
      printf '%s\n' "$process_list" > "$output"
      if python3 scripts/formal_android_evidence.py process-present "$pid" "$output" >/dev/null; then
        return 0
      else
        status=$?
        [[ "$status" -eq 1 ]] || fail "could not parse Android PID column at $label (exit $status)"
        return 1
      fi
    }
    run_stage prepareProcessDeathSnapshot prepare prepare "$(account portfolio)"
    run_stage restoreAfterProcessDeathAndResumeSyntheticSession restart restart-completed "$(account portfolio)"
    run_stage prepareInterruptedRecoverySnapshot interrupt-prepare interrupt-prepare "$(account interrupted)"

    wait_online
    verify_packages
    "${adb_cmd[@]}" shell am force-stop "$app_id"
    interrupt_output="$diagnostics/stage-interrupt-api${api}.txt"
      timeout --signal=TERM --kill-after=5s 300 "${adb_cmd[@]}" shell am instrument -w -r \
      -e class "$test_class#pauseAfterRecoveryStartForHostProcessTermination" \
      -e marketlab_process_stage interrupt -e marketlab_formal_run_id "$run_id" -e marketlab_api_level "$api" \
      -e marketlab_boot_id "$initial_boot_id" \
      -e marketlab_github_run_id "${GITHUB_RUN_ID:-local}" -e marketlab_run_attempt "${GITHUB_RUN_ATTEMPT:-1}" -e marketlab_head_sha "$head_sha" \
      "$runner" > "$interrupt_output" 2>&1 &
    host_pid=$!
    cleanup_interrupt() {
      if kill -0 "$host_pid" 2>/dev/null; then
        printf 'Cleanup: force-stopping target after incomplete interruption stage.\n' >&2
        "${adb_cmd[@]}" shell am force-stop "$app_id" || printf 'Cleanup: adb force-stop failed.\n' >&2
        kill "$host_pid" 2>/dev/null || printf 'Cleanup: host instrumentation wrapper already exited.\n' >&2
        set +e
        wait "$host_pid"
        set -e
      fi
    }
    trap cleanup_interrupt EXIT
    interrupted_account="$(account interrupted)"
    marker_path="$diagnostics/marker-recovery-start-committed-api${api}.json"
    marker_found=0
    offline_recoveries=0
    marker_classification='marker_missing'
    marker_deadline=$((SECONDS + 150))
    while (( SECONDS < marker_deadline )); do
      marker_tmp="$marker_path.tmp"
      query_error="$diagnostics/marker-query-error-api${api}.txt"
      if timeout 2s "${adb_cmd[@]}" exec-out run-as "$app_id" cat "files/marketlab-formal-${run_id}-recovery-start-committed.json" > "$marker_tmp" 2>"$query_error"; then
        marker_status=0
      else
        marker_status=$?
      fi
      if device_state="$(timeout 2s "${adb_cmd[@]}" get-state 2>/dev/null)"; then :; else device_state=''; fi
      if [[ -z "$device_state" ]]; then
        if device_listing="$(adb devices 2>&1)"; then :; else device_listing=''; fi
        if awk -v serial="$serial" '$1 == serial && $2 == "offline" { found=1 } END { exit !found }' <<<"$device_listing"; then
          device_state=offline
        fi
      fi
      probe_error="$(cat "$query_error") $(cat "$marker_tmp")"
      marker_classification="$(python3 scripts/formal_android_evidence.py classify-probe "$device_state" "$marker_status" "$probe_error")"
      case "$marker_classification" in
        marker_available)
          python3 scripts/formal_android_evidence.py validate-marker "$marker_tmp" "$run_id" "$api" recovery-start-committed "$interrupted_account" > "$diagnostics/marker-validation-api${api}.json" || fail 'RecoveryStarted marker is stale or invalid'
          mv "$marker_tmp" "$marker_path"
          marker_found=1
          break
          ;;
        marker_missing) sleep 1 ;;
        emulator_offline)
          offline_recoveries=$((offline_recoveries + 1))
          [[ "$offline_recoveries" -le 1 ]] || fail 'ADB emulator went offline more than once during marker wait'
          wait_online
          ;;
        marker_query_failure) fail "RecoveryStarted marker query command failed: $(cat "$query_error")" ;;
        marker_query_timeout) fail 'RecoveryStarted marker query timed out' ;;
        adb_communication_failure) fail 'ADB communication failed while reading the RecoveryStarted marker' ;;
        *) fail "unknown marker probe classification: $marker_classification" ;;
      esac
    done
    if [[ "$marker_found" -ne 1 ]]; then
      capture_interruption_diagnostics 'recovery-marker-timeout'
      cat "$interrupt_output"
      fail "RecoveryStarted marker missing at the bounded deadline (last classification=$marker_classification)"
    fi
    terminated_pid="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["pid"])' "$marker_path")"
    wait_online
    if ! process_is_running "$terminated_pid" before-host-stop; then
      capture_interruption_diagnostics 'recovery-process-exited-early'
      cat "$interrupt_output"
      fail "unexpected process exit before host termination request (pid=$terminated_pid)"
    fi
    "${adb_cmd[@]}" shell am force-stop "$app_id"
    set +e
    wait "$host_pid"
    interrupt_status=$?
    set -e
    if [[ "$interrupt_status" -eq 0 ]]; then
      grep -q 'OK (1 tests?)' "$interrupt_output" && fail 'intentional target process termination unexpectedly returned normally'
    fi
    grep -q 'MARKETLAB_RECOVERY_START_COMMITTED' "$interrupt_output" && fail 'instrumentation output suggests the target did not terminate at the intended boundary'
    process_gone=0
    for _ in $(seq 1 15); do
      if ! process_is_running "$terminated_pid" after-host-stop; then
        process_gone=1
        break
      fi
      sleep 1
    done
    [[ "$process_gone" -eq 1 ]] || fail "target PID $terminated_pid remained alive after the committed recovery marker"
    printf 'intentional_process_termination run=%s account=%s pid=%s exit=%s pid_absent=true\n' \
      "$run_id" "$interrupted_account" "$terminated_pid" "$interrupt_status" >> "$diagnostics/host-api${api}.txt"
    wait_online
    verify_packages
    trap - EXIT
    python3 scripts/formal_android_evidence.py append-stage "$summary" "$context" "$marker_path" INTENTIONAL_PROCESS_TERMINATION --host-json \
      '{"serial":"'"$serial"'","hostCommandExit":'"$interrupt_status"',"terminatedPid":'"$terminated_pid"',"pidObservedAbsent":true}'
    run_stage resumeRecoveryAfterSecondProcessDeath resume resume-completed "$interrupted_account"
    printf 'Formal process stages passed for run=%s API=%s; intentional process termination exit=%s\n' "$run_id" "$api" "$interrupt_status" | tee -a "$diagnostics/host-api${api}.txt"
    ;;
  *) fail "usage: $0 {preflight|test <26|36>}" ;;
esac
