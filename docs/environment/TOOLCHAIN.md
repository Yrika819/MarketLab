# E0 toolchain

Pinned baseline: JDK 17 toolchain, Android API 36, minSdk 26, Android Gradle Plugin 8.13.2, Gradle 8.13, Kotlin 2.2.21, and Compose BOM 2025.11.00. AGP 8.13 requires Gradle 8.13 and JDK 17. Gradle runs on the installed JDK 21 in Cloud and compiles modules with Java/Kotlin 17 toolchains.

Sources: [AGP release notes](https://developer.android.com/build/releases/gradle-plugin), [Gradle compatibility](https://docs.gradle.org/8.13/userguide/compatibility.html), [Android API levels](https://developer.android.com/tools/releases/platforms), [Compose setup](https://developer.android.com/develop/ui/compose/setup). Stable versions only, with exact versions in the version catalog and wrapper. No market-data or trading libraries are included.

Cloud has no `/dev/kvm`, so emulator instrumentation tests cannot execute there. Hosted CI Formal workflow is prepared separately.
