#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
echo "OS: $(uname -srm)"
echo "CPU cores: $(nproc)"
free -h
df -h "$ROOT"
java -version
python3 --version
git --version
curl --version | head -n 1
unzip -v | head -n 1
printf 'JAVA_HOME=%s\nANDROID_HOME=%s\nANDROID_SDK_ROOT=%s\n' "${JAVA_HOME-}" "${ANDROID_HOME-}" "${ANDROID_SDK_ROOT-}"
command -v sdkmanager
sdkmanager --list_installed
test -e /dev/kvm && echo 'KVM available' || echo 'KVM unavailable'
git -C "$ROOT" status --short --branch
