# Codex Cloud Android setup

## Environment setup phase

The Cloud environment install script should run from the repository root:

```bash
bash scripts/setup-codex-cloud.sh
```

It uses only official sources and SHA-256/SHA-1 checks, installs Temurin JDK 17 while retaining the system JDK 21, reuses/installs Android Command-line Tools, Platform Tools, API 36 and Build Tools 36.0.0, accepts the SDK licenses, configures writable Gradle/Android/TMP caches, resolves dependencies, and runs build, Lint, JVM tests, Android unit task and an offline build. The current Owner explicitly authorized Google SDK license acceptance for this Cloud environment.

## Normal development task phase

At the beginning of a task, source the environment helper before using Java, sdkmanager or Gradle:

```bash
source scripts/codex-cloud-env.sh
bash scripts/verify-environment.sh
```

The helper selects `/workspace/toolchains/temurin-17`, `/workspace/Android/Sdk`, and `/workspace/.cache/marketlab/{gradle,tmp,android-user}`. It maps the runtime HTTP(S) proxy to Java without printing proxy values and honors the platform-provided proxy CA installed in the private JDK truststore. It does not bypass TLS verification or sandbox restrictions. Build commands are then:

```bash
./gradlew :app:assembleDebug :app:lintDebug :core:test :app:testDebugUnitTest
./gradlew --offline :app:assembleDebug :core:test
```

## Cloud configuration draft

The saved Cloud environment draft should use the setup command above as `install_script`. Its `start_skill` should source `scripts/codex-cloud-env.sh` and run `scripts/verify-environment.sh`; do not rerun full installs in each normal task. Set suggested path variables only to the paths above. Keep network policy as configured by the Owner. The repository binding currently points to `main`; to use these E1 scripts in a new task, the Owner must select/publish the approved work branch or a committed E1 revision in the environment settings, then publish the draft.

Environment setup runs separately from normal task commands. Gradle, SDK and JDK data are under `/workspace` and currently occupy about 1.2 GiB, 609 MiB and 319 MiB respectively. The current task proves those paths work in this environment; it does not independently establish cache persistence in a newly provisioned task. Verify that after the Owner publishes and starts a fresh task.

See [the E1 verification report](CODEX_CLOUD_VERIFICATION.md) and [Gradle native root-cause report](GRADLE_NATIVE_ROOT_CAUSE.md). Emulator instrumentation remains on GitHub Actions because Cloud has no KVM.
