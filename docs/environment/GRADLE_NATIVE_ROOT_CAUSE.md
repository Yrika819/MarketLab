# Gradle native startup and Cloud environment diagnosis

## Finding

The original `libnative-platform.so` exception came from an earlier task and its Gradle cache was not present in this task, so that exact historical stack cannot be recovered here. The decisive current-task reproduction is that Gradle's default `GRADLE_USER_HOME=/home/agent/.gradle` cannot create its wrapper lock directory under the managed task's writable-path policy. With Gradle home, Java temporary files, and Android user data under writable `/workspace`, Gradle 8.13 starts normally on both the preinstalled JDK 21.0.13 and Temurin JDK 17.0.21.1. Its native library extracted successfully. This supports an unwritable default home/native extraction path as the prior native-load cause; the historical cache itself was unavailable to prove whether it was corrupt.

## Reproduction and evidence

- `id`: uid/gid 1000 (`agent`). JDK 21 is `/usr/lib/jvm/java-21-openjdk-amd64`; it was retained.
- Default home: `/home/agent`; task filesystem policy permits writes only under `/workspace` and `/tmp`. Running the Wrapper with `GRADLE_USER_HOME=/home/agent/.gradle` fails creating `wrapper/dists/...zip.lck` with `Could not create parent directory for lock file`.
- `/workspace` and `/tmp` are writable overlay mounts. `/proc/self/mountinfo` shows both with `rw,nosuid,nodev,relatime`; neither has `noexec`. The `/proc` filesystem itself is mounted `noexec`, but it is not used for Gradle extraction.
- x86_64 / amd64 architecture. `libnative-platform.so` extracted at `$GRADLE_USER_HOME/native/<hash>/linux-amd64/`, mode 0600, under a user-owned directory. `file` identifies ELF64 x86-64. `ldd` resolves `libc.so.6` and the ELF loader. `readelf -d` lists libc; the library has no direct `libstdc++` dependency. Host glibc is Debian 2.41; libstdc++ is installed. No `noexec` mount was involved.
- The extracted native library was SHA-256 `49ee56cfe70dfd243258c64bdf90a013471b302f099a89f66d62e08951684a88`; its parent directories were mode 0700 and owned by `agent`.
- On both JDKs, `./gradlew --version --stacktrace` succeeds with writable Gradle/TMP directories and Java proxy settings. The Gradle distribution revision is `073314332697ba45c16c0a0ce1891fa6794179ff`, matching the verified Gradle 8.13 Wrapper.
- Java does not automatically consume shell `HTTPS_PROXY`/`HTTP_PROXY`. Without JVM proxy properties, the Wrapper download fails with `java.net.ConnectException: Connection refused`. The observed chain is `java.net.Socket.connect` → `sun.security.ssl.SSLSocketImpl.connect` → `HttpsURLConnectionImpl.getInputStream` → `org.gradle.wrapper.Install.forceFetch(SourceFile:2)` → `GradleWrapperMain.main(SourceFile:67)`. `curl` to that distribution's official checksum endpoint, Google SDK repository XML, and Google Maven metadata succeeds with HTTP 200 and TLS verification result 0 through the configured proxy. Supplying the runtime proxy host/port to Java makes Wrapper download succeed.
- Temurin does not include this Cloud's interception CA by default. `sdkmanager` first reported `SSLHandshakeException` / `PKIX path building failed`. The platform-provided `CODEX_PROXY_CERT` was added to the private Temurin truststore; normal TLS validation remains enabled.
- `sdkmanager` then initially emitted manifest failures because it tried writing cache files below `/home/agent/.android/cache` (`NoSuchFileException`). Setting `ANDROID_USER_HOME` to a writable `/workspace` cache fixed this; official API 36, Build Tools 36.0.0, and Platform Tools installed successfully.
- With its default network route, the first Gradle build stalled because proxy properties were applied only to the wrapper JVM, not the Gradle daemon. Supplying proxy properties via `GRADLE_USER_HOME/gradle.properties` fixed repository resolution. One early build was interrupted while its daemon remained active; overlapping compiler processes then collided in Kotlin incremental storage. Stopping daemons and running a single build completed successfully. This was an invocation overlap, not an intrinsic Kotlin or Gradle incompatibility.

## Candidate assessment

| Candidate | Evidence | Assessment |
|---|---|---|
| Wrong architecture / ELF | x86_64 host; extracted library is ELF64 x86-64 | Excluded |
| Missing libc/libstdc++ | `ldd` resolves libc and loader; `readelf` shows no libstdc++ dependency | Excluded |
| `noexec` on workspace/temp | mountinfo has no `noexec` on either writable mount | Excluded |
| JDK incompatibility | Gradle 8.13 starts under JDK 17 and 21 when writable cache and proxy are configured | Excluded as trigger |
| Damaged Gradle distribution | Wrapper SHA validation passes and both JVMs launch it | Not supported |
| Unwritable default Gradle home | `/home/agent/.gradle` lock creation fails; workspace cache launches native services | Primary supported root cause |
| Proxy omitted from Java | no-proxy Wrapper gets connection refused; JVM proxy settings make HTTPS work | Separate confirmed network cause |
| sdkmanager manifest outage | HTTP via curl works; sdkmanager works after writable cache, proxy, and CA setup | Not a provider outage |
| Broken old native cache | previous cache is absent in this task and cannot be inspected | Cannot determine historically |

No sandbox or access controls were relaxed. The corrective setup uses only workspace-owned cache paths and the configured proxy/CA.
