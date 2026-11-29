# Codex Cloud E1 verification report

## Result

**PARTIAL — current Codex Cloud machine is configured and verified, but the saved environment was not published into a fresh task.** This report covers the Cloud task environment itself. GitHub Actions results are not used as evidence for Cloud outcomes.

## Toolchain and official integrity checks

| Component | Selected version/location | Verification |
|---|---|---|
| Existing system JDK | OpenJDK 21.0.13 at `/usr/lib/jvm/java-21-openjdk-amd64` | Preserved; `./gradlew --version` also succeeded on it with writable Gradle cache and proxy options |
| Build JDK | Eclipse Temurin 17.0.21.1+2 at `/workspace/toolchains/temurin-17` | Official Adoptium API binary; SHA-256 `0b0ac5eab6db6abaec68c9913bcddb31321e5da411c45073d520d9c125e6f7b4` verified before extraction; proxy CA added only to its private cacerts |
| Gradle | Wrapper / distribution 8.13 | Wrapper distribution SHA-256 verified as `20f1b1176237254a6fc204d8434196fa11a4cfb387567519c61556e8710aed78`; Wrapper JAR SHA-256 `81a82aaea5abcc8ff68b3dfcb58b3c3c429378efd98e7433460610fecd7ae45f` |
| Android Command-line Tools | revision 12.0 (`11076708`) | Download verified against SHA-1 `d313adb7aedccf6cf0cfca51ec180f0059f5f8f8` from Google's official repository manifest |
| Android Platform Tools | 37.0.3 | `adb version` reports Linux x86_64 |
| Android SDK Platform | API 36 | Installed under `/workspace/Android/Sdk/platforms/android-36` |
| Android Build Tools | 36.0.0 | Installed under `/workspace/Android/Sdk/build-tools/36.0.0` |
| Android Gradle Plugin | 8.13.2 | Existing project configuration retained |
| Kotlin | 2.2.21 | Existing project configuration retained |

Selected paths: SDK `/workspace/Android/Sdk`; Gradle cache `/workspace/.cache/marketlab/gradle`; Android user/cache `/workspace/.cache/marketlab/android-user`; temp `/workspace/.cache/marketlab/tmp`; isolated Java user home `/workspace/.cache/marketlab/home`. Current sizes: Gradle cache 1.2 GiB, SDK 609 MiB, installed JDK 319 MiB. The verified JDK and Command-line Tools archives occupy about 334 MiB under the downloads cache. Existing SDK Build Tools 35.0.0 were reused and left intact.

## Command results in Codex Cloud

All commands below ran in the selected Codex Cloud task, not GitHub Actions.

| Command / operation | Exit | Result |
|---|---:|---|
| `java -version` after `source scripts/codex-cloud-env.sh` | 0 | Temurin 17.0.21.1+2 |
| `sdkmanager --list_installed` via `scripts/verify-environment.sh` | 0 | Platform Tools, API 36, Build Tools 36.0.0 listed |
| `./gradlew --version` | 0 | Gradle 8.13, Wrapper revision `073314332697ba45c16c0a0ce1891fa6794179ff` |
| `./gradlew :app:assembleDebug` | 0 | APK created |
| `./gradlew :app:lintDebug :core:test :app:testDebugUnitTest` | 0 | Lint and core tests succeeded; Android unit test task was `NO-SOURCE` |
| Setup script `bash scripts/setup-codex-cloud.sh` | 0 | On the final rerun, setup, package checks, Gradle version, online validation tasks and offline build completed |
| Environment verifier `bash scripts/verify-environment.sh` | 0 | SDK, wrapper checksum, mounts and paths verified |
| `./gradlew --no-daemon --no-parallel --offline :app:assembleDebug :core:test` | 0 | Offline build and core test task succeeded after online dependency resolution |
| Setup script rerun | 0 | Idempotent with the installed JDK, SDK packages, licenses, wrapper distribution and dependencies |

The Gradle test report `core/build/test-results/test/TEST-com.yrika819.marketlab.core.SimulationTest.xml` records **1 test, 0 failures, 0 errors, 0 skipped**. `:app:testDebugUnitTest` reports `NO-SOURCE`; it is not counted as an executed test. Android Lint generated `app/build/reports/lint-results-debug.html` (115,990 bytes).

APK: `app/build/outputs/apk/debug/app-debug.apk`, 11,134,173 bytes, SHA-256 `a81ae70c106a952441caf3304401b3a85c40d1883842ceffa6801187a89d1c1d`.

## Network, filesystems and persistence limits

- Current environment status: connected, unrestricted outbound network policy, policy enforced; proxy runtime variables are present. Secret values were not logged.
- `curl` to Google's repository manifest and Maven metadata, and the Gradle distribution checksum endpoint, returned HTTP 200 with TLS verification result 0 through the configured proxy.
- Java did not automatically use shell proxy variables. The setup script parses only proxy host/port and applies them to Java/Gradle. For JDK 17, the Cloud-provided proxy CA is trusted in the JDK-local truststore; TLS verification stays enabled.
- `/workspace` and `/tmp` mount `rw,nosuid,nodev,relatime` without `noexec`. Default `/home/agent/.gradle` and `/home/agent/.android` are not writable under this task's managed write roots; Gradle and SDK cache paths were moved to `/workspace`.
- No `/dev/kvm`; emulator tests remain on GitHub Actions.
- The existing environment configuration draft was readable and had no path variables. Its install script previously ran setup plus verify; its start instructions repeated full installation. The E1 draft now pins the repository to this pushed work revision, uses the setup script only in the environment setup phase, and has path suggestions plus task-start instructions. It is saved but unpublished; Owner review/Publish and fresh-task validation remain pending.
- The current task verified workspace paths but cannot prove a newly provisioned task receives the same cache snapshot. Fresh-task reuse is therefore **NOT VERIFIED**.

## Safety

SAF-001 through SAF-010 remain in force. The approved Android SDK license acceptance was applied. No market data, real trading, credentials, payments, or product implementation was added.
