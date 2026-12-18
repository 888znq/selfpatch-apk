# BUILD TURBO - on-device patch / build / relaunch loop vs the GitHub APK builder

## What this fix changes
- hot/Turbo.java (new): one boost scope per heavy step. Favoured thread priority, PARTIAL_WAKE_LOCK (only if the WAKE_LOCK permission is in the manifest), ADPF performance-hint session (Android 12+, Android 14 adds the pool threads), an executor with one thread per core, and thermal back-off (fewer workers at SEVERE or worse).
- hot/Tools.java: D8 runs on the all-core pool (falls back to plain D8.run if the bundled D8 has no executor overload), ECJ runs inside a boost scope, dependency jars are re-validated before reuse, downloads retry on network errors, 5xx, 408 and 429.
- Toolchain.java: D8 on the all-core pool at favoured priority, plus a build cache. Identical hot sources, same android.jar and same running APK reuse the current hot jar and skip ECJ and D8 completely.
- hot/Install.java: APK pre-flight (zip, manifest, classes.dex, SHA-256, v2+ signing block check, logged), pm install gets -d so debuggable builds can downgrade, relaunch is immediate with retry instead of a fixed 2 s sleep, failure text carries a one-line HINT.
- Crash watchdog: the detached shell script copies the installed APK first, relaunches, then watches 12 s for a new crash-buffer entry or a dead process. On failure it logs the stack under tag SelfPatch (lines start with WATCHDOG and crash>), reinstalls the previous APK and relaunches it. The studio's logcat capture feeds that back into the next prompt.
- Fixed-performance mode is switched on only for the install window and always switched off by the script. To disable it, empty the perf() calls in Install.script.
- gradle.properties: ParallelGC, UTF-8 file encoding, 8 Gradle workers for the PC and CI builds.

## Log tags to grep (all under SelfPatch)
TURBO, BUILD hot, INSTALL, WATCHDOG, crash>

## On-device loop vs GitHub APK builder
- Java compile: on-device ECJ (Java 8 level, no annotation processors) vs Gradle javac with processors.
- Kotlin: on-device through the bundled Kotlin runtime (Shizuku-launched JDK + kotlinc, see KOTLIN_RUNTIME.md); also available on GitHub.
- Resources: on-device cannot compile or link new resources (no aapt2 in the loop), GitHub does full resource and manifest merge.
- Dependencies: on-device downloads the exact compile jar only (no transitive resolution, AAR resources ignored), GitHub resolves transitively with caches.
- Shrink and optimise: D8 only on-device, R8 on GitHub.
- Parallelism: D8 now uses every core on-device, ECJ stays single-threaded, GitHub runs parallel workers on 4 cores.
- Cache: hot builds are now skipped when nothing changed, GitHub uses Gradle build cache.
- Install: on-device installs silently through Shizuku with crash rollback, GitHub only produces an artifact you install yourself.
- Signing: the key used by Level 2 (Zip.java) was not reviewed here. It must equal the key of the Gradle or CI build or pm install fails with a signature mismatch (the HINT line says so).

## Still missing (needs more files than were attached)
- WAKE_LOCK permission and a foreground service so the build keeps full-speed cores when the screen is off: needs AndroidManifest.xml and MainActivity.java.
- Wiring Turbo around the whole Level 2 pipeline, zip copy, sign and install progress: needs Level2.java and Zip.java.
- aapt2 resource compile, transitive POM resolution, a cloud fallback (push, workflow run, download the artifact): need build-apk.yml, scripts/phone-build.sh and app/build.gradle.kts.
- PROGRESS.md still contains unresolved git conflict markers; resolve them before the next ledger sync.
