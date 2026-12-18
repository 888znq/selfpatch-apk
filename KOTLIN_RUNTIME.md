# KOTLIN ON DEVICE (Level 2)

## One-time setup
1. GitHub -> Actions -> "Build Kotlin runtime pack" -> Run workflow. It publishes release `krt` with `sp-krt.zip` (Termux OpenJDK 17 + kotlinc 1.9.24 + SpKServer).
2. One PC or GitHub build (`gradlew.bat assembleDebug`) so the Kotlin stdlib and the Kotlin Gradle plugin are inside the installed APK. Level 2 only adds dex on top, so Kotlin code needs the stdlib that is already installed.
3. Keep Shizuku running (the bundled JVM is started through the Shizuku shell, because the app domain may not execute binaries from its own storage).

## How a Kotlin patch is built
- Any `.kt` change under `app/src/main/java/` makes Level 2 recompile everything: kotlinc first (Java sources visible to it), then ECJ with the Kotlin classes on its classpath, then D8 over both class sets, then package, sign, install.
- First Kotlin build: downloads the pack, copies it to `/data/local/tmp/sp-krt` through Shizuku, starts the JVM. Later builds reuse the warm JVM (it exits after 20 idle minutes and is restarted on demand; it also survives app reinstalls).
- Kotlin sources are compiled with `-jvm-target 1.8`, `-no-jdk` against the bundled android.jar, stdlib from the Gradle dependency.

## Logs
- App: logcat tag `SelfPatch`, lines starting with `KOTLIN`.
- JVM: `/data/local/tmp/sp-krt/log` (read it with Shizuku shell).

## Limits
- Kotlin is only compiled from `app/src/main/java/` (not `src/main/kotlin`). No kapt/KSP, no Compose compiler plugin.
- Level 1 (hot package jar via Toolchain) is still Java only.
