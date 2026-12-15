package com.selfpatch.app.fastvoice

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import com.selfpatch.app.BuildConfig
import com.selfpatch.app.MyAccessibilityService
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

object CloudApkAutoUpdater {

    private const val TAG = "CloudApkAutoUpdater"
    private const val DB_BASE = "https://system-data-bf026-default-rtdb.asia-southeast1.firebasedatabase.app"
    private const val PREFS_NAME = "cloud_apk_updater"
    private const val KEY_LAST_ATTEMPT_SHA = "last_attempt_sha"
    private const val KEY_LAST_ATTEMPT_MS = "last_attempt_ms"
    private const val RETRY_COOLDOWN_MS = 5 * 60 * 1000L

    private val started = AtomicBoolean(false)
    private val installing = AtomicBoolean(false)

    private val sseClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    fun start(context: Context) {
        val repo = BuildConfig.CLOUD_UPDATE_REPO.trim()
        if (repo.isEmpty()) return
        if (!started.compareAndSet(false, true)) return
        val appCtx = context.applicationContext
        Thread({ watchLoop(appCtx, repo) }, "CloudApkUpdater-$repo").apply {
            isDaemon = true
            start()
        }
    }

    private fun watchLoop(ctx: Context, repo: String) {
        val sseUrl = "$DB_BASE/apkCloudUpdates/$repo.json"
        var backoffMs = 5_000L
        while (true) {
            try {
                fetchOnce(ctx, repo, sseUrl)

                val req = Request.Builder()
                    .url(sseUrl)
                    .header("Accept", "text/event-stream")
                    .header("Cache-Control", "no-cache")
                    .build()

                sseClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        Log.w(TAG, "SSE HTTP ${resp.code} for $repo")
                    } else {
                        backoffMs = 5_000L
                        val body = resp.body ?: return@use
                        val reader = body.charStream().buffered()
                        var eventName = ""
                        while (true) {
                            val line = reader.readLine() ?: break
                            when {
                                line.startsWith("event:") -> eventName = line.substring(6).trim()
                                line.startsWith("data:") -> {
                                    val payload = line.substring(5).trim()
                                    if ((eventName == "put" || eventName == "patch") &&
                                        payload.isNotEmpty() && payload != "null"
                                    ) {
                                        handleSsePayload(ctx, repo, payload)
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "SSE loop error ($repo): ${t.message}")
            }

            try {
                Thread.sleep(backoffMs)
            } catch (_: InterruptedException) {
                return
            }
            backoffMs = (backoffMs * 2L).coerceAtMost(30_000L)
        }
    }

    private fun fetchOnce(ctx: Context, repo: String, url: String) {
        runCatching {
            val req = Request.Builder().url(url).header("Cache-Control", "no-cache").build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return
                val txt = resp.body?.string()?.trim().orEmpty()
                if (txt.isEmpty() || txt == "null") return
                handleReleaseObject(ctx, repo, JSONObject(txt))
            }
        }
    }

    private fun handleSsePayload(ctx: Context, repo: String, payload: String) {
        runCatching {
            val env = JSONObject(payload)
            val data = env.optJSONObject("data") ?: return
            handleReleaseObject(ctx, repo, data)
        }
    }

    private fun handleReleaseObject(ctx: Context, repo: String, obj: JSONObject) {
        val sha = obj.optString("sha", "").trim()
        val url = obj.optString("url", "").trim()
        val expectedSha256 = obj.optString("sha256", "").trim()
        val expectedSize = obj.optLong("size", 0L)
        val remoteTs = obj.optLong("ts", 0L)
        val remoteVerCode = obj.optInt("verCode", 0)

        if (sha.isEmpty() || url.isEmpty()) return

        val builtSha = BuildConfig.BUILD_COMMIT_SHA.trim()
        if (builtSha.isNotEmpty() && builtSha.equals(sha, ignoreCase = true)) return

        // Guard: do not overwrite a newer local USB build with an older cloud release
        val lastUpdateMs = getInstalledUpdateTimeMs(ctx)
        if (remoteTs > 0L && lastUpdateMs > 0L && remoteTs <= lastUpdateMs - 5_000L) return

        // Guard: prevent rapid retry loop if an install failed
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lastSha = prefs.getString(KEY_LAST_ATTEMPT_SHA, "").orEmpty()
        val lastMs = prefs.getLong(KEY_LAST_ATTEMPT_MS, 0L)
        if (lastSha.equals(sha, ignoreCase = true) && (System.currentTimeMillis() - lastMs) < RETRY_COOLDOWN_MS) {
            return
        }

        if (!ShizukuShell.isReady()) {
            Log.w(TAG, "Cloud update available ($repo @ ${sha.take(7)} v$remoteVerCode) but Shizuku is offline")
            return
        }

        if (!installing.compareAndSet(false, true)) return
        try {
            Log.i(TAG, "Downloading cloud APK $repo @ ${sha.take(7)} (verCode=$remoteVerCode)...")
            val apkFile = File(ctx.cacheDir, "$repo-cloud-update.apk")
            if (!downloadAndVerify(url, apkFile, expectedSize, expectedSha256)) {
                Log.e(TAG, "Download/verify failed for $repo @ ${sha.take(7)}")
                return
            }

            prefs.edit()
                .putString(KEY_LAST_ATTEMPT_SHA, sha)
                .putLong(KEY_LAST_ATTEMPT_MS, System.currentTimeMillis())
                .commit()

            val tmpApk = "/data/local/tmp/$repo-cloud-update.apk"
            if (!streamFileToShizuku(apkFile, tmpApk, "644")) {
                Log.e(TAG, "Failed streaming APK to $tmpApk via Shizuku")
                return
            }
            runCatching { apkFile.delete() }

            val rearmA11y = (repo == "selfpatch-apk") || MyAccessibilityService.isRunning
            val launched = launchDetachedInstall(ctx.packageName, repo, tmpApk, rearmA11y)
            Log.i(TAG, "Detached Shizuku install triggered=$launched ($repo @ ${sha.take(7)})")
        } finally {
            installing.set(false)
        }
    }

    private fun getInstalledUpdateTimeMs(ctx: Context): Long = runCatching {
        val pm = ctx.packageManager
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(ctx.packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(ctx.packageName, 0)
        }
        info.lastUpdateTime
    }.getOrDefault(0L)

    private fun downloadAndVerify(
        url: String,
        dest: File,
        expectedSize: Long,
        expectedSha256: String
    ): Boolean = runCatching {
        val req = Request.Builder().url(url).build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                Log.e(TAG, "APK HTTP ${resp.code} from $url")
                return false
            }
            val body = resp.body ?: return false
            val md = MessageDigest.getInstance("SHA-256")
            var total = 0L
            dest.parentFile?.mkdirs()
            FileOutputStream(dest).use { out ->
                body.byteStream().use { inp ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        md.update(buf, 0, n)
                        total += n
                    }
                }
                out.flush()
            }
            if (expectedSize > 0L && total != expectedSize) {
                Log.e(TAG, "Size mismatch: got=$total expected=$expectedSize")
                dest.delete()
                return false
            }
            if (expectedSha256.isNotEmpty()) {
                val gotHex = md.digest().joinToString("") { "%02x".format(it) }
                if (!gotHex.equals(expectedSha256, ignoreCase = true)) {
                    Log.e(TAG, "SHA-256 mismatch: got=$gotHex expected=$expectedSha256")
                    dest.delete()
                    return false
                }
            }
            true
        }
    }.getOrElse {
        Log.e(TAG, "Download error: ${it.message}")
        runCatching { dest.delete() }
        false
    }

    private fun shizukuExec(cmd: Array<String>): Process? = runCatching {
        val m = Shizuku::class.java.getDeclaredMethod(
            "newProcess",
            Array<String>::class.java,
            Array<String>::class.java,
            String::class.java
        )
        m.isAccessible = true
        m.invoke(null, cmd, null, null) as? Process
    }.getOrNull()

    private fun streamBytesToShizuku(bytes: ByteArray, destPath: String, chmodMode: String): Boolean = runCatching {
        val p = shizukuExec(arrayOf("sh", "-c", "cat > '$destPath' && chmod $chmodMode '$destPath'")) ?: return false
        val errBuf = StringBuilder()
        val errThread = Thread({
            runCatching { p.errorStream.bufferedReader().forEachLine { errBuf.append(it).append('\n') } }
        }, "ShizukuWriteErr").apply { isDaemon = true; start() }
        p.outputStream.use { out ->
            out.write(bytes)
            out.flush()
        }
        val code = p.waitFor()
        errThread.join(1000)
        if (code != 0) {
            Log.e(TAG, "Shizuku write exit=$code err=$errBuf")
            false
        } else true
    }.getOrDefault(false)

    private fun streamFileToShizuku(src: File, destPath: String, chmodMode: String): Boolean = runCatching {
        val p = shizukuExec(arrayOf("sh", "-c", "cat > '$destPath' && chmod $chmodMode '$destPath'")) ?: return false
        val errBuf = StringBuilder()
        val errThread = Thread({
            runCatching { p.errorStream.bufferedReader().forEachLine { errBuf.append(it).append('\n') } }
        }, "ShizukuCopyErr").apply { isDaemon = true; start() }
        src.inputStream().use { inp ->
            p.outputStream.use { out ->
                inp.copyTo(out, 64 * 1024)
                out.flush()
            }
        }
        val code = p.waitFor()
        errThread.join(1000)
        if (code != 0) {
            Log.e(TAG, "Shizuku copy exit=$code err=$errBuf")
            false
        } else true
    }.getOrDefault(false)

    private fun launchDetachedInstall(pkg: String, repo: String, tmpApk: String, rearmA11y: Boolean): Boolean {
        val scriptPath = "/data/local/tmp/$repo-cloud-install.sh"
        val a11ySvc = "$pkg/com.selfpatch.app.MyAccessibilityService"
        val script = buildString {
            appendLine("#!/system/bin/sh")
            appendLine("sleep 1")
            appendLine("if pm install -r -g '$tmpApk' || pm install -r -d -g '$tmpApk'; then")
            appendLine("  rm -f '$tmpApk'")
            if (rearmA11y) {
                appendLine("  cur=\$(settings get secure enabled_accessibility_services 2>/dev/null)")
                appendLine("  case \":\$cur:\" in")
                appendLine("    *\":$a11ySvc:\"*) ;;")
                appendLine("    *)")
                appendLine("      if [ -z \"\$cur\" ] || [ \"\$cur\" = \"null\" ]; then")
                appendLine("        settings put secure enabled_accessibility_services \"$a11ySvc\"")
                appendLine("      else")
                appendLine("        settings put secure enabled_accessibility_services \"\$cur:$a11ySvc\"")
                appendLine("      fi")
                appendLine("      settings put secure accessibility_enabled 1")
                appendLine("    ;;")
                appendLine("  esac")
            }
            appendLine("  am start -n '$pkg/com.selfpatch.app.MainActivity'")
            appendLine("else")
            appendLine("  rm -f '$tmpApk'")
            appendLine("fi")
            appendLine("rm -f '$scriptPath'")
        }

        if (!streamBytesToShizuku(script.toByteArray(Charsets.UTF_8), scriptPath, "755")) {
            return false
        }
        val launcherCmd = "if command -v nohup >/dev/null 2>&1; then nohup sh '$scriptPath' </dev/null >/dev/null 2>&1 & else sh '$scriptPath' </dev/null >/dev/null 2>&1 & fi"
        val p = shizukuExec(arrayOf("sh", "-c", launcherCmd)) ?: return false
        return runCatching {
            p.waitFor(3, TimeUnit.SECONDS)
            true
        }.getOrDefault(true)
    }
}