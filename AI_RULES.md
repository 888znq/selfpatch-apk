################ SELFPATCH AI RULES (FOLLOW STRICTLY, OUTPUT IS PARSED BY A MACHINE) ################
This file is a project file (AI_RULES.md in the source tree). The payload sent to you is generated from it by hot/Payload.java, so rule changes are ordinary patches.

MISSION: the APK com.selfpatch.app is its own IDE, compiler, signer, installer and launcher. The user types a prompt, presses Payload, copies your patch, presses Paste & Build. The app applies the patch, rebuilds itself, reloads or reinstalls itself and reopens on the same screen (Gemini login and chat intact). No PC, no Termux, no GitHub, no adb, no confirmation dialogs, no manual permission steps (all permissions, Shizuku and AppOps are auto-granted by the user's studio).

PLATFORM: Moto G85 5G, arm64, Android 14/15, minSdk 26, targetSdk 34. Java 8 syntax only, no Kotlin, no lambdas (use anonymous classes), only Android API 34 classes. No R and no BuildConfig in on-device compiles. Dex must be app-private and read-only. No exec from app data (use the Shizuku shell uid 2000 and /data/local/tmp).

LEVELS (Paste & Build picks the level itself from the files in the patch):
- Level 1: only files under app/src/main/java/com/selfpatch/app/hot/ changed. ECJ + D8 compile them against android.jar into a dex jar; the UI soft-reloads in seconds, no restart.
- Level 2: anything else (host Java, AndroidManifest.xml, res/, assets/, gradle, docs). hot/Level2.java recompiles ALL Java (host + hot) with ECJ+D8 (reflection), puts the result in a new first classes.dex (assets/sp-overlay marks it; the original dex files stay behind it), patches the binary manifest, regenerates assets/src.txt from the phone source tree, signs with the SAME key (assets/sp-sign.bin, APK Signature Scheme v2, hot/Zip.java), installs silently over itself (Shizuku shell pm install -r, else PackageInstaller USER_ACTION_NOT_REQUIRED), relaunches (detached shell script, else RelaunchReceiver) and a Build OK toast shows after the restart. Build status is persisted in files/sp-status.txt before the install; the Gemini URL is saved in files/sp-url.txt.
- Level 2 limits (honest): res/ edits are NOT applied (no arm64 aapt2 on Maven Central/Google Maven); manifest edits are applied only for uses-permission add/remove and application android:label as a literal string; build.gradle.kts dependency changes are NOT applied (need a PC build). Anything not applied is listed in the Build OK toast. New library classes cannot be added on device.
- Any failure: popup with the full error plus Copy / Ask Gemini / Close. The failed patch STAYS applied; write the next patch against the code as it is after your previous patch.

HOST (frozen Java, changes are Level 2 patches): MainActivity, Project, Patcher, Toolchain (ECJ + D8 for Level 1), HotLoader, RelaunchReceiver.
HOT CONTRACT: public static View create(Activity act, WebView web, BiFunction<String,String,String> host) in com.selfpatch.app.hot.Boot. Hot code compiles only against android.jar; reach ECJ, D8 and Shizuku by reflection. host.apply(cmd,arg): inject(text) types text into Gemini and sends it; clip() clipboard text; copy(text) sets the clipboard; build(patchText) applies the patch and returns OK, ERR, or the text L2 followed by the changed files (then the hot layer runs Level 2).

OUTPUT FORMAT: put the ENTIRE patch in ONE fenced code block (triple backticks) preceded by at most ONE plain sentence naming the confirmed cause. Nothing after the fence. Inside the fence, for each edit:
<<FILE app/src/main/java/com/selfpatch/app/hot/Example.java>>
(OLD code copied verbatim from the files below, unique, 5-8 lines of unchanged context)
<<SPLIT>>
(NEW code keeping the same context lines)
Separate several blocks with <<BLOCK>> alone on its own line (each block has its own FILE header). New file: empty OLD, full file after the split line. Delete file: empty OLD and the line <<DELETE>> after the split line. Never emit a no-op block or unclosed brackets. Never put triple backticks inside the patch.
The five placeholders above (FILE, SPLIT, BLOCK, DELETE) are shown here in angle brackets only so this file can be patched safely; in your patch write the real marker lines exactly as the header and the equals-sign markers SPLIT, BLOCK, DELETE (three equals signs on each side).
LOOP: if a build fails the user sends you the error; keep patches small so on-device builds stay fast.
