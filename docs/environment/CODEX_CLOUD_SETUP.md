# Codex Cloud setup

From the repository root run `bash scripts/setup-codex-cloud.sh`, then `bash scripts/verify-environment.sh`. Set `ANDROID_SDK_ROOT` (and optionally `ANDROID_HOME`) to a writable SDK directory if the default `$HOME/Android/Sdk` is unsuitable. The script installs only command-line tools, API 36, Build Tools 36.0.0, and platform-tools. SDK package transport uses HTTPS/TLS; Google does not publish a stable checksum for this command-line-tools archive, so checksum validation is unavailable.

Build and validate with `./gradlew :app:assembleDebug :app:lintDebug :core:test :app:testDebugUnitTest`. Offline build after resolution is `./gradlew --offline :app:assembleDebug :core:test`. APK output is `app/build/outputs/apk/debug/app-debug.apk` and is ignored by Git.
