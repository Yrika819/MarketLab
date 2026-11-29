# Codex Cloud E1 verification report

## Result

**MARKETLAB_E1_COMPLETE — accepted by the Owner.** A newly launched Codex Cloud task sourced the configured environment and completed the required build, JVM test, Android Lint, and offline checks without manual JDK, SDK, or Gradle dependency installation. GitHub Actions results are reported separately from Cloud results.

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
- At the time of the original E1 report, the environment configuration had not yet been published and a fresh-task snapshot had not been verified. The Phase E1-R1 section below records the subsequent new-task result and supersedes that earlier status.

## Safety

SAF-001 through SAF-010 remain in force. The approved Android SDK license acceptance was applied. No market data, real trading, credentials, payments, or product implementation was added.

## Phase E1-R1 fresh-task verification (2026-11-29)

The Owner accepted `MARKETLAB_E1_COMPLETE`. The verification ran in the newly launched Cloud environment identified by `CODEX_ENVIRONMENT_ID`; it was not a resumed task. The checkout was branch `infra/phase-e0-bootstrap` at HEAD `5aec77399f00151a0bc4b49ebaa5a683c2834d62`, matching the E1 reference HEAD.

Before running the environment helper or any setup/install command, all five required paths already existed: `/workspace/toolchains/temurin-17`, `/workspace/Android/Sdk`, `/workspace/.cache/marketlab/gradle`, `/workspace/.cache/marketlab/android-user`, and `/workspace/.cache/marketlab/tmp`. The Cloud environment status reported a sourced config ID/version, desired and observed revision 1, and the expected JDK, SDK, Gradle, Android-user, and temp runtime variables as ready. No setup script, SDK installer, JDK installer, or Gradle dependency installer was run in the normal task.

| Verification | Result |
|---|---|
| `source scripts/codex-cloud-env.sh && bash scripts/verify-environment.sh` | PASS; Temurin 17.0.21.1+2, Gradle 8.13, API 36, Build Tools 36.0.0, wrapper checksum and required writable cache paths verified |
| `java -version && ./gradlew --version` | PASS; Temurin 17.0.21.1+2 and Gradle 8.13 |
| `./gradlew --offline --no-daemon --no-parallel clean :app:assembleDebug :core:test` | PASS; 43 actionable tasks, all 43 executed after `clean` |
| `./gradlew --offline --no-daemon --no-parallel :app:lintDebug :app:testDebugUnitTest` | PASS; 33 actionable tasks, 13 executed and 20 `UP-TO-DATE` |
| Core JVM unit tests | 1 executed, 1 passed, 0 failed, 0 errors, 0 skipped |
| `:app:testDebugUnitTest` | `NO-SOURCE`; not counted as an executed test |
| Android Lint | PASS; 0 errors and 1 warning (`MissingApplicationIcon`) |
| Debug APK | 11,134,173 bytes; SHA-256 `a81ae70c106a952441caf3304401b3a85c40d1883842ceffa6801187a89d1c1d` |

This task did not manually install or repair the toolchain. Setup markers, installed packages, and populated caches were present at first inspection. The complete environment-setup process log was not retained, so automatic setup execution during provisioning cannot be distinguished conclusively from reuse of the environment cache. This provenance limit does not change the observed fresh-task result: ordinary task commands needed no manual reinstallation.

## Android Formal before KVM repair

