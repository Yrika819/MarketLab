#!/usr/bin/env bash
# Source this file in each Codex Cloud task after setup has been published.
if [[ "${BASH_SOURCE[0]}" == "$0" ]]; then
  echo 'Source this file: source scripts/codex-cloud-env.sh' >&2
  exit 2
fi
_marketlab_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MARKETLAB_WORKSPACE_ROOT="${MARKETLAB_WORKSPACE_ROOT:-/workspace}"
MARKETLAB_TOOLCHAIN_ROOT="${MARKETLAB_TOOLCHAIN_ROOT:-$MARKETLAB_WORKSPACE_ROOT/toolchains}"
MARKETLAB_CACHE_ROOT="${MARKETLAB_CACHE_ROOT:-$MARKETLAB_WORKSPACE_ROOT/.cache/marketlab}"
JAVA_HOME="${MARKETLAB_JDK_ROOT:-$MARKETLAB_TOOLCHAIN_ROOT/temurin-17}"
ANDROID_SDK_ROOT="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$MARKETLAB_WORKSPACE_ROOT/Android/Sdk}}"
GRADLE_USER_HOME="${GRADLE_USER_HOME:-$MARKETLAB_CACHE_ROOT/gradle}"
TMPDIR="${TMPDIR:-$MARKETLAB_CACHE_ROOT/tmp}"
ANDROID_USER_HOME="${ANDROID_USER_HOME:-$MARKETLAB_CACHE_ROOT/android-user}"
for _dir in "$MARKETLAB_CACHE_ROOT/home" "$GRADLE_USER_HOME" "$TMPDIR" "$ANDROID_USER_HOME"; do
  mkdir -p "$_dir" || { echo "MarketLab Cloud cache path unavailable: $_dir" >&2; return 1; }
done
[[ -x "$JAVA_HOME/bin/java" ]] || { echo "Temurin JDK 17 missing at $JAVA_HOME; run scripts/setup-codex-cloud.sh in the published environment setup" >&2; return 1; }
[[ -x "$ANDROID_SDK_ROOT/cmdline-tools/latest/bin/sdkmanager" ]] || { echo "Android sdkmanager missing at $ANDROID_SDK_ROOT" >&2; return 1; }
export MARKETLAB_WORKSPACE_ROOT MARKETLAB_TOOLCHAIN_ROOT MARKETLAB_CACHE_ROOT JAVA_HOME ANDROID_SDK_ROOT ANDROID_HOME="$ANDROID_SDK_ROOT"
export GRADLE_USER_HOME TMPDIR ANDROID_USER_HOME
export PATH="$JAVA_HOME/bin:$ANDROID_SDK_ROOT/cmdline-tools/latest/bin:$ANDROID_SDK_ROOT/platform-tools:$PATH"
_proxy_url="${HTTPS_PROXY:-${https_proxy:-${HTTP_PROXY:-${http_proxy:-}}}}"
if [[ -n "$_proxy_url" ]]; then
  if ! _proxy_fields="$(python3 - "$_proxy_url" <<'PY'
import sys,urllib.parse
p=urllib.parse.urlsplit(sys.argv[1] if '://' in sys.argv[1] else 'http://'+sys.argv[1])
if p.username or p.password or not p.hostname: raise SystemExit(2)
print(p.hostname); print(p.port or (443 if p.scheme=='https' else 80))
PY
  )"; then echo 'MarketLab: invalid or credential-bearing Java proxy configuration' >&2; return 1; fi
  mapfile -t _proxy_parts <<<"$_proxy_fields"
  _proxy_host="${_proxy_parts[0]}" _proxy_port="${_proxy_parts[1]}"
  _proxy_opts="-Dhttps.proxyHost=$_proxy_host -Dhttps.proxyPort=$_proxy_port -Dhttp.proxyHost=$_proxy_host -Dhttp.proxyPort=$_proxy_port"
  JAVA_OPTS="${JAVA_OPTS-} $_proxy_opts -Duser.home=$MARKETLAB_CACHE_ROOT/home"
  GRADLE_OPTS="${GRADLE_OPTS-} $_proxy_opts -Duser.home=$MARKETLAB_CACHE_ROOT/home"
  export JAVA_OPTS GRADLE_OPTS
fi
unset _marketlab_root _dir _proxy_url _proxy_fields _proxy_parts _proxy_host _proxy_port _proxy_opts
