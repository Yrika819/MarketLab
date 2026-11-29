#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
WORKSPACE_ROOT="${MARKETLAB_WORKSPACE_ROOT:-/workspace}"
TOOLCHAIN_ROOT="${MARKETLAB_TOOLCHAIN_ROOT:-$WORKSPACE_ROOT/toolchains}"
CACHE_ROOT="${MARKETLAB_CACHE_ROOT:-$WORKSPACE_ROOT/.cache/marketlab}"
SDK_ROOT="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$WORKSPACE_ROOT/Android/Sdk}}"
JDK_ROOT="$TOOLCHAIN_ROOT/temurin-17"
JDK_RELEASE="jdk-17.0.21.1+2"
JDK_SHA256="0b0ac5eab6db6abaec68c9913bcddb31321e5da411c45073d520d9c125e6f7b4"
JDK_URL='https://github.com/adoptium/temurin17-binaries/releases/download/jdk-17.0.21.1%2B2/OpenJDK17U-jdk_x64_linux_hotspot_17.0.21.1_2.tar.gz'
CMDLINE_REVISION='11076708'
CMDLINE_SHA1='d313adb7aedccf6cf0cfca51ec180f0059f5f8f8'

fail() { printf 'setup-codex-cloud: ERROR: %s\n' "$*" >&2; exit 1; }
for dir in "$WORKSPACE_ROOT" "$TOOLCHAIN_ROOT" "$CACHE_ROOT" "$SDK_ROOT"; do
  mkdir -p "$dir" || fail "cannot create writable path: $dir"
  test -w "$dir" || fail "path is not writable: $dir"
done
export MARKETLAB_WORKSPACE_ROOT="$WORKSPACE_ROOT" MARKETLAB_TOOLCHAIN_ROOT="$TOOLCHAIN_ROOT" MARKETLAB_CACHE_ROOT="$CACHE_ROOT"
export SDK_ROOT
export GRADLE_USER_HOME="$CACHE_ROOT/gradle"
export TMPDIR="$CACHE_ROOT/tmp"
export ANDROID_USER_HOME="$CACHE_ROOT/android-user"
export ANDROID_SDK_ROOT="$SDK_ROOT" ANDROID_HOME="$SDK_ROOT"
mkdir -p "$GRADLE_USER_HOME" "$TMPDIR" "$ANDROID_USER_HOME" "$CACHE_ROOT/downloads" "$CACHE_ROOT/home"

# Java does not inherit HTTP(S)_PROXY from the shell. Parse only host/port;
# never emit a proxy URL or credentials. Authenticated proxy URLs are rejected.
proxy_url="${HTTPS_PROXY:-${https_proxy:-${HTTP_PROXY:-${http_proxy:-}}}}"
proxy_opts=()
if [[ -n "$proxy_url" ]]; then
  if ! proxy_fields="$(python3 - "$proxy_url" <<'PY'
import sys, urllib.parse
raw=sys.argv[1]
p=urllib.parse.urlsplit(raw if '://' in raw else 'http://'+raw)
if p.username or p.password or not p.hostname:
    raise SystemExit(2)
try: port=p.port or (443 if p.scheme=='https' else 80)
except ValueError: raise SystemExit(2)
print(p.hostname)
print(port)
PY
  )"; then fail 'proxy URL is invalid or contains credentials; configure an approved non-secret proxy binding'; fi
  mapfile -t proxy_parts <<<"$proxy_fields"
  proxy_host="${proxy_parts[0]}" proxy_port="${proxy_parts[1]}"
  proxy_opts+=("-Dhttps.proxyHost=$proxy_host" "-Dhttps.proxyPort=$proxy_port" "-Dhttp.proxyHost=$proxy_host" "-Dhttp.proxyPort=$proxy_port")
fi
JAVA_OPTS="${JAVA_OPTS-} ${proxy_opts[*]} -Duser.home=$CACHE_ROOT/home"
GRADLE_OPTS="${GRADLE_OPTS-} ${proxy_opts[*]} -Duser.home=$CACHE_ROOT/home"
export JAVA_OPTS GRADLE_OPTS
export PATH="$JDK_ROOT/bin:$SDK_ROOT/cmdline-tools/latest/bin:$SDK_ROOT/platform-tools:$PATH"

