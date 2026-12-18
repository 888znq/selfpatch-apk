package com.selfpatch.app.fastvoice

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.animation.LinearInterpolator
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.selfpatch.app.BuildConfig
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import rikka.shizuku.Shizuku
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

object CloudApkAutoUpdater {

    private const val TAG = "CloudApkAutoUpdater"
    private const val DB_BASE = "https://system-data-bf026-default-rtdb.asia-southeast1.firebasedatabase.app"
    private const val PREFS_NAME = "cloud_apk_updater"
    private const val KEY_LAST_ATTEMPT_SHA = "last_attempt_sha"
    private const val KEY_LAST_ATTEMPT_MS = "last_attempt_ms"
    private const val RETRY_COOLDOWN_MS = 5 * 60 * 1000L

    private val started = AtomicBoolean(false)
    private val installing = AtomicBoolean(false)

    @Volatile
    var onStatus: ((stage: String, pct: Int, detail: String, isError: Boolean) -> Unit)? = null

    private fun emitStatus(stage: String, pct: Int, detail: String, isError: Boolean = false) {
        runCatching { onStatus?.invoke(stage, pct, detail, isError) }
    }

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

    private val localCheckClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(1, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .callTimeout(3, TimeUnit.SECONDS)
            .build()
    }

    private fun hasLocalUnpushedCommits(): Boolean = runCatching {
        val req = Request.Builder().url("http://127.0.0.1:18765/health").build()
        localCheckClient.newCall(req).execute().use { r ->
            if (!r.isSuccessful) return false
            val obj = JSONObject(r.body?.string().orEmpty())
            obj.optInt("unpushedCount", 0) > 0 || obj.optBoolean("building", false)
        }
    }.getOrDefault(false)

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

    fun checkNow(context: Context) {
        val repo = BuildConfig.CLOUD_UPDATE_REPO.trim()
        if (repo.isEmpty()) return
        val appCtx = context.applicationContext
        Thread({
            fetchOnce(appCtx, repo, "$DB_BASE/apkCloudUpdates/$repo.json")
        }, "CloudApkCheckNow-$repo").apply {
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
            try { Thread.sleep(backoffMs) } catch (_: InterruptedException) { return }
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

        if (BuildConfig.VERSION_NAME.contains(".local-") && hasLocalUnpushedCommits()) {
            Log.i(TAG, "Skipping cloud update ${sha.take(7)}: local repo has unpushed commits or active build")
            return
        }

        val lastUpdateMs = getInstalledUpdateTimeMs(ctx)
        if (remoteTs > 0L && lastUpdateMs > 0L && remoteTs <= lastUpdateMs - 5_000L) {
            emitStatus("LIVE", 100, "SKIP ${sha.take(7)}: push ts $remoteTs <= installed ts $lastUpdateMs")
            return
        }

        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lastSha = prefs.getString(KEY_LAST_ATTEMPT_SHA, "").orEmpty()
        val lastMs = prefs.getLong(KEY_LAST_ATTEMPT_MS, 0L)
        if (lastSha.equals(sha, ignoreCase = true) && (System.currentTimeMillis() - lastMs) < RETRY_COOLDOWN_MS) {
            emitStatus("LIVE", 100, "SKIP ${sha.take(7)}: retry cooldown active (already attempted)")
            return
        }

        if (!ShizukuShell.isReady()) {
            Log.w(TAG, "Cloud update available ($repo @ ${sha.take(7)} v$remoteVerCode) but Shizuku is offline")
            emitStatus("LIVE", 90, "Update ${sha.take(7)} found but Shizuku is OFFLINE or permission not granted", true)
            return
        }

        if (!installing.compareAndSet(false, true)) return
        try {
            emitStatus("LIVE", 90, "Downloading cloud APK ${sha.take(7)}...")
            val apkFile = File(ctx.cacheDir, "$repo-cloud-update.apk")
            if (!downloadAndVerify(url, apkFile, expectedSize, expectedSha256)) {
                emitStatus("LIVE", 95, "Cloud APK download/verify failed (${sha.take(7)})", true)
                return
            }
            prefs.edit()
                .putString(KEY_LAST_ATTEMPT_SHA, sha)
                .putLong(KEY_LAST_ATTEMPT_MS, System.currentTimeMillis())
                .commit()

            val tmpApk = "/data/local/tmp/$repo-cloud-update.apk"
            if (!streamFileToShizuku(apkFile, tmpApk, "644")) {
                emitStatus("LIVE", 97, "Shizuku stream failed for ${sha.take(7)}", true)
                return
            }
            runCatching { apkFile.delete() }

            emitStatus("LIVE", 99, "Installing v$remoteVerCode via Shizuku...")
            val launched = launchDetachedInstall(ctx.packageName, repo, tmpApk)
            if (!launched) {
                emitStatus("LIVE", 98, "Install script could not be launched via Shizuku", true)
            } else {
                // Diagnostics: on a successful install this process gets killed by the update itself.
                // If we are still alive after the script finishes, show the pm install log on screen.
                val logPath = "/data/local/tmp/$repo-cloud-install.log"
                var waited = 0
                var lastTxt = ""
                while (waited < 60) {
                    try { Thread.sleep(2000L) } catch (_: InterruptedException) { break }
                    waited += 2
                    lastTxt = readShizukuFile(logPath)?.trim().orEmpty()
                    if (lastTxt.contains("DONE ok=")) break
                }
                val tail = lastTxt.takeLast(350).replace('\n', ' ')
                when {
                    lastTxt.contains("DONE ok=0") -> emitStatus("LIVE", 98, "INSTALL FAILED: $tail", true)
                    lastTxt.isEmpty() -> emitStatus("LIVE", 98, "Install script left no log (script never ran?)", true)
                    !lastTxt.contains("DONE ok=") -> emitStatus("LIVE", 98, "Install still pending after 60s: $tail", true)
                }
            }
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

    private fun downloadAndVerify(url: String, dest: File, expectedSize: Long, expectedSha256: String): Boolean = runCatching {
        val req = Request.Builder().url(url).build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return false
            val body = resp.body ?: return false
            val totalExpected = if (expectedSize > 0L) expectedSize else body.contentLength()
            val md = MessageDigest.getInstance("SHA-256")
            var total = 0L
            var lastReportedPct = -1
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
                        if (totalExpected > 0L) {
                            val dlPct = ((total * 100L) / totalExpected).toInt().coerceIn(0, 100)
                            if (dlPct >= lastReportedPct + 15 || dlPct == 100) {
                                lastReportedPct = dlPct
                                emitStatus("LIVE", 90 + (dlPct * 6) / 100, "Downloading APK $dlPct%...")
                            }
                        }
                    }
                }
                out.flush()
            }
            if (expectedSize > 0L && total != expectedSize) { dest.delete(); return false }
            if (expectedSha256.isNotEmpty()) {
                val gotHex = md.digest().joinToString("") { "%02x".format(it) }
                if (!gotHex.equals(expectedSha256, ignoreCase = true)) { dest.delete(); return false }
            }
            true
        }
    }.getOrElse {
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

    fun readShizukuFile(path: String): String? = runCatching {
        if (!ShizukuShell.isReady()) return null
        val p = shizukuExec(arrayOf("sh", "-c", "cat '$path' 2>/dev/null")) ?: return null
        try {
            val text = p.inputStream.bufferedReader().use { it.readText() }
            p.waitFor(2, TimeUnit.SECONDS)
            text.takeIf { it.isNotBlank() }
        } finally {
            runCatching { p.destroy() }
        }
    }.getOrNull()

    private fun streamBytesToShizuku(bytes: ByteArray, destPath: String, chmodMode: String): Boolean = runCatching {
        val p = shizukuExec(arrayOf("sh", "-c", "cat > '$destPath' && chmod $chmodMode '$destPath'")) ?: return false
        p.outputStream.use { it.write(bytes); it.flush() }
        p.waitFor() == 0
    }.getOrDefault(false)

    private fun streamFileToShizuku(src: File, destPath: String, chmodMode: String): Boolean = runCatching {
        val p = shizukuExec(arrayOf("sh", "-c", "cat > '$destPath' && chmod $chmodMode '$destPath'")) ?: return false
        src.inputStream().use { inp -> p.outputStream.use { out -> inp.copyTo(out, 64 * 1024); out.flush() } }
        p.waitFor() == 0
    }.getOrDefault(false)

    private fun launchDetachedInstall(pkg: String, repo: String, tmpApk: String): Boolean {
        val scriptPath = "/data/local/tmp/$repo-cloud-install.sh"
        val lg = "/data/local/tmp/$repo-cloud-install.log"
        val script = buildString {
            appendLine("#!/system/bin/sh")
            appendLine("sleep 1")
            appendLine("OK=0")
            appendLine("echo 'install start' > '$lg'")
            appendLine("dumpsys package '$pkg' | grep -m1 versionCode >>'$lg' 2>&1")
            appendLine("if pm install -r -g '$tmpApk' >>'$lg' 2>&1 || pm install -r -d -g '$tmpApk' >>'$lg' 2>&1; then")
            appendLine("  OK=1")
            appendLine("elif grep -q -e INCOMPATIBLE -e 'signatures do not match' -e SIGNATURE '$lg'; then")
            appendLine("  echo 'signature mismatch -> uninstall + clean install' >>'$lg'")
            appendLine("  pm uninstall '$pkg' >>'$lg' 2>&1")
            appendLine("  if pm install -g '$tmpApk' >>'$lg' 2>&1; then OK=1; fi")
            appendLine("fi")
            appendLine("rm -f '$tmpApk'")
            appendLine("if [ \"\$OK\" = 1 ]; then")
            appendLine("  sleep 2")
            appendLine("  am start -n '$pkg/com.selfpatch.app.MainActivity' >>'$lg' 2>&1")
            appendLine("fi")
            appendLine("echo \"DONE ok=\$OK\" >>'$lg'")
            appendLine("rm -f '$scriptPath'")
        }
        if (!streamBytesToShizuku(script.toByteArray(Charsets.UTF_8), scriptPath, "755")) return false
        val launcherCmd = "if command -v nohup >/dev/null 2>&1; then nohup sh '$scriptPath' </dev/null >/dev/null 2>&1 & else sh '$scriptPath' </dev/null >/dev/null 2>&1 & fi"
        val p = shizukuExec(arrayOf("sh", "-c", launcherCmd)) ?: return false
        return runCatching { p.waitFor(3, TimeUnit.SECONDS); true }.getOrDefault(true)
    }
}

