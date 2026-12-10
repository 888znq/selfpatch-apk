# Vani / EXT OS (com.selfpatch.app) - AI Handoff & Build Contract

## Current Baseline
- **Repo:** https://github.com/888znq/selfpatch-apk.git (branch `main`)
- **Active UI / Build Baseline:** `v168` (`MainActivity.kt` pure always-on 3D liquid-metal `OrbView` canvas with zero buttons/popups, `GeminiPillLayout` floating overlay in `OverlayManager.kt`, ADB auto-grant via `vani-grant` in `C:\DevCore\vani-arm.ps1`).
- **Voice Engine Baseline:** `v165` (`v165-stable`) inside `app/src/main/java/com/selfpatch/app/vani/VaniLiveSession.kt` (keep untouched unless explicitly requested).
- **Stack:** Offline Android `SpeechRecognizer` (Google Soda `en-IN`, `AMBIENT_ONESHOT`), Google TTS (`com.google.android.tts`), MediaPipe `tasks-genai:0.10.22` (`model.task` offloaded from APK; APK size ~63 MB), Accessibility Service fast-path controls.
- **Working features:** ~390ms partial fast-path (`flash on/off`, `what time`, `battery`, `wi fi`, app launch/close), 120ms full-duplex TTS barge-in, fuzzy `isSelfEcho` + echo-prefix stripping, phonetic alias rescue, non-blocking `WORKING` barge-in (`turnSeq`), 60ms silence recovery, always-on orb auto-start.

## Local Build & Test Environment (Windows 11 PowerShell)
Always arm the PowerShell session first by running `. C:\DevCore\vani-arm.ps1` (leading dot and space).

Paths (do not use Android Studio defaults):
- `JAVA_HOME`: `C:\DevCore\jdk17`
- `ANDROID_HOME`: `C:\DevCore\android-sdk`
- `Gradle`: `C:\DevCore\gradle-8.7\bin\gradle.bat`
- `Auto-grant permissions & Accessibility`: `vani-grant`
- `Build & install`: `vani-build <nextVerCode>` (must always increment above current phone `versionCode` for `adb install -r -g`)
- `Install existing APK`: `vani-install`
- `Live logs`: `vani-logs`
- `Fix corrupted Kotlin IC cache (after power cuts)`: `vani-clean`
- `TTS setting required on phone`: `adb shell settings put secure tts_default_synth com.google.android.tts`

## PowerShell Patch Pipeline (For Web/Chat AI Without Direct Disk Access)
1. **Inspect before patching:** Never guess file contents or anchors. First give a read-only PowerShell command to print exact line numbers of the target section.
2. **Single paste-ready patch blocks:** Deliver edits as one self-contained `& { ... }` PowerShell block using `[System.IO.File]::ReadAllText` / `WriteAllText` with `UTF8Encoding($false)` (no BOM), exact string anchors, and top-level `@'` / `'@` here-strings (never indent here-strings or nest triple backticks inside them).
3. **Auto-build & verify:** End every patch script with `vani-build <incrementedVerCode>` followed by `vani-logs`, plus a short verification checklist of exact phrases to test and expected log lines.
4. **If running inside a local coding agent (Claude Code / Cursor):** Edit files directly on disk, then run `vani-build <nextVerCode>` and verify logs.

## Hard Rules - Do Not Reintroduce These Regressions
1. **Never switch Soda to `EXTRA_SEGMENTED_SESSION` (`AMBIENT_CONTINUOUS`):** It degrades short command recognition (`flash on/off` -> `plus on/off`). Keep `AMBIENT_ONESHOT`.
2. **Never switch TTS back to VoxSherpa Kokoro-82M on CPU:** It adds 7-12s latency per utterance. Keep `com.google.android.tts` (or a fast VITS/Piper model).
3. **Never call `recognizer?.destroy()` inside `onPartialResults`:** Use `recognizer?.cancel()` to avoid Soda `CancellationException` deadlocks.
4. **Never add unguarded open small-talk streaming on Qwen 0.5B:** Speaker bleed triggers infinite self-chat loops.
5. **Never commit files > 50 MB** (no `.task` models, APKs, or large zips).
6. **Always increment `-PverCode=`** above the phone's installed `versionCode` so `adb install -r` succeeds.
7. **Keep home screen minimal:** No buttons, text labels, or permission dialogs in `MainActivity.kt`; surface diagnostics in logcat (`VaniUI`) and ADB scripts.

## End-of-Session Handoff Contract (Mandatory)
When the user says they are done, satisfied with a build, or ending the session:
1. Update the **Current Baseline** section in this `AGENTS.md` with the new verified `versionCode`, what changed, and any new gotchas.
2. Verify `git rev-parse --abbrev-ref HEAD` is `main` (not detached `HEAD`).
3. Unstage any file over 50 MB, commit with a clear `v<verCode>: ...` message, create/move tag `v<verCode>-stable`, and push both `main` and the tag to `origin`.
4. Confirm with `git log -1 --oneline` and `git status -sb`.

## Verified Checkpoint: v181 (v181-stable)
- **Verified baseline:** `versionCode=181` (Git tag: `v181-stable`, Moto G85 Android 16 / SDK 36, minSdk 26, targetSdk 34, ~63 MB APK).
- **Voice & Barge-In:** Exact verified `v175` `AMBIENT_ONESHOT` pipeline with 120ms full-duplex TTS barge-in, `recognizer?.cancel()`, fuzzy self-echo filter, and phonetic alias rescue (`BareMetalAudioPipe.kt` / `EXTRA_AUDIO_SOURCE` / `AMBIENT_CONTINUOUS` tested and removed after confirming speaker bleed regression).
- **Faster Build Pipeline:** Added `org.gradle.daemon=true`, `org.gradle.caching=true`, and `org.gradle.parallel=true` to `gradle.properties` and removed `--no-daemon` from `vani-build` in `C:\DevCore\vani-arm.ps1` (repeat release builds cut from ~2m+ to ~35-57s).
- **Automatic `vani-grant` & Accessibility Bind:** Reordered `vani-install` to force-stop `com.google.android.googlequicksearchbox` and `com.selfpatch.app` before calling `vani-grant`, added 700ms + 900ms settle delays around `accessibility_enabled 1`, and extended `MainActivity.kt` bind retries to 22 attempts so auto-start succeeds without manual `vani-grant`.
- **UI:** Upgraded `OrbView.kt` to dual-ring plasma-core liquid-metal orb (outer orbital energy arcs + inner core ring, zero per-frame allocations).