jdk_archive="$CACHE_ROOT/downloads/temurin-$JDK_RELEASE.tar.gz"
if [[ ! -s "$jdk_archive" ]] || ! printf '%s  %s\n' "$JDK_SHA256" "$jdk_archive" | sha256sum -c - >/dev/null 2>&1; then
  rm -f "$jdk_archive"
  curl --fail --location --proto '=https' --tlsv1.2 "$JDK_URL" -o "$jdk_archive" || fail 'Temurin JDK 17 download failed'
fi
printf '%s  %s\n' "$JDK_SHA256" "$jdk_archive" | sha256sum -c - || fail 'Temurin JDK 17 SHA-256 mismatch'
jdk_matches=0
if [[ -x "$JDK_ROOT/bin/java" ]] && "$JDK_ROOT/bin/java" -version 2>&1 | grep -q '17\.0\.' && [[ "$(cat "$JDK_ROOT/.marketlab-source.sha256" 2>/dev/null || true)" == "$JDK_SHA256" ]]; then
  jdk_matches=1
fi
if ((jdk_matches == 0)); then
  unpack="$CACHE_ROOT/tmp/temurin-unpack"
  mkdir -p "$unpack"
  rm -rf "$unpack"/*
  tar -xzf "$jdk_archive" -C "$unpack" || fail 'Temurin JDK archive extraction failed'
  candidate="$(find "$unpack" -mindepth 3 -maxdepth 3 -type f -path '*/bin/java' -print -quit | sed 's#/bin/java$##')"
  [[ -x "$candidate/bin/java" ]] || fail 'Temurin JDK archive has no expected bin/java'
  rm -rf "$JDK_ROOT"
  mkdir -p "$(dirname "$JDK_ROOT")"
  mv "$candidate" "$JDK_ROOT"
  printf '%s\n' "$JDK_SHA256" >"$JDK_ROOT/.marketlab-source.sha256"
fi
export JAVA_HOME="$JDK_ROOT"
export PATH="$JAVA_HOME/bin:$PATH"
java -version

# Trust the Cloud-provided interception CA in this user-owned JDK only. This
# preserves normal TLS verification and leaves the system JDK untouched.
if [[ -n "${CODEX_PROXY_CERT:-}" ]]; then
  [[ -r "$CODEX_PROXY_CERT" ]] || fail 'configured proxy CA is unreadable'
  if ! "$JAVA_HOME/bin/keytool" -list -keystore "$JAVA_HOME/lib/security/cacerts" -storepass changeit -alias codex-environment-proxy-ca >/dev/null 2>&1; then
    "$JAVA_HOME/bin/keytool" -importcert -noprompt -trustcacerts -alias codex-environment-proxy-ca -file "$CODEX_PROXY_CERT" -keystore "$JAVA_HOME/lib/security/cacerts" -storepass changeit >/dev/null || fail 'could not install the configured Cloud proxy CA in the private JDK truststore'
  fi
fi

archive="$CACHE_ROOT/downloads/commandlinetools-linux-$CMDLINE_REVISION.zip"
unpack="$CACHE_ROOT/tmp/cmdline-tools-unpack"
if [[ ! -s "$archive" ]] || ! printf '%s  %s\n' "$CMDLINE_SHA1" "$archive" | sha1sum -c - >/dev/null 2>&1; then
  rm -f "$archive"
  curl --fail --location --proto '=https' --tlsv1.2 "https://dl.google.com/android/repository/commandlinetools-linux-${CMDLINE_REVISION}_latest.zip" -o "$archive" || fail 'Google Android command-line tools download failed'
fi
printf '%s  %s\n' "$CMDLINE_SHA1" "$archive" | sha1sum -c - || fail 'Google Android command-line tools checksum mismatch'
cmdline_matches=0
if [[ -x "$SDK_ROOT/cmdline-tools/latest/bin/sdkmanager" ]] && grep -q '^Pkg.Revision=12\.0$' "$SDK_ROOT/cmdline-tools/latest/source.properties" 2>/dev/null; then
  if python3 - "$archive" "$SDK_ROOT/cmdline-tools/latest" <<'PY'
