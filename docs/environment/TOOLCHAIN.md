# E0 toolchain

Pinned baseline: JDK 17 toolchain, Android API 36, minSdk 26, Android Gradle Plugin 8.13.2, Gradle 8.13, Kotlin 2.2.21, and Compose BOM 2025.11.00. AGP 8.13 requires Gradle 8.13 and JDK 17. Gradle runs on the installed JDK 21 in Cloud and compiles modules with Java/Kotlin 17 toolchains.

Sources: [AGP release notes](https://developer.android.com/build/releases/gradle-plugin), [Gradle compatibility](https://docs.gradle.org/8.13/userguide/compatibility.html), [Android API levels](https://developer.android.com/tools/releases/platforms), [Compose setup](https://developer.android.com/develop/ui/compose/setup). Stable versions only, with exact versions in the version catalog and wrapper. No market-data or trading libraries are included.

Wrapper scripts and `gradle-wrapper.jar` are sourced from the official Gradle repository at tag `v8.13.0`, commit `073314332697ba45c16c0a0ce1891fa6794179ff`. The JAR SHA-256 was verified as `81a82aaea5abcc8ff68b3dfcb58b3c3c429378efd98e7433460610fecd7ae45f`; the Gradle 8.13 binary distribution SHA-256 is pinned in `gradle-wrapper.properties` as `20f1b1176237254a6fc204d8434196fa11a4cfb387567519c61556e8710aed78`. Retrieval and checksum validation do not establish that Gradle can start in the Codex Cloud environment.

Cloud has no `/dev/kvm`, so emulator instrumentation tests cannot execute there. Hosted CI Formal workflow is prepared separately.
