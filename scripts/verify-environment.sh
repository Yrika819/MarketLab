#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
printf 'OS: '; uname -srm
printf 'User: '; id
printf 'Workspace: %s\n' "$ROOT"
df -h "$ROOT" "${TMPDIR:-/tmp}"
java -version
printf 'JAVA_HOME=%s\nANDROID_SDK_ROOT=%s\nGRADLE_USER_HOME=%s\nTMPDIR=%s\nANDROID_USER_HOME=%s\n' \
  "${JAVA_HOME-}" "${ANDROID_SDK_ROOT-}" "${GRADLE_USER_HOME-}" "${TMPDIR-}" "${ANDROID_USER_HOME-}"
for tool in sdkmanager adb; do command -v "$tool"; done
sdkmanager --list_installed
for required in "$ANDROID_SDK_ROOT/platform-tools/adb" "$ANDROID_SDK_ROOT/platforms/android-36/source.properties" "$ANDROID_SDK_ROOT/build-tools/36.0.0/source.properties"; do
  test -e "$required" || { echo "Missing SDK component: $required" >&2; exit 1; }
done
test -s "$GRADLE_USER_HOME/gradle.properties" || { echo 'Gradle user properties missing'; exit 1; }
test -w "$GRADLE_USER_HOME" && test -w "$TMPDIR" && test -w "$ANDROID_USER_HOME"
test -x "$ROOT/gradlew"
echo 'Wrapper JAR checksum:'
echo '81a82aaea5abcc8ff68b3dfcb58b3c3c429378efd98e7433460610fecd7ae45f  gradle/wrapper/gradle-wrapper.jar' | sha256sum -c -
./gradlew --version
echo 'Relevant mount entries:'
awk '$5=="/workspace" || $5=="/tmp" || $5=="/home" {print}' /proc/self/mountinfo
if [[ -e /dev/kvm ]]; then echo 'KVM available'; else echo 'KVM unavailable (emulator tests run in GitHub Actions)'; fi
printf 'Gradle cache size: '; du -sh "$GRADLE_USER_HOME" | cut -f1
printf 'SDK size: '; du -sh "$ANDROID_SDK_ROOT" | cut -f1
git -C "$ROOT" status --short --branch
