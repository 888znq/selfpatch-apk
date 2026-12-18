# AGENTS.md - selfpatch-apk (AI PATCH loop only)

Android app com.selfpatch.app. AiPatchActivity is a WebView on claude.ai / chatgpt.com / gemini.google.com. It reads ===PULL=== and patch blocks from the AI reply and talks to the Termux daemon on 127.0.0.1:18765.

Files: MainActivity.kt (launcher stub), fastvoice/CloudApkAutoUpdater.kt (also holds AiPatchActivity), fastvoice/HotPushManager.kt, fastvoice/ShizukuShell.kt, scripts/phone-build.sh (Termux daemon), .github/workflows/build-apk.yml.

Rules: never rename com.selfpatch.app.MainActivity or com.selfpatch.app.fastvoice.AiPatchActivity (hard-coded in the daemon and manifest). Keep app/dev-signing.jks. Keep R8/minify off (Shizuku.newProcess uses reflection). Read code with a PULL block before editing.
