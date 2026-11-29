#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SDK_ROOT="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Android/Sdk}}"
CMDLINE_TOOLS_REVISION="11076708"
mkdir -p "$SDK_ROOT/cmdline-tools"
if [[ ! -x "$SDK_ROOT/cmdline-tools/latest/bin/sdkmanager" ]]; then
  archive="$(mktemp)"
  unpack="$(mktemp -d)"
  trap 'rm -f "$archive"; rm -rf "$unpack"' EXIT
  url="https://dl.google.com/android/repository/commandlinetools-linux-${CMDLINE_TOOLS_REVISION}_latest.zip"
  echo "Downloading Android command-line tools from $url"
  curl --fail --location --proto '=https' --tlsv1.2 "$url" -o "$archive"
  unzip -q "$archive" -d "$unpack"
  install -d "$SDK_ROOT/cmdline-tools/latest"
  cp -a "$unpack/cmdline-tools/." "$SDK_ROOT/cmdline-tools/latest/"
fi
export ANDROID_SDK_ROOT="$SDK_ROOT"
export ANDROID_HOME="$SDK_ROOT"
export PATH="$SDK_ROOT/cmdline-tools/latest/bin:$SDK_ROOT/platform-tools:$PATH"
sdkmanager --sdk_root="$SDK_ROOT" "platform-tools" "platforms;android-36" "build-tools;36.0.0"
yes | sdkmanager --sdk_root="$SDK_ROOT" --licenses >/dev/null
java -version
"$ROOT/gradlew" --version
echo "Android SDK ready at $SDK_ROOT"