import hashlib, pathlib, sys, zipfile
archive, installed=sys.argv[1:]
root=pathlib.Path(installed)
with zipfile.ZipFile(archive) as z:
    members=[n for n in z.namelist() if n.startswith('cmdline-tools/') and not n.endswith('/')]
    if not members: raise SystemExit(1)
    for name in members:
        target=root / name.removeprefix('cmdline-tools/')
        try: local=target.read_bytes()
        except OSError: raise SystemExit(1)
        if hashlib.sha256(z.read(name)).digest()!=hashlib.sha256(local).digest(): raise SystemExit(1)
PY
  then cmdline_matches=1; fi
fi
if ((cmdline_matches == 0)); then
  rm -rf "$unpack" "$SDK_ROOT/cmdline-tools/latest"
  mkdir -p "$unpack" "$SDK_ROOT/cmdline-tools/latest"
  unzip -q "$archive" -d "$unpack" || fail 'Android command-line tools archive extraction failed'
  cp -a "$unpack/cmdline-tools/." "$SDK_ROOT/cmdline-tools/latest/"
fi
SDKMANAGER="$SDK_ROOT/cmdline-tools/latest/bin/sdkmanager"
[[ -x "$SDKMANAGER" ]] || fail 'sdkmanager is not executable after installation'

# Owner-approved license acceptance. Ignore yes(1)'s expected SIGPIPE, but
# always preserve and check sdkmanager's real status.
license_log="$CACHE_ROOT/sdkmanager-licenses.log"
set +o pipefail
yes 2>/dev/null | "$SDKMANAGER" --sdk_root="$SDK_ROOT" --licenses >"$license_log" 2>&1
license_status="${PIPESTATUS[1]}"
set -o pipefail
if ((license_status != 0)); then tail -n 30 "$license_log" >&2; fail "sdkmanager license handling failed (exit $license_status)"; fi

missing=()
[[ -d "$SDK_ROOT/platform-tools" ]] || missing+=('platform-tools')
[[ -d "$SDK_ROOT/platforms/android-36" ]] || missing+=('platforms;android-36')
[[ -d "$SDK_ROOT/build-tools/36.0.0" ]] || missing+=('build-tools;36.0.0')
if ((${#missing[@]})); then
  sdk_log="$CACHE_ROOT/sdkmanager-install.log"
  if ! "$SDKMANAGER" --sdk_root="$SDK_ROOT" "${missing[@]}" >"$sdk_log" 2>&1; then tail -n 40 "$sdk_log" >&2; fail 'sdkmanager package installation failed'; fi
fi
[[ -x "$SDK_ROOT/platform-tools/adb" ]] || fail 'Android platform-tools adb is missing'
[[ -d "$SDK_ROOT/platforms/android-36" ]] || fail 'Android SDK Platform 36 is missing'
[[ -x "$SDK_ROOT/build-tools/36.0.0/aapt" ]] || fail 'Android Build Tools 36.0.0 is incomplete'

# Keep proxy and cache configuration available to the Gradle daemon, including
# the daemon's own repository connections.
cat >"$GRADLE_USER_HOME/gradle.properties" <<EOF
org.gradle.jvmargs=-Xmx3g -Dfile.encoding=UTF-8 -Duser.home=$CACHE_ROOT/home
EOF
if [[ -n "$proxy_url" ]]; then
  printf 'systemProp.https.proxyHost=%s\nsystemProp.https.proxyPort=%s\nsystemProp.http.proxyHost=%s\nsystemProp.http.proxyPort=%s\n' "$proxy_host" "$proxy_port" "$proxy_host" "$proxy_port" >>"$GRADLE_USER_HOME/gradle.properties"
fi

[[ -x "$ROOT/gradlew" ]] || fail 'Gradle Wrapper scripts are missing; restore the verified Wrapper before setup'
chmod +x "$ROOT/gradlew"
cd "$ROOT"
./gradlew --version
./gradlew :app:assembleDebug :app:lintDebug :core:test :app:testDebugUnitTest
./gradlew --offline :app:assembleDebug :core:test

cat <<EOF
MarketLab Codex Cloud toolchain ready.
JAVA_HOME=$JAVA_HOME
ANDROID_SDK_ROOT=$ANDROID_SDK_ROOT
GRADLE_USER_HOME=$GRADLE_USER_HOME
TMPDIR=$TMPDIR
For subsequent task commands, run: source "$ROOT/scripts/codex-cloud-env.sh"
EOF