Required CI for HEAD `5aec77399f00151a0bc4b49ebaa5a683c2834d62` passed Build, Lint, Unit, and Security (4/4) in run [46265201118](https://github.com/Yrika819/MarketLab/actions/runs/46265201118). Independent Android Formal run [46265201092](https://github.com/Yrika819/MarketLab/actions/runs/46265201092) failed on both API 26 and API 36 before any instrumentation test ran. Both emulator actions timed out waiting for boot; ADB repeatedly reported `emulator-5554` missing. The Formal workflow had no KVM permission initialization. The repair adds the GitHub-hosted-runner udev permission rule, checks KVM device access, CPU virtualization flags, Android Emulator version, and `emulator -accel-check`, then explicitly requires hardware acceleration before launch. The Cloud sandbox and its access controls were not changed.

The first repair attempt, run [46267428948](https://github.com/Yrika819/MarketLab/actions/runs/46267428948), confirmed the official KVM rule produced `/dev/kvm` mode `0666` on Ubuntu 24.04. The runner user had read/write access, but `/proc/cpuinfo` inside the hosted VM did not expose host `vmx`/`svm` flags. The initial script incorrectly treated those guest-visible flags as a hard requirement and stopped before the emulator check; no instrumentation ran. The corrected preflight records that limitation and uses device access plus `emulator -accel-check` as the actual acceleration gate.

The follow-up run [46267581234](https://github.com/Yrika819/MarketLab/actions/runs/46267581234) confirmed the corrected CPU-flag handling and KVM permissions, then found that the runner's Android SDK did not yet contain the Emulator package. The workflow now installs that SDK package when absent before reporting its version and running `emulator -accel-check`; this setup applies only to the temporary GitHub-hosted runner.

Run [46267704013](https://github.com/Yrika819/MarketLab/actions/runs/46267704013) installed the Emulator package and passed KVM device access, but `emulator -accel-check` could not launch QEMU because the Ubuntu 24.04 runner lacked `libpulse.so.0`. No instrumentation ran. The workflow now installs `libpulse0` on the temporary runner before checking the Emulator version and KVM acceleration. Each failed run uploaded per-API diagnostics; none was reported as a passing test run.

Run [46267823032](https://github.com/Yrika819/MarketLab/actions/runs/46267823032) passed the KVM and emulator preflight on both APIs, but its instrumentation action failed. The following diagnostic step stalled while collecting ADB logcat, so test XML/counts could not be retrieved from that run. This was recorded as a failure with unknown test execution status, not a PASS. The diagnostics script now places time limits on ADB/emulator collection so failure evidence and XML artifacts can upload; the current-head Formal run is the acceptance evidence.

Run [46268628495](https://github.com/Yrika819/MarketLab/actions/runs/46268628495) passed KVM acceleration and executed the instrumentation suite on both APIs. Each XML records 2 tests, 0 failures, 0 errors, and 0 skipped, including successful app launch and both visible text assertions. The Gradle task succeeded, but the enclosing script returned exit 1 during nonessential post-test ADB metadata collection; this is not a passing Formal job. Those brittle post-test shell commands have been removed. The per-API XML and diagnostics are available in [API 26 artifact](https://github.com/Yrika819/MarketLab/actions/runs/46268628495/artifacts/15313746030) and [API 36 artifact](https://github.com/Yrika819/MarketLab/actions/runs/46268628495/artifacts/15312864473). The current-head Formal run remains the acceptance evidence.

The repaired workflow records ADB boot state and instrumentation counts and uploads test XML, HTML reports, and available diagnostics for each API level. Instrumentation asserts the visible `MarketLab` title and `仮想取引専用 · 実資金は使用しません` notice. These results are independent of the historical Cloud result above.

## Android Formal repair acceptance and E1 closeout

At PR HEAD `5a74fa0a534addddfef31a83640ebc94f8b09012`, Required CI run [46269716779](https://github.com/Yrika819/MarketLab/actions/runs/46269716779) passed all four required checks: Build, Lint, Unit and Security (4/4). Android Formal run [46269716700](https://github.com/Yrika819/MarketLab/actions/runs/46269716700) passed on both API 26 and API 36. Each hosted Ubuntu 24.04 runner reported `/dev/kvm` mode `0666`, read/write access, Android Emulator `37.3.10.0`, and `emulator -accel-check`: KVM version 12 installed and usable. The hosted guest did not expose `vmx`/`svm` in `/proc/cpuinfo`; this is recorded, while the actual KVM device and emulator acceleration check passed.

Both emulators connected through ADB, reported `sys.boot_completed=1`, installed the app, and completed instrumentation. API 26: 2 tests run, 2 passed, 0 failed, 0 errors, 0 skipped. API 36: 2 tests run, 2 passed, 0 failed, 0 errors, 0 skipped. Tests verified the MarketLab app ID plus actual launch and visible `MarketLab` and `仮想取引専用 · 実資金は使用しません` text. [API 26 XML and diagnostics artifact](https://github.com/Yrika819/MarketLab/actions/runs/46269716700/artifacts/15313322953) and [API 36 XML and diagnostics artifact](https://github.com/Yrika819/MarketLab/actions/runs/46269716700/artifacts/15313801869) contain the test results and preflight evidence. Earlier failed runs remain documented above and are not counted as passing.

The KVM permission rule is applied only on the disposable GitHub-hosted runner before emulator startup. No Codex Cloud sandbox/access-control or toolchain setup was changed. With Owner acceptance of `MARKETLAB_E1_COMPLETE`, all completion conditions were met and PR #1 was converted from Draft and merged using a merge commit. Merge commit: `f50774e8a7a81afbb7e3f6a23134ef0fcd515f28`; verified main tree: `245a843fc892e5886eb3dbbb2c1c20a9db729a37`.

Residual Cloud constraint: provisioning logs were not retained, so setup automation on task creation cannot be distinguished conclusively from reuse of pre-populated environment caches. The new task nevertheless began with all required JDK/SDK/cache paths and completed without manual installation or repair. The result supports ordinary fresh-task reproducibility; it does not establish which provisioning mechanism populated each path.

## Phase 0-R1 integration

The Owner accepted the Phase 0 base design and approved Phase 0-R1 completion plus Phase 1A. Updated PR #2 at HEAD `88a927aa1d4ca395bb8e56909ee4b27842ea1627` added the provider-independent market-data contract, GMO usage-rights decision table, unsent inquiry draft, and Phase 1A/1B roadmap split. Required CI run [46275700948](https://github.com/Yrika819/MarketLab/actions/runs/46275700948) passed Build, Lint, Unit and Security (4/4). PR #2 was merged by merge commit: `4661cbc4cf966b6e6c3516dd80ea087056fd29ee`; verified main tree: `5f3dee8207abb5cfcac743cceaeab54edcb49d77`. GMO display, retention, virtual P/L and redistribution rights remain unresolved and are explicitly not assumed.

## Phase 1A Cloud verification

The implementation was verified in the established Codex Cloud workspace after sourcing `scripts/codex-cloud-env.sh` and running `scripts/verify-environment.sh`. Temurin 17.0.21.1, Gradle 8.13, Android API 36 and Build Tools 36.0.0 were active; no toolchain or Cloud environment changes were made. Kotlin Coroutines 1.10.2 was resolved for the `:core` read-only Flow API.

| Cloud task | Result |
|---|---|
| `:core:test` | PASS; 23 tests, 23 passed, 0 failures, 0 errors, 0 skipped (1 pre-existing simulation test and 22 market-data tests) |
| `:app:assembleDebug :app:lintDebug :app:testDebugUnitTest :core:test` | PASS; Android Debug APK built; Lint passed with 0 errors and 1 existing `MissingApplicationIcon` warning; Android unit task `NO-SOURCE` |
| `--offline clean :app:assembleDebug :app:lintDebug :core:test :app:testDebugUnitTest` | PASS after dependency resolution; 56 actionable tasks, all 56 executed; Android unit task remained `NO-SOURCE` |

Debug APK: `app/build/outputs/apk/debug/app-debug.apk`, 11,166,996 bytes, SHA-256 `4ac038ae09a6411f09b02a4a15302c772af2519c48d28db66ee7852b1e20c0ff`. No GMO endpoint was called during Phase 1A and no real market price was stored, logged or placed in a test fixture. GitHub CI and Android Formal results for this implementation HEAD are recorded below.

## Phase 1A GitHub verification

Implementation HEAD `aa3df7336fc39a908c9efb5ea5725d17bc1a4e04` was verified by Required CI run [46278790141](https://github.com/Yrika819/MarketLab/actions/runs/46278790141): Build, Lint, Unit, and Security all passed (4/4). Android Formal run [46278790149](https://github.com/Yrika819/MarketLab/actions/runs/46278790149) passed on API 26 and API 36. Both jobs passed KVM permission and hardware acceleration preflight, booted and connected the emulator with ADB, confirmed `sys.boot_completed=1`, installed the app, and executed the instrumentation suite.

| API | Instrumentation result | Artifact |
|---|---|---|
| 26 | 2 tests, 2 passed, 0 failures, 0 errors, 0 skipped; Gradle exit 0 | [API 26 XML and diagnostics](https://github.com/Yrika819/MarketLab/actions/runs/46278790149/artifacts/15316994848) |
| 36 | 2 tests, 2 passed, 0 failures, 0 errors, 0 skipped; Gradle exit 0 | [API 36 XML and diagnostics](https://github.com/Yrika819/MarketLab/actions/runs/46278790149/artifacts/15317940288) |

The instrumentation assertions cover the MarketLab app ID, app launch, visible `MarketLab` title, and `仮想取引専用 · 実資金は使用しません` notice. On API 36, the first attempt encountered Maven Central HTTP 429 while resolving `kotlinx-coroutines-core:1.10.2` and ran zero tests. Only that failed job was rerun; the retry resolved dependencies and passed with the XML counts above. API 26 passed on its initial attempt. The retry was a transient repository rate-limit recovery, not a source or environment change.
