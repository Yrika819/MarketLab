# MarketLab Phase E0 final verification

## Decision

`E0_CI_VERIFIED_CLOUD_BLOCKED` is confirmed for the code at `1638d0d2178ba38c79aac15a1b0e4692927e6050`. Required GitHub Actions CI run [46260777667](https://github.com/Yrika819/MarketLab/actions/runs/46260777667) completed successfully: Build, Lint, Unit, and Security all passed. This report is documentation-only; it does not alter application code, tests, dependencies, Gradle configuration, or workflows. Its own HEAD is not covered by that run until CI executes again.

## Toolchain

- GitHub-hosted runner: `ubuntu-24.04`
- JDK: Temurin 17
- Gradle Wrapper / Gradle distribution: 8.13; distribution SHA-256 `20f1b1176237254a6fc204d8434196fa11a4cfb387567519c61556e8710aed78`
- Android Gradle Plugin: 8.13.2
- Kotlin: 2.2.21
- Android SDK Platform: API 36; Build Tools 36.0.0
- Android minSdk: 26
- Compose BOM: 2025.11.00

The Wrapper scripts and JAR came from Gradle repository commit `073314332697ba45c16c0a0ce1891fa6794179ff` (v8.13.0). Wrapper JAR SHA-256 verified as `81a82aaea5abcc8ff68b3dfcb58b3c3c429378efd98e7433460610fecd7ae45f`.

## Required CI at code HEAD

| Check | Result | Evidence |
|---|---|---|
| Build | PASS | Debug APK generated in run 46260777667 |
| Lint | PASS | Android Lint report artifact in run 46260777667 |
| Unit | PASS | JVM: 1 test, 0 failures, 0 skipped; Android app unit task: NO-SOURCE |
| Security | PASS | All SAF-001 through SAF-010 and workflow checks passed |

APK: `app/build/outputs/apk/debug/app-debug.apk`, 11,134,173 bytes, SHA-256 `b54b9329f4dba1e7e037e48d5fae623d520251206fc4ee94cc5afa0c56956266`. Download from the [debug-apk artifact](https://github.com/Yrika819/MarketLab/actions/runs/46260777667#artifacts) (artifact ID `15310200655`).

Unit-test XML and Android Lint report are also retained as artifacts in the same run: [unit-test-results](https://github.com/Yrika819/MarketLab/actions/runs/46260777667#artifacts), [android-lint-report](https://github.com/Yrika819/MarketLab/actions/runs/46260777667#artifacts).

## Android Formal

Formal run [46260777592](https://github.com/Yrika819/MarketLab/actions/runs/46260777592) for code HEAD `1638d0d2178ba38c79aac15a1b0e4692927e6050` was cancelled when the PR advanced. Replacement run [46261464949](https://github.com/Yrika819/MarketLab/actions/runs/46261464949) targets documentation HEAD `d7a97690a4ecd04aae9637461e5c7f626d783bbb`, which has identical application code, and runs API 26 and API 36 x86_64 emulators. At report preparation, both matrix jobs were still running the emulator action; therefore results and executed test counts are **IN PROGRESS**, not PASS. Their eventual results are separate from Required CI.

## Environment and safety

GitHub Actions is the primary independent build and verification path. Codex Cloud's Gradle native-library startup and SDK-manifest issues remain frozen and unresolved; they are not reported as Cloud build success. SAF-001 through SAF-010 remain in `AGENTS.md` and `docs/security/PAPER_TRADING_ONLY.md`. This phase adds no product trading, market-data, financial, or AI features. PR #1 remains Draft pending Formal results and final-head CI.