class AiPatchActivity : Activity() {

    companion object {
        private const val REPO = "888znq/selfpatch-apk"
        private const val PREFS = "ai_patch"
        private const val LOCAL_BASE = "http://127.0.0.1:18765"
        private const val MAX_AUTO_RETRIES = 3
        private val STAGES = listOf("PULL", "AI", "CHECK", "BUILD", "LIVE")

        fun attach(host: Activity) {
            val dp = host.resources.displayMetrics.density
            val button = Button(host).apply {
                text = "AI PATCH"
                setOnClickListener { host.startActivity(Intent(host, AiPatchActivity::class.java)) }
            }
            val lp = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END
            )
            lp.setMargins(0, 0, (12 * dp).toInt(), (72 * dp).toInt())
            host.addContentView(button, lp)

            val prefs = host.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val from = prefs.getString("reopen_from", null)
            if (from != null && from != BuildConfig.BUILD_COMMIT_SHA) {
                prefs.edit().remove("reopen_from").apply()
                host.startActivity(Intent(host, AiPatchActivity::class.java))
            }
        }
    }

    private val eq = "=".repeat(3)
    private val pullStart = "${eq}PULL$eq"
    private val pullEnd = "${eq}END_PULL$eq"
    private val splitMark = "${eq}SPLIT$eq"
    private val blockMark = "${eq}BLOCK$eq"
    private val endMark = "${eq}END_PATCH$eq"
    private val fileTag = "=".repeat(4) + " FILE: "
    private val fileTail = " " + "=".repeat(4)

    private val hosts = setOf("claude.ai", "chatgpt.com", "chat.openai.com", "gemini.google.com", "aistudio.google.com")
    private fun isAiHost(url: String?): Boolean {
        val h = Uri.parse(url ?: "").host?.lowercase(Locale.US) ?: return false
        return hosts.any { h == it || h.endsWith(".$it") }
    }
    private var startMsgCount = 0
    private var awaitingStartReady = false
    private var lastDiagKey = ""
    private var lastIdleTicks = 0
    private val codeExt = listOf(".kt", ".kts", ".xml", ".js", ".html", ".css", ".json", ".yml", ".properties", ".sh")
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val prefs by lazy { getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private val http by lazy { OkHttpClient.Builder().callTimeout(45, TimeUnit.SECONDS).build() }
    private val localHttp by lazy {
        OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()
    }
    private val ui = Handler(Looper.getMainLooper())
    private val seenSigs = HashSet<String>()
    private val logLines = ArrayList<String>()
    private val watchGen = AtomicInteger(0)

    private lateinit var web: WebView
    private lateinit var bottomDock: FrameLayout
    private lateinit var barFillWrap: FrameLayout
    private lateinit var barFillBg: View
    private lateinit var barTopEdge: View
    private lateinit var shimmerView: View
    private lateinit var localPill: TextView
    private lateinit var gitPill: TextView
    private lateinit var stageNoteView: TextView
    private val stageViews = LinkedHashMap<String, TextView>()
    private lateinit var errBanner: LinearLayout
    private lateinit var errTextView: TextView
    private lateinit var logDrawer: LinearLayout
    private lateinit var logTextView: TextView
    private lateinit var logScrollView: ScrollView
    private lateinit var logBtn: Button
    private lateinit var pushBtn: Button
    private lateinit var revertBtn: Button

    private var auto = true
    private var lastSig = ""
    private var lastLogKey = ""
    private var lastErrFull = ""
    private var currentStage = ""
    private var currentPct = 0
    private var isRunning = false
    private var isDone = false
    private var isError = false
    private var statusNote = "Ready"
    private var stageStartedMs = 0L
    private var lastStreamLen = -1
    private var lastStreamCount = -1
    private var streamTicks = 0
    private var autoRetryCount = 0
    private var barWidthAnim: ValueAnimator? = null
    private var shimmerAnim: ObjectAnimator? = null
    private var launchedTermuxActivityOnce = false
    private var daemonAutoStarting = false

    @Volatile private var localReady = false
    @Volatile private var gitReady = false
    @Volatile private var unpushedCount = 0
    @Volatile private var remoteShort = "origin"
    @Volatile private var isPushing = false
    @Volatile private var busy = false

    private val readJs = """
        (function(){
          try{
            function isVis(el){
              if(!el)return false;
              var r=el.getBoundingClientRect();
              if(r.width<=0||r.height<=0)return false;
              var cs=window.getComputedStyle(el);
              return cs.display!=='none'&&cs.visibility!=='hidden'&&cs.opacity!=='0';
            }
            function isUserNode(el){
              return !!(el&&el.closest&&(
                el.closest('[data-message-author-role="user"]')||
                el.closest('user-query')||
                el.closest('.font-user-message')||
                el.closest('[data-testid="user-message"]')
              ));
            }
            var stopSels=[
              'button[aria-label="Stop response"]',
              'button[aria-label="Stop Response"]',
              'button[aria-label="Stop generating"]',
              'button[aria-label="Stop streaming"]',
              'button[aria-label*="Stop" i]',
              'button[data-testid="stop-button"]',
              'button.stop-button',
              '[data-is-streaming="true"]'
            ];
            var busy=false;
            for(var si=0;si<stopSels.length;si++){
              var sb=document.querySelectorAll(stopSels[si]);
              for(var sj=0;sj<sb.length;sj++){
                if(isVis(sb[sj])){busy=true;break;}
              }
              if(busy)break;
            }
            var L=[
              'model-response',
              '.model-response-text',
              '.font-claude-response',
              '.font-claude-message',
              '[data-is-streaming]',
              '[data-message-author-role="assistant"]',
              '[data-test-render-count] .standard-markdown',
              'message-content',
              '.response-container',
              'article[data-testid^="conversation-turn-"]'
            ];
            var els=[];
            var matchedSel='';
            for(var i=0;i<L.length;i++){
              var q=document.querySelectorAll(L[i]);
              var filtered=[];
              for(var k=0;k<q.length;k++){
                if(!isUserNode(q[k])&&isVis(q[k]))filtered.push(q[k]);
              }
              if(filtered.length){els=filtered;matchedSel=L[i];break;}
            }
            var el=els.length?els[els.length-1]:null;
            var codes=[];
            var text='';
            if(el){
              var nodes=el.querySelectorAll('pre code');
              if(!nodes.length)nodes=el.querySelectorAll('pre');
              codes=[].map.call(nodes,function(n){return n.textContent||'';});
              text=(el.innerText||el.textContent||'');
            }
            var allPre=document.querySelectorAll('pre code, pre');
            var globalCodes=[];
            for(var p=0;p<allPre.length;p++){
              var pn=allPre[p];
              if(isUserNode(pn))continue;
              var pt=pn.textContent||'';
              if(pt.indexOf('path:10-80')>=0||pt.indexOf('OLD_LINES_HERE')>=0||pt.indexOf('You are patching the Android repo')>=0)continue;
              if(pt.indexOf('===PULL===')>=0||pt.indexOf('==== FILE:')>=0){
                globalCodes.push(pt);
              }
            }
            var bodyTail='';
            if(!el&&globalCodes.length){
              bodyTail=(document.body.innerText||'').slice(-8000);
            }
            return JSON.stringify({
              text:text,
              codes:codes,
              globalCodes:globalCodes,
              bodyTail:bodyTail,
              busy:busy,
              n:els.length,
              len:text.length,
              sel:matchedSel,
              sendState:(window.__spSend&&window.__spSend.state)||''
            });
          }catch(e){
            return JSON.stringify({err:String(e)});
          }
        })()
    """.trimIndent()

    private val sendJs = """
        function(t){
          try{
            function isVis(el){
              if(!el)return false;
              var r=el.getBoundingClientRect();
              if(r.width<=0||r.height<=0)return false;
              var cs=window.getComputedStyle(el);
              return cs.display!=='none'&&cs.visibility!=='hidden'&&cs.opacity!=='0';
            }
            var inSels=[
              'div.ProseMirror[contenteditable="true"]',
              'rich-textarea div.ql-editor',
              'div.ql-editor[contenteditable="true"]',
              '#prompt-textarea',
              'textarea[data-id="root"]',
              'textarea[placeholder]',
              '[contenteditable="true"][role="textbox"]',
              '[contenteditable="true"]'
            ];
            var el=null;
            for(var i=0;i<inSels.length;i++){
              var cand=document.querySelectorAll(inSels[i]);
              for(var j=0;j<cand.length;j++){
                if(isVis(cand[j])){el=cand[j];break;}
              }
              if(el)break;
            }
            if(!el){
              window.__spSend={state:'noinput',ts:Date.now()};
              return 'noinput';
            }
            el.focus();
            var tag=(el.tagName||'').toUpperCase();
            if(tag==='TEXTAREA'||tag==='INPUT'){
              var proto=tag==='TEXTAREA'?window.HTMLTextAreaElement.prototype:window.HTMLInputElement.prototype;
              var setter=Object.getOwnPropertyDescriptor(proto,'value');
              if(setter&&setter.set){setter.set.call(el,t);}else{el.value=t;}
              el.dispatchEvent(new Event('input',{bubbles:true}));
              el.dispatchEvent(new Event('change',{bubbles:true}));
            }else{
              try{document.execCommand('selectAll',false,null);}catch(_e){}
              var okIns=false;
              try{okIns=document.execCommand('insertText',false,t);}catch(_e2){}
              var curLen=((el.innerText||el.textContent||'').trim()).length;
              if(!okIns||curLen<Math.min(12,t.trim().length)){
                el.textContent=t;
                try{
                  el.dispatchEvent(new InputEvent('input',{bubbles:true,cancelable:true,inputType:'insertText',data:t}));
                }catch(_e3){
                  el.dispatchEvent(new Event('input',{bubbles:true}));
                }
              }
            }
            window.__spSend={state:'clicking',ts:Date.now()};
            var btnSels=[
              'button[aria-label="Send message"]',
              'button[aria-label="Send Message"]',
              'button[aria-label="Send prompt"]',
              'button[aria-label="Send"]',
              'button[aria-label*="Send" i]',
              'button[aria-label*="Submit" i]',
              'button[data-testid="send-button"]',
              'button.send-button',
              'button.submit',
              'button[type="submit"]'
            ];
            var tries=0;
            function tryClick(){
              tries++;
              for(var bi=0;bi<btnSels.length;bi++){
                var bs=document.querySelectorAll(btnSels[bi]);
                for(var bj=bs.length-1;bj>=0;bj--){
                  var b=bs[bj];
                  var dis=!!b.disabled||b.getAttribute('aria-disabled')==='true';
                  if(!dis&&isVis(b)){
                    b.click();
                    window.__spSend={state:'sent',btn:(b.getAttribute('aria-label')||b.className||'btn'),ts:Date.now()};
                    return;
                  }
                }
              }
              if(tries<14){
                setTimeout(tryClick,220);
              }else{
                el.focus();
                el.dispatchEvent(new KeyboardEvent('keydown',{key:'Enter',code:'Enter',keyCode:13,which:13,bubbles:true,cancelable:true}));
                window.__spSend={state:'enter_fallback',ts:Date.now()};
              }
            }
            setTimeout(tryClick,280);
            return 'ok';
          }catch(e){
            window.__spSend={state:'err:'+String(e),ts:Date.now()};
            return 'err:'+String(e);
          }
        }
    """.trimIndent()

    private val poll = object : Runnable {
        override fun run() {
            if (auto && !busy && isAiHost(web.url)) {
                web.evaluateJavascript(readJs) { handleReply(it, false) }
            }
            ui.postDelayed(this, 1500)
        }
    }
    private val clockTick = object : Runnable {
        override fun run() {
            if (isRunning && stageStartedMs > 0L) {
                val sec = ((System.currentTimeMillis() - stageStartedMs) / 1000L).coerceAtLeast(0L)
                val ts = if (sec >= 60) "${sec / 60}m${"%02d".format(sec % 60)}s" else "${sec}s"
                stageNoteView.text = "$ts · $statusNote"
            }
            ui.postDelayed(this, 1000)
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun pillDrawable(fill: Int, stroke: Int, radiusDp: Int = 6): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(1), stroke)
        }

    private fun gradDrawable(colors: IntArray): GradientDrawable =
        GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, colors)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        web = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#0D1117"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = WebViewClient()
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)

        // 1. Collapsible EXTOS Log Drawer (#000432) with fallback manual Apply button
        logTextView = TextView(this).apply {
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        logScrollView = ScrollView(this).apply { addView(logTextView) }
        val logHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#00021C"))
            setPadding(dp(8), dp(4), dp(6), dp(4))
            addView(TextView(this@AiPatchActivity).apply {
                text = "LOGS (${BuildConfig.BUILD_COMMIT_SHA.take(7)})"
                setTextColor(Color.parseColor("#38BDF8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(makeSmallBtn("Apply", 0xFF065F46.toInt()) { manualScanNow() })
            addView(makeSmallBtn("Clear", 0xFF1E293B.toInt()) { logLines.clear(); logTextView.text = "" })
            addView(makeSmallBtn("Copy", 0xFF1E293B.toInt()) {
                copyText(logLines.joinToString("\n"))
                Toast.makeText(this@AiPatchActivity, "Logs copied", Toast.LENGTH_SHORT).show()
            })
            addView(makeSmallBtn("Hide", 0xFF1E293B.toInt()) { logDrawer.visibility = View.GONE })
        }
        logDrawer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#000432"))
            visibility = View.GONE
            addView(View(this@AiPatchActivity).apply { setBackgroundColor(Color.parseColor("#33FFFFFF")) },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)))
            addView(logHead)
            addView(logScrollView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(152)))
        }

        // 2. Red Error Banner (#C62828)
        errTextView = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        errBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#C62828"))
            setPadding(dp(8), dp(5), dp(6), dp(5))
            visibility = View.GONE
            addView(errTextView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(makeSmallBtn("Fix AI", 0xFF7F1D1D.toInt()) {
                send("The last patch/build failed. Inspect and fix this error, ending with $endMark:\n\n$lastErrFull")
                setPipelineState("AI", 28, "Sent error to AI for fix", running = true)
            })
            addView(makeSmallBtn("Copy", 0xFF7F1D1D.toInt()) {
                copyText(lastErrFull)
                Toast.makeText(this@AiPatchActivity, "Error copied", Toast.LENGTH_SHORT).show()
            })
            addView(makeSmallBtn("X", 0xFF7F1D1D.toInt()) { errBanner.visibility = View.GONE })
        }

        // 3. Readiness & Status Row (LOCAL / GIT pills + live note)
        localPill = TextView(this).apply {
            text = "● LOCAL"
            setTextColor(Color.parseColor("#FCD34D"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(6), dp(2), dp(6), dp(2))
            background = pillDrawable(0x4478350F, 0x66F59E0B, 4)
            setOnClickListener {
                Toast.makeText(this@AiPatchActivity, "Checking/starting Termux daemon...", Toast.LENGTH_SHORT).show()
                checkLocalHealth(autoStart = true)
            }
        }
        gitPill = TextView(this).apply {
            text = "● GIT"
            setTextColor(Color.parseColor("#FF80AB"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(6), dp(2), dp(6), dp(2))
            background = pillDrawable(0x7FE91E63, 0x7FFF80AB, 4)
            setOnClickListener { loadTokenFromFirebase(true) }
            // Animation test: the GIT pill pulses (fades in and out) forever.
            val pulseTarget = this
            ObjectAnimator.ofFloat(pulseTarget, "alpha", 1f, 0.3f).apply {
                duration = 900L
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                interpolator = LinearInterpolator()
            }.start()
        }
        stageNoteView = TextView(this).apply {
            text = "Ready ✦ v${BuildConfig.VERSION_NAME} · ${BuildConfig.BUILD_COMMIT_SHA.take(7)}"
            setTextColor(Color.parseColor("#FF2DAA"))
            // Animation test: the status text cycles between pink and cyan.
            val noteRef = this
            ValueAnimator.ofArgb(0xFFFF2DAA.toInt(), 0xFF00E5FF.toInt()).apply {
                duration = 1200L
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                addUpdateListener { noteRef.setTextColor(it.animatedValue as Int) }
            }.start()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.MONOSPACE
            gravity = Gravity.END
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(8), 0, 0, 0)
            setOnClickListener { toggleLogs() }
        }
        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#060911"))
            setPadding(dp(6), dp(2), dp(8), dp(2))
            addView(localPill)
            addView(gitPill, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                setMargins(dp(5), 0, 0, 0)
            })
            addView(stageNoteView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }

        // 4. Stage Progress Strip (PULL > AI > CHECK > BUILD > LIVE)
        val stageStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#090D16"))
            setPadding(dp(8), dp(1), dp(8), dp(2))
            setOnClickListener { toggleLogs() }
        }
        STAGES.forEachIndexed { idx, name ->
            if (idx > 0) {
                stageStrip.addView(TextView(this).apply {
                    text = " › "
                    setTextColor(Color.parseColor("#44FFFFFF"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
                    typeface = Typeface.MONOSPACE
                })
            }
            val tv = TextView(this).apply {
                text = name
                setTextColor(Color.parseColor("#59FFFFFF"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
                setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            }
            stageViews[name] = tv
            stageStrip.addView(tv)
        }

        // 5. Obsidian Slate Bottom Dock + Emerald Progress Fill + Shimmer
        barFillBg = View(this).apply {
            background = gradDrawable(intArrayOf(0xFF065F46.toInt(), 0xFF059669.toInt(), 0xFF10B981.toInt()))
        }
        barTopEdge = View(this).apply { setBackgroundColor(Color.parseColor("#34D399")) }
        shimmerView = View(this).apply {
            background = gradDrawable(intArrayOf(0x00FFFFFF, 0x48FFFFFF, 0x00FFFFFF))
            visibility = View.GONE
        }
        barFillWrap = FrameLayout(this).apply {
            addView(barFillBg, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            addView(barTopEdge, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, dp(2), Gravity.TOP))
            addView(shimmerView, FrameLayout.LayoutParams(dp(84), FrameLayout.LayoutParams.MATCH_PARENT))
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(5), dp(4), dp(5), dp(4))
        }
        fun addDockBtn(label: String, onTap: (Button) -> Unit): Button {
            val b = Button(this).apply {
                text = label
                isAllCaps = false
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
                setPadding(dp(9), dp(4), dp(9), dp(4))
                background = pillDrawable(0x660B1220, 0x38FFFFFF, 6)
                setOnClickListener { onTap(this) }
            }
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(32))
            lp.setMargins(0, 0, dp(5), 0)
            btnRow.addView(b, lp)
            return b
        }

        addDockBtn("Claude") { web.loadUrl("https://claude.ai/new") }
        addDockBtn("GPT") { web.loadUrl("https://chatgpt.com/") }
        addDockBtn("Gem") { web.loadUrl("https://gemini.google.com/app") }
        addDockBtn("Start") { startSession() }
        addDockBtn("Auto:ON") { b ->
            auto = !auto
            autoRetryCount = 0
            b.text = if (auto) "Auto:ON" else "Auto:OFF"
            b.background = pillDrawable(if (auto) 0x660B1220 else 0x885A1E1E.toInt(), 0x44FFFFFF, 6)
        }
        pushBtn = addDockBtn("Push") { triggerPush() }
        revertBtn = addDockBtn("Revert") { confirmRevert() }
        logBtn = addDockBtn("Logs") { toggleLogs() }
        addDockBtn("Key") { loadTokenFromFirebase(true) }
        updatePushButton()

        val dockScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(Color.TRANSPARENT)
            addView(btnRow)
        }

        bottomDock = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0D1117"))
            addView(barFillWrap, FrameLayout.LayoutParams(0, FrameLayout.LayoutParams.MATCH_PARENT))
            addView(View(this@AiPatchActivity).apply { setBackgroundColor(Color.parseColor("#24FFFFFF")) },
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, dp(1), Gravity.TOP))
            addView(dockScroll, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            addOnLayoutChangeListener { _, l, _, r, _, ol, _, or, _ ->
                if ((r - l) != (or - ol)) applyBarWidth(currentPct, false)
            }
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            setBackgroundColor(Color.parseColor("#0D1117"))
            addView(web, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(logDrawer, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(errBanner, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(View(this@AiPatchActivity).apply { setBackgroundColor(Color.parseColor("#22FFFFFF")) },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)))
            addView(statusRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(22)))
            addView(stageStrip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(18)))
            addView(bottomDock, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(42)))
        }
        setContentView(root)
        // Animation test: the whole screen fades in and slides up every time the app launches.
        root.alpha = 0f
        root.translationY = dp(28).toFloat()
        root.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(700L)
            .setInterpolator(android.view.animation.DecelerateInterpolator())
            .start()

        CloudApkAutoUpdater.onStatus = { stage, pct, detail, isErr ->
            setPipelineState(stage, pct, detail, running = !isErr && pct < 100, done = !isErr && pct >= 100, error = isErr, errDetail = if (isErr) detail else null)
        }

        appendLog("READY", "SelfPatch v${BuildConfig.VERSION_NAME} (${BuildConfig.BUILD_COMMIT_SHA.take(7)})")
        web.loadUrl(prefs.getString("url", null) ?: "https://claude.ai/new")
        loadTokenFromFirebase(false)
        checkLocalHealth(autoStart = true)
        ui.postDelayed(poll, 1800)
        ui.postDelayed(clockTick, 1000)
    }

    override fun onResume() {
        super.onResume()
        checkLocalHealth(autoStart = false)
    }

    override fun onPause() {
        super.onPause()
        web.url?.let { prefs.edit().putString("url", it).apply() }
        CookieManager.getInstance().flush()
    }

    override fun onDestroy() {
        watchGen.incrementAndGet()
        CloudApkAutoUpdater.onStatus = null
        barWidthAnim?.cancel()
        shimmerAnim?.cancel()
        ui.removeCallbacks(poll)
        ui.removeCallbacks(clockTick)
        web.destroy()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (logDrawer.visibility == View.VISIBLE) {
            logDrawer.visibility = View.GONE
            return
        }
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }

    private fun toggleLogs() {
        logDrawer.visibility = if (logDrawer.visibility == View.VISIBLE) View.GONE else View.VISIBLE
    }

    private fun makeSmallBtn(label: String, bgColor: Int, onTap: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
            setPadding(dp(7), dp(2), dp(7), dp(2))
            background = pillDrawable(bgColor, 0x44FFFFFF, 4)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(24)).apply {
                setMargins(dp(4), 0, 0, 0)
            }
            setOnClickListener { onTap() }
        }

    private fun copyText(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("selfpatch", text))
    }

    private fun appendLog(tag: String, msg: String) {
        val key = "$tag|$msg"
        if (key == lastLogKey) return
        lastLogKey = key
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val line = "$ts [$tag] $msg"
        ui.post {
            logLines.add(line)
            if (logLines.size > 140) logLines.removeAt(0)
            logTextView.text = logLines.joinToString("\n")
            logScrollView.post { logScrollView.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun updateIndicators(localState: String? = null) {
        ui.post {
            when (localState ?: if (localReady) "ok" else "off") {
                "ok" -> {
                    localPill.text = "● LOCAL"
                    localPill.setTextColor(Color.parseColor("#6EE7B7"))
                    localPill.background = pillDrawable(0x44065F46, 0x6610B981, 4)
                }
                "warn" -> {
                    localPill.text = "● LOCAL"
                    localPill.setTextColor(Color.parseColor("#FCD34D"))
                    localPill.background = pillDrawable(0x4478350F, 0x66F59E0B, 4)
                }
                else -> {
                    localPill.text = "● LOCAL"
                    localPill.setTextColor(Color.parseColor("#FCA5A5"))
                    localPill.background = pillDrawable(0x44991B1B, 0x66EF4444, 4)
                }
            }
            if (gitReady) {
                gitPill.text = "● GIT"
                gitPill.setTextColor(Color.parseColor("#6EE7B7"))
                gitPill.background = pillDrawable(0x44065F46, 0x6610B981, 4)
            } else {
                gitPill.text = "● GIT"
                gitPill.setTextColor(Color.parseColor("#FCA5A5"))
                gitPill.background = pillDrawable(0x44991B1B, 0x66EF4444, 4)
            }
        }
    }

    private fun updatePushButton() {
        ui.post {
            if (isPushing) {
                pushBtn.text = "Push..."
                pushBtn.alpha = 0.65f
                pushBtn.isEnabled = false
            } else if (unpushedCount > 0) {
                pushBtn.text = "Push ($unpushedCount)"
                pushBtn.alpha = 1f
                pushBtn.isEnabled = true
                pushBtn.background = pillDrawable(0x99065F46.toInt(), 0x8834D399.toInt(), 6)
            } else {
                pushBtn.text = "Push"
                pushBtn.alpha = 0.55f
                pushBtn.isEnabled = true
                pushBtn.background = pillDrawable(0x660B1220, 0x38FFFFFF, 6)
            }
        }
    }

    private fun applyBarWidth(pct: Int, animate: Boolean) {
        val dockW = bottomDock.width
        if (dockW <= 0) return
        val targetW = ((dockW * pct.coerceIn(0, 100)) / 100f).toInt()
        barWidthAnim?.cancel()
        val lp = barFillWrap.layoutParams
        if (!animate || lp.width == targetW) {
            lp.width = targetW
            barFillWrap.layoutParams = lp
        } else {
            barWidthAnim = ValueAnimator.ofInt(lp.width, targetW).apply {
                duration = 240L
                addUpdateListener { va ->
                    val p = barFillWrap.layoutParams
                    p.width = va.animatedValue as Int
                    barFillWrap.layoutParams = p
                }
                start()
            }
        }
    }

    private fun updateShimmer(running: Boolean) {
        if (running) {
            shimmerView.visibility = View.VISIBLE
            if (shimmerAnim == null || shimmerAnim?.isRunning != true) {
                bottomDock.post {
                    val w = bottomDock.width.coerceAtLeast(dp(320)).toFloat()
                    shimmerAnim?.cancel()
                    shimmerAnim = ObjectAnimator.ofFloat(shimmerView, "translationX", -dp(90).toFloat(), w).apply {
                        duration = 1100L
                        repeatCount = ValueAnimator.INFINITE
                        interpolator = LinearInterpolator()
                        start()
                    }
                }
            }
        } else {
            shimmerAnim?.cancel()
            shimmerAnim = null
            shimmerView.visibility = View.GONE
        }
    }

    private fun setPipelineState(
        stage: String,
        pct: Int,
        note: String,
        running: Boolean = true,
        done: Boolean = false,
        error: Boolean = false,
        amber: Boolean = false,
        errDetail: String? = null
    ) {
        appendLog(stage.ifEmpty { "SYS" }, note)
        ui.post {
            if (isFinishing || isDestroyed) return@post
            val stageChanged = stage != currentStage || (!isRunning && running)
            currentStage = stage
            isRunning = running
            isDone = done
            isError = error
            statusNote = note
            currentPct = when {
                error -> 100
                done -> 100
                else -> pct.coerceIn(0, 100)
            }
            if (stageChanged && running) stageStartedMs = System.currentTimeMillis()
            if (!running) stageStartedMs = 0L

            when {
                error -> {
                    barFillBg.background = gradDrawable(intArrayOf(0xFF991B1B.toInt(), 0xFFDC2626.toInt()))
                    barTopEdge.setBackgroundColor(Color.parseColor("#FCA5A5"))
                    lastErrFull = errDetail ?: note
                    errTextView.text = note
                    errBanner.visibility = View.VISIBLE
                    logBtn.background = pillDrawable(0xCC991B1B.toInt(), 0x88FCA5A5.toInt(), 6)
                }
                amber -> {
                    barFillBg.background = gradDrawable(intArrayOf(0xFF92400E.toInt(), 0xFFD97706.toInt()))
                    barTopEdge.setBackgroundColor(Color.parseColor("#FCD34D"))
                    logBtn.background = pillDrawable(0x660B1220, 0x38FFFFFF, 6)
                }
                done -> {
                    barFillBg.background = gradDrawable(intArrayOf(0xFF047857.toInt(), 0xFF10B981.toInt()))
                    barTopEdge.setBackgroundColor(Color.parseColor("#6EE7B7"))
                    errBanner.visibility = View.GONE
                    logBtn.background = pillDrawable(0x660B1220, 0x38FFFFFF, 6)
                }
                else -> {
                    barFillBg.background = gradDrawable(intArrayOf(0xFF065F46.toInt(), 0xFF059669.toInt(), 0xFF10B981.toInt()))
                    barTopEdge.setBackgroundColor(Color.parseColor("#34D399"))
                    if (running) errBanner.visibility = View.GONE
                    logBtn.background = pillDrawable(0x660B1220, 0x38FFFFFF, 6)
                }
            }

            applyBarWidth(currentPct, true)
            updateShimmer(running)

            val at = STAGES.indexOf(stage)
            STAGES.forEachIndexed { i, name ->
                val tv = stageViews[name] ?: return@forEachIndexed
                tv.setTextColor(
                    when {
                        at < 0 -> Color.parseColor("#59FFFFFF")
                        i < at -> Color.parseColor("#81C784")
                        i > at -> Color.parseColor("#59FFFFFF")
                        error -> Color.parseColor("#FF8A80")
                        amber -> Color.parseColor("#FCD34D")
                        done -> Color.parseColor("#81C784")
                        running -> Color.parseColor("#34D399")
                        else -> Color.parseColor("#64B5F6")
                    }
                )
            }
            stageNoteView.text = note
            stageNoteView.setTextColor(
                when {
                    error -> Color.parseColor("#FF8A80")
                    amber -> Color.parseColor("#FCD34D")
                    done -> Color.parseColor("#81C784")
                    running -> Color.parseColor("#E2E8F0")
                    else -> Color.parseColor("#94A3B8")
                }
            )
        }
    }

    private fun localGet(path: String): JSONObject? = runCatching {
        val req = Request.Builder().url(LOCAL_BASE + path).build()
        localHttp.newCall(req).execute().use { r ->
            val txt = r.body?.string().orEmpty()
            if (txt.isBlank()) null else JSONObject(txt)
        }
    }.getOrNull()

    private fun localPost(path: String, body: JSONObject = JSONObject(), extraHeader: Pair<String, String>? = null): JSONObject? = runCatching {
        val b = Request.Builder().url(LOCAL_BASE + path).post(body.toString().toRequestBody(jsonType))
        if (extraHeader != null) b.header(extraHeader.first, extraHeader.second)
        localHttp.newCall(b.build()).execute().use { r ->
            val txt = r.body?.string().orEmpty()
            if (txt.isBlank()) null else JSONObject(txt)
        }
    }.getOrNull()

    private fun applyHealthJson(obj: JSONObject) {
        localReady = obj.optBoolean("ok", false)
        unpushedCount = obj.optInt("unpushedCount", 0)
        remoteShort = obj.optString("remoteShort", "origin").ifEmpty { "origin" }
        val building = obj.optBoolean("building", false)
        val shz = obj.optBoolean("shizukuReady", false)
        updateIndicators(if (building) "warn" else "ok")
        updatePushButton()
        appendLog("LOCAL", "Ready (head=${obj.optString("shortSha")} unpushed=$unpushedCount shizuku=$shz)")

        val lastSt = obj.optJSONObject("lastStatus")
        if (lastSt != null && lastSt.optString("state") == "reverted") {
            val rTs = lastSt.optLong("ts", 0L)
            val ackTs = prefs.getLong("last_revert_ack_ts", 0L)
            if (rTs > ackTs && (System.currentTimeMillis() / 1000L - rTs) < 600L) {
                prefs.edit().putLong("last_revert_ack_ts", rTs).apply()
                val msg = lastSt.optString("error", "Auto-reverted to last working version after crash.")
                setPipelineState("LIVE", 100, "Auto-reverted to $remoteShort", running = false, amber = true, errDetail = msg)
                ui.post { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
            }
        }
        if (building && !isRunning) {
            watchLocalBuildLoop(obj.optString("headSha"))
        }
    }

    private fun checkLocalHealth(autoStart: Boolean) {
        Thread {
            val h = localGet("/health")
            if (h != null && h.optBoolean("ok", false)) {
                daemonAutoStarting = false
                applyHealthJson(h)
                return@Thread
            }
            localReady = false
            updateIndicators(if (autoStart) "warn" else "off")
            if (!autoStart || daemonAutoStarting) return@Thread
            daemonAutoStarting = true
            appendLog("LOCAL", "Daemon offline — launching Termux RUN_COMMAND...")
            ui.post { launchTermuxDaemon() }
            for (i in 1..10) {
                try { Thread.sleep(2000) } catch (_: InterruptedException) { break }
                val h2 = localGet("/health")
                if (h2 != null && h2.optBoolean("ok", false)) {
                    daemonAutoStarting = false
                    applyHealthJson(h2)
                    return@Thread
                }
            }
            daemonAutoStarting = false
            updateIndicators("off")
            appendLog("LOCAL", "Termux daemon did not answer on 127.0.0.1:18765. Open Termux or tap LOCAL.")
        }.start()
    }

    private fun launchTermuxDaemon() {
        try {
            val intent = Intent("com.termux.RUN_COMMAND").apply {
                component = ComponentName("com.termux", "com.termux.app.RunCommandService")
                putExtra("com.termux.RUN_COMMAND_PATH", "/data/data/com.termux/files/usr/bin/bash")
                putExtra("com.termux.RUN_COMMAND_ARGUMENTS", arrayOf("/data/data/com.termux/files/home/phone-build.sh", "daemon"))
                putExtra("com.termux.RUN_COMMAND_WORKDIR", "/data/data/com.termux/files/home")
                putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
            appendLog("LOCAL", "Sent headless RUN_COMMAND to Termux")
        } catch (e: Exception) {
            appendLog("LOCAL", "RUN_COMMAND failed (${e.javaClass.simpleName}): ${e.message}")
            if (!launchedTermuxActivityOnce) {
                launchedTermuxActivityOnce = true
                runCatching {
                    val launch = packageManager.getLaunchIntentForPackage("com.termux")
                    if (launch != null) {
                        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        startActivity(launch)
                        Toast.makeText(this, "Opened Termux — return after daemon starts", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun token() = prefs.getString("token", "").orEmpty()

    private fun loadTokenFromFirebase(askIfMissing: Boolean) {
        Thread {
            var found = ""
            try {
                val base = "https://system-data-bf026-default-rtdb.asia-southeast1.firebasedatabase.app"
                val fetch = { path: String ->
                    val req = Request.Builder().url(base + path).header("Cache-Control", "no-cache").build()
                    http.newCall(req).execute().use { r -> if (r.isSuccessful) r.body?.string().orEmpty() else "" }
                }
                val raw = fetch("/aicompiler/gh_config.json")
                if (raw.isNotBlank() && raw != "null") {
                    val v = runCatching { JSONTokener(raw).nextValue() }.getOrNull()
                    if (v is JSONObject) {
                        for (k in listOf("token", "pat", "ghToken", "gh_token", "github_token")) {
                            val s = v.optString(k, "").trim()
                            if (s.isNotEmpty()) { found = s; break }
                        }
                    } else if (v is String) {
                        found = v.trim()
                    }
                }
                if (found.isEmpty()) {
                    val all = fetch("/aicompiler.json")
                    found = Regex("github_pat_[A-Za-z0-9_]{30,}|gh[pousr]_[A-Za-z0-9]{30,}").find(all)?.value.orEmpty()
                }
            } catch (e: Exception) {
                Log.w("AiPatch", "firebase token fetch failed: " + e.message)
            }
            if (found.isNotEmpty() && found != token()) {
                prefs.edit().putString("token", found).apply()
            }
            val active = if (found.isNotEmpty()) found else token()
            if (active.isNotEmpty()) {
                verifyGitPushAccess(active)
            } else {
                gitReady = false
                updateIndicators()
                if (askIfMissing) ui.post { askToken() }
            }
        }.start()
    }

    private fun verifyGitPushAccess(tok: String) {
        runCatching {
            val req = Request.Builder()
                .url("https://api.github.com/repos/$REPO")
                .header("Authorization", "Bearer $tok")
                .header("Accept", "application/vnd.github+json")
                .build()
            http.newCall(req).execute().use { r ->
                val ok = r.isSuccessful && JSONObject(r.body?.string().orEmpty()).optJSONObject("permissions")?.optBoolean("push", false) == true
                gitReady = ok
                appendLog("GIT", if (ok) "Token verified (push ready)" else "Token lacks push permission (${r.code})")
            }
        }.onFailure {
            gitReady = false
            appendLog("GIT", "GitHub check failed: ${it.message}")
        }
        updateIndicators()
    }

    private fun askToken() {
        val input = EditText(this)
        input.hint = "github_pat_..."
        input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        AlertDialog.Builder(this).setTitle("GitHub token").setView(input)
            .setPositiveButton("Save") { _, _ ->
                val value = input.text.toString().trim()
                if (value.isNotEmpty()) {
                    prefs.edit().putString("token", value).apply()
                    Thread { verifyGitPushAccess(value) }.start()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun send(text: String) {
        runOnUiThread {
            copyText(text)
            web.evaluateJavascript("($sendJs)(${JSONObject.quote(text)})") { result ->
                if (result == null || !result.contains("ok")) {
                    appendLog("SEND", "Input missing ($result) - copied to clipboard")
                    Toast.makeText(this, "Chat box not found. Text copied - paste it.", Toast.LENGTH_LONG).show()
                } else {
                    ui.postDelayed({
                        if (isFinishing || isDestroyed) return@postDelayed
                        web.evaluateJavascript("JSON.stringify(window.__spSend||{})") { stRaw ->
                            val stDec = runCatching { JSONTokener(stRaw ?: "").nextValue() as? String }.getOrNull().orEmpty()
                            val stObj = runCatching { JSONObject(stDec) }.getOrNull()
                            val st = stObj?.optString("state", "").orEmpty()
                            if (st == "sent") {
                                appendLog("SEND", "Submitted via ${stObj?.optString("btn", "button")}")
                            } else if (st == "enter_fallback") {
                                appendLog("SEND", "Used Enter fallback (if not sent, tap Send manually)")
                            } else if (st.isNotEmpty() && st != "clicking") {
                                appendLog("SEND", "Send status: $st")
                                Toast.makeText(this, "Auto-send issue ($st) - text copied, tap Send", Toast.LENGTH_LONG).show()
                            }
                        }
                    }, 2200L)
                }
            }
        }
    }

    private fun startSession() {
        if (busy) return
        busy = true
        autoRetryCount = 0
        awaitingStartReady = true
        startMsgCount = lastStreamCount.coerceAtLeast(0)
        lastIdleTicks = 0
        lastSig = ""
        seenSigs.clear()
        prefs.edit().remove("done").apply()
        setPipelineState("PULL", 14, "Loading local repo map...", running = true)
        Thread {
            try {
                val mapObj = localGet("/map")
                val fileList = ArrayList<String>()
                if (mapObj != null && mapObj.optBoolean("ok", false)) {
                    val arr = mapObj.optJSONArray("files") ?: JSONArray()
                    for (i in 0 until arr.length()) fileList.add(arr.getString(i))
                } else {
                    appendLog("PULL", "Local daemon offline; falling back to GitHub file map")
                    val req = Request.Builder()
                        .url("https://api.github.com/repos/$REPO/git/trees/main?recursive=1")
                        .header("Authorization", "Bearer ${token()}")
                        .build()
                    http.newCall(req).execute().use { r ->
                        val tree = JSONObject(r.body?.string().orEmpty()).optJSONArray("tree") ?: JSONArray()
                        for (i in 0 until tree.length()) {
                            val n = tree.getJSONObject(i)
                            val p = n.getString("path")
                            if (n.getString("type") == "blob" && codeExt.any { p.endsWith(it) }) fileList.add(p)
                        }
                    }
                }
                send(
                    listOf(
                        "You are patching the Android repo $REPO (local-first Termux loop). Never guess existing code.",
                        "To read code, reply ONLY with one code block:",
                        "$pullStart\npath:10-80\npath#symbol\ngrep:term\n$pullEnd",
                        "To change code, reply with ONE code block:",
                        "${fileTag}PATH_HERE${fileTail}\nOLD_LINES_HERE\n$splitMark\nNEW_LINES_HERE",
                        "Put $blockMark between edits. Directly after the code block write $endMark on its own line.",
                        "HOT PUSH: Edits only touching app/src/main/assets/** (including app/src/main/assets/hot_theme.json for instant orb/galaxy colors, stars, dust & meteors) or scripts/ reflect INSTANTLY in <1s with zero Gradle build. Only .kt/.xml/.kts changes trigger full build + install + reopen.",
                        "Files (${fileList.size}):\n${fileList.joinToString("\n")}",
                        "Reply only: ready."
                    ).joinToString("\n\n")
                )
                setPipelineState("AI", 22, "Session map sent - waiting for AI...", running = true)
            } catch (t: Throwable) {
                awaitingStartReady = false
                setPipelineState("PULL", 100, t.message ?: "Failed to load map", running = false, error = true)
            } finally {
                busy = false
            }
        }.start()
    }

    private fun manualScanNow() {
        if (!isAiHost(web.url)) {
            Toast.makeText(this, "Open Claude, ChatGPT or Gemini first", Toast.LENGTH_SHORT).show()
            return
        }
        setPipelineState("CHECK", 55, "Scanning latest AI reply...", running = true)
        web.evaluateJavascript(readJs) { handleReply(it, true) }
    }

    private fun extractPullBlock(codes: List<String>, globalCodes: List<String>, fullText: String): String? {
        val inCode = codes.lastOrNull { it.contains(pullStart) && it.contains(pullEnd) && !it.contains("path:10-80") }
        if (inCode != null) return inCode
        if (!fullText.contains("You are patching the Android repo")) {
            val s = fullText.lastIndexOf(pullStart)
            val e = if (s >= 0) fullText.indexOf(pullEnd, s + pullStart.length) else -1
            if (s >= 0 && e > s) return fullText.substring(s, e + pullEnd.length)
        }
        val inGlobal = globalCodes.lastOrNull { it.contains(pullStart) && it.contains(pullEnd) && !it.contains("path:10-80") }
        if (inGlobal != null) return inGlobal
        return null
    }

    private fun extractPatchBlock(codes: List<String>, globalCodes: List<String>, fullText: String, bodyTail: String, requireEndMark: Boolean): String? {
        val matchedCodes = codes.filter { it.contains(fileTag) && !it.contains("OLD_LINES_HERE") && !it.contains("<exact unique old lines>") }
        if (matchedCodes.isNotEmpty()) {
            val joined = matchedCodes.joinToString("\n$blockMark\n")
            val hasEnd = joined.contains(endMark) || fullText.contains(endMark)
            if (hasEnd || !requireEndMark) return joined
            return null
        }
        if (!fullText.contains("You are patching the Android repo")) {
            val start = fullText.indexOf(fileTag)
            if (start >= 0 && fullText.contains(splitMark)) {
                val end = fullText.indexOf(endMark, start)
                if (end > start) return fullText.substring(start, end).trim()
                if (!requireEndMark) return fullText.substring(start).trim()
            }
        }
        val gMatched = globalCodes.filter { it.contains(fileTag) && !it.contains("OLD_LINES_HERE") && !it.contains("<exact unique old lines>") }
        if (gMatched.isNotEmpty()) {
            val lastG = gMatched.last()
            val hasEnd = lastG.contains(endMark) || fullText.contains(endMark) || bodyTail.contains(endMark)
            if (hasEnd || !requireEndMark) return lastG
        }
        return null
    }

    private fun handleReply(raw: String?, forceManual: Boolean) {
        if (raw.isNullOrBlank() || raw == "null") {
            if (forceManual) setPipelineState("CHECK", 0, "No assistant message found", running = false)
            return
        }
        val decoded = runCatching { JSONTokener(raw).nextValue() as? String }.getOrNull() ?: return
        val reply = runCatching { JSONObject(decoded) }.getOrNull() ?: return
        val jsErr = reply.optString("err", "")
        if (jsErr.isNotEmpty()) {
            val dKey = "err:$jsErr"
            if (dKey != lastDiagKey) { lastDiagKey = dKey; appendLog("WATCH", "JS error: $jsErr") }
            return
        }

        val isBusyNow = reply.optBoolean("busy")
        val msgN = reply.optInt("n")
        val len = reply.optInt("len")
        val sel = reply.optString("sel", "")
        val fullText = reply.optString("text").replace("\r\n", "\n")
        val bodyTail = reply.optString("bodyTail", "").replace("\r\n", "\n")

        if (isBusyNow && !forceManual) {
            lastIdleTicks = 0
            if (msgN != lastStreamCount || len != lastStreamLen) {
                lastStreamCount = msgN
                lastStreamLen = len
                streamTicks++
            }
            val pct = (30 + streamTicks * 2).coerceAtMost(54)
            setPipelineState("AI", pct, "AI generating (${len}c)...", running = true)
            return
        }

        if (msgN != lastStreamCount || len != lastStreamLen) {
            lastStreamCount = msgN
            lastStreamLen = len
            streamTicks = 0
            lastIdleTicks = 0
        } else {
            lastIdleTicks++
        }

        val codesArr = reply.optJSONArray("codes") ?: JSONArray()
        val codes = (0 until codesArr.length()).map { codesArr.getString(it).replace("\r\n", "\n") }
        val gArr = reply.optJSONArray("globalCodes") ?: JSONArray()
        val globalCodes = (0 until gArr.length()).map { gArr.getString(it).replace("\r\n", "\n") }

        val pullCode = extractPullBlock(codes, globalCodes, fullText)
        val patchCode = if (pullCode == null) extractPatchBlock(codes, globalCodes, fullText, bodyTail, !forceManual) else null
        val payload = pullCode ?: patchCode

        if (payload == null) {
            if (forceManual) {
                val hint = if (fullText.contains(fileTag)) "Found FILE header but missing ===SPLIT===" else "No pull or patch block found (sel=$sel n=$msgN g=${globalCodes.size})"
                setPipelineState("CHECK", 0, hint, running = false)
                Toast.makeText(this, hint, Toast.LENGTH_SHORT).show()
                return
            }
            val trimmedLow = fullText.trim().lowercase(Locale.US)
            val looksReady = trimmedLow == "ready." || trimmedLow == "ready" ||
                (trimmedLow.length <= 40 && trimmedLow.contains("ready") && !trimmedLow.contains("patching"))
            if (awaitingStartReady && (looksReady || (msgN > startMsgCount && len > 0 && lastIdleTicks >= 1))) {
                awaitingStartReady = false
                setPipelineState("AI", 0, "AI ready - type your prompt", running = false)
                return
            }
            if (currentStage == "AI" && isRunning && !awaitingStartReady && len > 0 && lastIdleTicks >= 1) {
                setPipelineState("AI", 0, "AI ready", running = false)
                return
            }
            if (currentStage == "AI" && isRunning && msgN == 0 && lastIdleTicks == 4) {
                val h = Uri.parse(web.url ?: "").host.orEmpty()
                val sSt = reply.optString("sendState", "")
                val dKey = "wait:$h:$sSt"
                if (dKey != lastDiagKey) {
                    lastDiagKey = dKey
                    appendLog("WATCH", "Waiting on $h (n=0, send=$sSt). If prompt wasn't sent, tap Send.")
                }
            }
            return
        }

        awaitingStartReady = false
        val isPull = pullCode != null
        val sig = "$msgN:${payload.hashCode()}"
        if (!forceManual) {
            val done = prefs.getStringSet("done", emptySet()).orEmpty()
            if (sig in done || sig in seenSigs) return
            if (sig != lastSig) {
                lastSig = sig
                setPipelineState("CHECK", 56, if (isPull) "Pull detected - verifying..." else "END_PATCH detected...", running = true)
                return
            }
            seenSigs.add(sig)
        } else {
            seenSigs.add(sig)
        }

        if (isPull) {
            prefs.edit().putStringSet("done", HashSet(prefs.getStringSet("done", emptySet()).orEmpty()).apply { add(sig) }).apply()
            answerPullLocal(payload)
        } else if (auto && !forceManual) {
            applyPatchLocal(payload, sig)
        } else {
            confirmPatchManual(payload, sig)
        }
    }
    private fun answerPullLocal(code: String) {
        if (busy) return
        busy = true
        val requests = code.substringAfter(pullStart).substringBefore(pullEnd)
            .lines().map { it.trim() }.filter { it.isNotEmpty() }
        setPipelineState("PULL", 20, "Pulling ${requests.size} local slice(s)...", running = true)
        Thread {
            try {
                val reqArr = JSONArray().apply { requests.forEach { put(it) } }
                val res = localPost("/pull", JSONObject().put("requests", reqArr))
                if (res == null || !res.optBoolean("ok", false)) {
                    setPipelineState("PULL", 100, "Local daemon offline — tap LOCAL", running = false, error = true)
                    return@Thread
                }
                send(res.optString("text"))
                setPipelineState("AI", 30, "Sent ${requests.size} slice(s) — AI thinking...", running = true)
            } finally {
                busy = false
            }
        }.start()
    }

    private fun confirmPatchManual(code: String, sig: String) {
        val paths = code.lines().filter { it.startsWith(fileTag) }
            .map { it.removePrefix(fileTag).trim().trimEnd('=').trim() }.distinct()
        AlertDialog.Builder(this)
            .setTitle("Apply & build locally (${paths.size} file${if (paths.size == 1) "" else "s"})?")
            .setMessage(paths.joinToString("\n"))
            .setPositiveButton("Build") { _, _ -> applyPatchLocal(code, sig) }
            .setNegativeButton("Cancel") { _, _ ->
                setPipelineState("CHECK", 0, "Cancelled", running = false)
            }
            .show()
    }

    private fun applyPatchLocal(code: String, sig: String) {
        if (busy) return
        busy = true
        setPipelineState("CHECK", 62, "Applying patch locally...", running = true)
        Thread {
            try {
                val body = JSONObject().put("patchText", code).put("autoBuild", true)
                val res = localPost("/apply", body)
                if (res == null) {
                    handlePipelineFailure("CHECK", "Local daemon offline", "Could not reach http://127.0.0.1:18765/apply. Tap LOCAL to start Termux daemon.")
                    return@Thread
                }
                if (!res.optBoolean("ok", false)) {
                    val err = res.optString("error", "Patch validation failed")
                    handlePipelineFailure("CHECK", "Patch mismatch", err)
                    return@Thread
                }
                val isHot = res.optBoolean("hot", false) || res.optString("mode") == "hot"
                val ed = prefs.edit()
                    .putStringSet("done", HashSet(prefs.getStringSet("done", emptySet()).orEmpty()).apply { add(sig) })
                if (!isHot) ed.putString("reopen_from", BuildConfig.BUILD_COMMIT_SHA)
                ed.apply()
                unpushedCount = res.optInt("unpushedCount", unpushedCount + 1)
                updatePushButton()
                val sha = res.optString("sha")
                if (isHot) {
                    autoRetryCount = 0
                    val nChanged = res.optJSONArray("changed")?.length() ?: 1
                    setPipelineState("LIVE", 92, "HOT PUSH ${sha.take(7)} - syncing live...", running = true)
                    HotPushManager.syncFromDaemon(applicationContext, showToast = true) {
                        setPipelineState("LIVE", 100, "HOT PUSH ${sha.take(7)} ($nChanged file) - live!", running = false, done = true)
                    }
                } else {
                    setPipelineState("BUILD", 72, "Local ${sha.take(7)} - starting build...", running = true)
                    watchLocalBuildLoop(sha)
                }
            } finally {
                busy = false
            }
        }.start()
    }

    private fun watchLocalBuildLoop(commitSha: String) {
        val gen = watchGen.incrementAndGet()
        val shortSha = commitSha.take(7)
        Thread({
            updateIndicators("warn")
            for (attempt in 1..400) {
                if (watchGen.get() != gen || isFinishing || isDestroyed) return@Thread
                val st = localGet("/status")
                if (st != null) {
                    val state = st.optString("state", "idle")
                    val pct = st.optInt("pct", 75)
                    val step = st.optString("step", state)
                    val err = st.optString("error", "")
                    val sSha = st.optString("sha", shortSha).take(7)
                    when (state) {
                        "failed" -> {
                            updateIndicators("ok")
                            handlePipelineFailure("BUILD", "Build failed ($sSha): $step", "Termux build failed ($sSha):\n$err")
                            return@Thread
                        }
                        "done" -> {
                            autoRetryCount = 0
                            setPipelineState("LIVE", 100, step, running = false, done = true)
                            checkLocalHealth(autoStart = false)
                            return@Thread
                        }
                        "reverted" -> {
                            autoRetryCount = 0
                            setPipelineState("LIVE", 100, step, running = false, amber = true, errDetail = err)
                            checkLocalHealth(autoStart = false)
                            return@Thread
                        }
                        "installing" -> setPipelineState("LIVE", pct.coerceIn(90, 99), step, running = true)
                        "reverting" -> setPipelineState("BUILD", pct.coerceIn(30, 75), step, running = true, amber = true)
                        "pulling", "assets", "building" -> setPipelineState("BUILD", pct.coerceIn(72, 89), "$sSha · $step", running = true)
                    }
                }
                try { Thread.sleep(1500) } catch (_: InterruptedException) { return@Thread }
            }
            updateIndicators("ok")
            setPipelineState("BUILD", 100, "Build watcher timed out", running = false, error = true)
        }, "LocalBuildWatch").apply { isDaemon = true; start() }
    }

    private fun handlePipelineFailure(stage: String, shortMsg: String, fullErr: String) {
        setPipelineState(stage, 100, shortMsg, running = false, error = true, errDetail = fullErr)
        if (auto && autoRetryCount < MAX_AUTO_RETRIES && !shortMsg.contains("offline", ignoreCase = true)) {
            autoRetryCount++
            val n = autoRetryCount
            val prompt = "[AUTO-RETRY $n/$MAX_AUTO_RETRIES] The last local patch/build failed. Fix the error below and reply with the corrected patch ending in $endMark.\n\n$fullErr"
            ui.postDelayed({
                if (!isFinishing && !isDestroyed && auto) {
                    send(prompt)
                    setPipelineState("AI", 28, "Auto-retry $n/$MAX_AUTO_RETRIES sent to AI...", running = true, amber = true)
                }
            }, 1200L)
        } else if (auto && autoRetryCount >= MAX_AUTO_RETRIES) {
            appendLog("RETRY", "Stopped at $MAX_AUTO_RETRIES/$MAX_AUTO_RETRIES retries. Tap Fix AI to retry manually.")
        }
    }

    private fun triggerPush() {
        if (isPushing) return
        if (unpushedCount <= 0) {
            Toast.makeText(this, "Up to date with origin/main", Toast.LENGTH_SHORT).show()
            return
        }
        val tok = token()
        if (tok.isEmpty()) {
            Toast.makeText(this, "No GitHub token — tap Key", Toast.LENGTH_SHORT).show()
            return
        }
        isPushing = true
        updatePushButton()
        appendLog("PUSH", "Pushing $unpushedCount local commit(s) in background...")
        Thread {
            val res = localPost("/push", JSONObject(), "X-GH-Token" to tok)
            if (res == null || !res.optBoolean("ok", false)) {
                isPushing = false
                updatePushButton()
                val err = res?.optString("error", "Daemon offline") ?: "Daemon offline"
                appendLog("PUSH", "Push failed: $err")
                ui.post { Toast.makeText(this, "Push failed: ${err.take(70)}", Toast.LENGTH_LONG).show() }
                return@Thread
            }
            for (i in 1..60) {
                try { Thread.sleep(1500) } catch (_: InterruptedException) { break }
                val ps = localGet("/push-status") ?: continue
                when (ps.optString("state")) {
                    "done" -> {
                        isPushing = false
                        val sha = ps.optString("sha").take(7)
                        appendLog("PUSH", "Pushed $sha to origin/main (LKG updated)")
                        ui.post { Toast.makeText(this, "Pushed $sha · LKG updated", Toast.LENGTH_SHORT).show() }
                        checkLocalHealth(autoStart = false)
                        return@Thread
                    }
                    "failed" -> {
                        isPushing = false
                        updatePushButton()
                        val err = ps.optString("error", "Push rejected")
                        appendLog("PUSH", "Push failed: $err")
                        ui.post { Toast.makeText(this, "Push failed: ${err.take(80)}", Toast.LENGTH_LONG).show() }
                        return@Thread
                    }
                }
            }
            isPushing = false
            updatePushButton()
        }.start()
    }

    private fun confirmRevert() {
        AlertDialog.Builder(this)
            .setTitle("Revert to last pushed version?")
            .setMessage("Resets local repo to origin/main ($remoteShort) and restores the last good APK.")
            .setPositiveButton("Revert") { _, _ ->
                autoRetryCount = 0
                prefs.edit().putString("reopen_from", BuildConfig.BUILD_COMMIT_SHA).apply()
                setPipelineState("BUILD", 40, "Reverting to $remoteShort...", running = true, amber = true)
                Thread {
                    val res = localPost("/revert")
                    if (res == null || !res.optBoolean("ok", false)) {
                        setPipelineState("BUILD", 100, "Revert failed: daemon offline", running = false, error = true)
                    } else if (res.optString("mode") == "hot") {
                        HotPushManager.syncFromDaemon(applicationContext, showToast = true) {
                            setPipelineState("LIVE", 100, "Hot-reverted to $remoteShort", running = false, done = true)
                            checkLocalHealth(autoStart = false)
                        }
                    } else {
                        watchLocalBuildLoop(remoteShort)
                    }
                }.start()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
