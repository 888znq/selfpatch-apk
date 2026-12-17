package com.selfpatch.app.fastvoice

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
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
import com.selfpatch.app.MyAccessibilityService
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
            emitStatus("LIVE", 92, "Update ${sha.take(7)} ready, but Shizuku is offline", true)
            return
        }

        if (!installing.compareAndSet(false, true)) return
        try {
            Log.i(TAG, "Downloading cloud APK $repo @ ${sha.take(7)} (verCode=$remoteVerCode)...")
            emitStatus("LIVE", 90, "Downloading APK ${sha.take(7)}...")
            val apkFile = File(ctx.cacheDir, "$repo-cloud-update.apk")
            if (!downloadAndVerify(url, apkFile, expectedSize, expectedSha256)) {
                Log.e(TAG, "Download/verify failed for $repo @ ${sha.take(7)}")
                emitStatus("LIVE", 95, "APK download or verify failed (${sha.take(7)})", true)
                return
            }

            prefs.edit()
                .putString(KEY_LAST_ATTEMPT_SHA, sha)
                .putLong(KEY_LAST_ATTEMPT_MS, System.currentTimeMillis())
                .commit()

            emitStatus("LIVE", 97, "Staging APK via Shizuku...")
            val tmpApk = "/data/local/tmp/$repo-cloud-update.apk"
            if (!streamFileToShizuku(apkFile, tmpApk, "644")) {
                Log.e(TAG, "Failed streaming APK to $tmpApk via Shizuku")
                emitStatus("LIVE", 97, "Shizuku stream failed for ${sha.take(7)}", true)
                return
            }
            runCatching { apkFile.delete() }

            emitStatus("LIVE", 99, "Installing v$remoteVerCode via Shizuku...")
            val rearmA11y = (repo == "selfpatch-apk") || MyAccessibilityService.isRunning
            val launched = launchDetachedInstall(ctx.packageName, repo, tmpApk, rearmA11y)
            Log.i(TAG, "Detached Shizuku install triggered=$launched ($repo @ ${sha.take(7)})")
            if (!launched) {
                emitStatus("LIVE", 99, "Shizuku install command failed", true)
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
                            if (dlPct >= lastReportedPct + 10 || dlPct == 100) {
                                lastReportedPct = dlPct
                                val barPct = 90 + (dlPct * 6) / 100
                                emitStatus("LIVE", barPct, "Downloading APK $dlPct%...")
                            }
                        }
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

class AiPatchActivity : Activity() {

    companion object {
        private const val REPO = "888znq/selfpatch-apk"
        private const val PREFS = "ai_patch"
        private const val WORKFLOW_NAME = "Build SelfPatch APK"
        private val STAGES = listOf("PULL", "AI", "CHECK", "COMMIT", "BUILD", "LIVE")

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
    private val deleteMark = "${eq}DELETE$eq"
    private val endMark = "${eq}END_PATCH$eq"
    private val fileTag = "=".repeat(4) + " FILE: "
    private val fileTail = " " + "=".repeat(4)

    private val hosts = setOf("claude.ai", "chatgpt.com", "gemini.google.com")
    private val codeExt = listOf(".kt", ".kts", ".xml", ".js", ".html", ".css", ".json", ".yml", ".properties")
    private val prefs by lazy { getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private val http by lazy { OkHttpClient.Builder().callTimeout(60, TimeUnit.SECONDS).build() }
    private val ui = Handler(Looper.getMainLooper())
    private val blobCache = HashMap<String, String>()
    private val seenSigs = HashSet<String>()
    private val logLines = ArrayList<String>()
    private val buildGen = AtomicInteger(0)

    private lateinit var web: WebView
    private lateinit var bottomDock: FrameLayout
    private lateinit var barFillWrap: FrameLayout
    private lateinit var barFillBg: View
    private lateinit var barTopEdge: View
    private lateinit var shimmerView: View
    private lateinit var stageStrip: LinearLayout
    private val stageViews = LinkedHashMap<String, TextView>()
    private lateinit var stageNoteView: TextView
    private lateinit var errBanner: LinearLayout
    private lateinit var errTextView: TextView
    private lateinit var logDrawer: LinearLayout
    private lateinit var logTextView: TextView
    private lateinit var logScrollView: ScrollView
    private lateinit var logBtn: Button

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
    private var barWidthAnim: ValueAnimator? = null
    private var shimmerAnim: ObjectAnimator? = null
    @Volatile private var busy = false

    private val readJs = """
        (function(){
          var L=[
            '.font-claude-response',
            '.font-claude-message',
            '[data-test-render-count] .standard-markdown',
            '[data-message-author-role="assistant"]',
            'model-response',
            'message-content',
            '.model-response-text'
          ];
          var els=[];
          for(var i=0;i<L.length;i++){
            var q=document.querySelectorAll(L[i]);
            if(q.length){els=q;break;}
          }
          if(!els.length)return null;
          var el=els[els.length-1];
          var nodes=el.querySelectorAll('pre code');
          if(!nodes.length)nodes=el.querySelectorAll('pre');
          var codes=[].map.call(nodes,function(n){return n.textContent||'';});
          var text=(el.innerText||el.textContent||'');
          var stop=document.querySelector(
            'button[aria-label="Stop response"],button[aria-label="Stop Response"],' +
            'button[aria-label="Stop generating"],button[aria-label="Stop streaming"],' +
            'button[data-testid="stop-button"],button.stop-button'
          );
          return JSON.stringify({text:text,codes:codes,busy:!!stop,n:els.length,len:text.length});
        })()
    """.trimIndent()

    private val sendJs = """
        function(t){
          var el=document.querySelector('div.ProseMirror[contenteditable="true"],#prompt-textarea,rich-textarea div.ql-editor,[contenteditable="true"][role="textbox"]');
          if(!el)return 'noinput';
          el.focus();
          document.execCommand('selectAll',false,null);
          document.execCommand('insertText',false,t);
          setTimeout(function(){
            var b=document.querySelector('button[aria-label="Send message"],button[aria-label="Send Message"],button[data-testid="send-button"],button[aria-label="Send prompt"]');
            if(b&&!b.disabled)b.click();
          },900);
          return 'ok';
        }
    """.trimIndent()

    private val poll = object : Runnable {
        override fun run() {
            val host = Uri.parse(web.url ?: "").host ?: ""
            if (auto && !busy && host in hosts) {
                web.evaluateJavascript(readJs) { handleReply(it, false) }
            }
            ui.postDelayed(this, 1800)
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

        // 1. Collapsible EXTOS Log Drawer (#000432)
        logTextView = TextView(this).apply {
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        logScrollView = ScrollView(this).apply {
            addView(logTextView)
        }
        val logHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#00021C"))
            setPadding(dp(8), dp(4), dp(6), dp(4))
            addView(TextView(this@AiPatchActivity).apply {
                text = "PIPELINE LOGS (${BuildConfig.BUILD_COMMIT_SHA.take(7)})"
                setTextColor(Color.parseColor("#38BDF8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(makeSmallBtn("Clear", 0xFF1E293B.toInt()) {
                logLines.clear()
                logTextView.text = ""
            })
            addView(makeSmallBtn("Copy", 0xFF1E293B.toInt()) {
                copyText(logLines.joinToString("\n"))
                Toast.makeText(this@AiPatchActivity, "Logs copied", Toast.LENGTH_SHORT).show()
            })
            addView(makeSmallBtn("Hide", 0xFF1E293B.toInt()) {
                logDrawer.visibility = View.GONE
            })
        }
        logDrawer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#000432"))
            visibility = View.GONE
            addView(View(this@AiPatchActivity).apply { setBackgroundColor(Color.parseColor("#33FFFFFF")) },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)))
            addView(logHead)
            addView(logScrollView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(148)))
        }

        // 2. EXTOS Red Error Banner (#C62828)
        errTextView = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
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
                val msg = "The last patch/build failed. Inspect and fix this error:\n$lastErrFull"
                send(msg)
                setPipelineState("AI", 28, "Sent error to AI for fix", running = true)
            })
            addView(makeSmallBtn("Copy", 0xFF7F1D1D.toInt()) {
                copyText(lastErrFull)
                Toast.makeText(this@AiPatchActivity, "Error copied", Toast.LENGTH_SHORT).show()
            })
            addView(makeSmallBtn("X", 0xFF7F1D1D.toInt()) {
                errBanner.visibility = View.GONE
            })
        }

        // 3. EXTOS Stage Progress Strip (PULL > AI > CHECK > COMMIT > BUILD > LIVE)
        stageStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#090D16"))
            setPadding(dp(6), dp(3), dp(8), dp(3))
            setOnClickListener {
                logDrawer.visibility = if (logDrawer.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
        }
        STAGES.forEachIndexed { idx, name ->
            if (idx > 0) {
                stageStrip.addView(TextView(this).apply {
                    text = " › "
                    setTextColor(Color.parseColor("#55FFFFFF"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
                    typeface = Typeface.MONOSPACE
                })
            }
            val tv = TextView(this).apply {
                text = name
                setTextColor(Color.parseColor("#59FFFFFF"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
            }
            stageViews[name] = tv
            stageStrip.addView(tv)
        }
        stageNoteView = TextView(this).apply {
            text = "Ready · ${BuildConfig.BUILD_COMMIT_SHA.take(7)}"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.MONOSPACE
            gravity = Gravity.END
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(8), 0, 0, 0)
        }
        stageStrip.addView(stageNoteView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        // 4. EXTOS Obsidian Slate Bottom Dock + Emerald Progress Fill + Shimmer Sweep
        barFillBg = View(this).apply {
            background = gradDrawable(intArrayOf(0xFF065F46.toInt(), 0xFF059669.toInt(), 0xFF10B981.toInt()))
        }
        barTopEdge = View(this).apply {
            setBackgroundColor(Color.parseColor("#34D399"))
        }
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
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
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
        addDockBtn("Init") { startSession() }
        addDockBtn("Auto:ON") { b ->
            auto = !auto
            b.text = if (auto) "Auto:ON" else "Auto:OFF"
            b.background = pillDrawable(if (auto) 0x660B1220 else 0x885A1E1E.toInt(), 0x44FFFFFF, 6)
        }
        addDockBtn("Apply") { manualScanNow() }
        logBtn = addDockBtn("Logs") {
            logDrawer.visibility = if (logDrawer.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        addDockBtn("Key") { loadTokenFromFirebase(true) }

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
            addView(stageStrip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(24)))
            addView(bottomDock, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(42)))
        }
        setContentView(root)

        CloudApkAutoUpdater.onStatus = { stage, pct, detail, isErr ->
            setPipelineState(
                stage = stage,
                pct = pct,
                note = detail,
                running = !isErr && pct < 100,
                done = !isErr && pct >= 100,
                error = isErr,
                errDetail = if (isErr) detail else null
            )
        }

        val shaShort = BuildConfig.BUILD_COMMIT_SHA.take(7).ifEmpty { "local" }
        appendLog("READY", "SelfPatch v${BuildConfig.VERSION_NAME} ($shaShort) | Shizuku=${ShizukuShell.isReady()}")

        web.loadUrl(prefs.getString("url", null) ?: "https://claude.ai/new")
        loadTokenFromFirebase(false)
        ui.postDelayed(poll, 1800)
        ui.postDelayed(clockTick, 1000)
    }

    private fun makeSmallBtn(label: String, bgColor: Int, onTap: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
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
            if (logLines.size > 120) logLines.removeAt(0)
            logTextView.text = logLines.joinToString("\n")
            logScrollView.post { logScrollView.fullScroll(View.FOCUS_DOWN) }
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
                duration = 260L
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
                val col = when {
                    at < 0 -> Color.parseColor("#59FFFFFF")
                    i < at -> Color.parseColor("#81C784")
                    i > at -> Color.parseColor("#59FFFFFF")
                    error -> Color.parseColor("#FF8A80")
                    done -> Color.parseColor("#81C784")
                    running -> Color.parseColor("#34D399")
                    else -> Color.parseColor("#64B5F6")
                }
                tv.setTextColor(col)
            }
            stageNoteView.text = note
            stageNoteView.setTextColor(
                when {
                    error -> Color.parseColor("#FF8A80")
                    done -> Color.parseColor("#81C784")
                    running -> Color.parseColor("#E2E8F0")
                    else -> Color.parseColor("#94A3B8")
                }
            )
        }
    }

    override fun onPause() {
        super.onPause()
        web.url?.let { prefs.edit().putString("url", it).apply() }
        CookieManager.getInstance().flush()
    }

    override fun onDestroy() {
        buildGen.incrementAndGet()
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
            ui.post {
                if (found.isNotEmpty()) {
                    if (found != token()) {
                        prefs.edit().putString("token", found).apply()
                        Toast.makeText(this, "GitHub key loaded from Firebase", Toast.LENGTH_SHORT).show()
                    }
                    appendLog("KEY", "GitHub token ready (${found.take(4)}...)")
                } else if (askIfMissing || token().isEmpty()) {
                    Toast.makeText(this, "No GitHub key in Firebase", Toast.LENGTH_SHORT).show()
                    askToken()
                }
            }
        }.start()
    }

    private fun askToken() {
        val input = EditText(this)
        input.hint = "github_pat_..."
        input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        AlertDialog.Builder(this).setTitle("GitHub token").setView(input)
            .setPositiveButton("Save") { _, _ ->
                val value = input.text.toString().trim()
                if (value.isNotEmpty()) prefs.edit().putString("token", value).apply()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun work(errStage: String = "CHECK", job: () -> Unit) {
        if (busy) return
        busy = true
        Thread {
            try {
                job()
            } catch (t: Throwable) {
                val msg = t.message ?: t.toString()
                Log.e("AiPatch", "work failed ($errStage): $msg", t)
                setPipelineState(errStage, 100, msg, running = false, error = true, errDetail = "[$errStage] $msg")
            } finally {
                busy = false
            }
        }.start()
    }

    private fun gh(method: String, path: String, body: JSONObject? = null, raw: Boolean = false): String {
        val url = if (path.startsWith("https://")) path else "https://api.github.com/repos/$REPO$path"
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${token()}")
            .header("Accept", if (raw) "application/vnd.github.raw+json" else "application/vnd.github+json")
            .method(method, body?.toString()?.toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(request).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("GitHub ${resp.code} on $path: ${text.take(200)}")
            return text
        }
    }

    private fun headSha(): String =
        JSONObject(gh("GET", "/git/ref/heads/main")).getJSONObject("object").getString("sha")

    private fun files(head: String): Map<String, String> {
        val tree = JSONObject(gh("GET", "/git/trees/$head?recursive=1")).getJSONArray("tree")
        val out = LinkedHashMap<String, String>()
        for (i in 0 until tree.length()) {
            val node = tree.getJSONObject(i)
            val path = node.getString("path")
            if (node.getString("type") == "blob" && codeExt.any { path.endsWith(it) }) out[path] = node.getString("sha")
        }
        return out
    }

    private fun blob(sha: String): String =
        blobCache.getOrPut(sha) { gh("GET", "/git/blobs/$sha", raw = true).replace("\r\n", "\n") }

    private fun send(text: String) {
        runOnUiThread {
            copyText(text)
            web.evaluateJavascript("($sendJs)(${JSONObject.quote(text)})") { result ->
                if (result == null || !result.contains("ok")) {
                    Toast.makeText(this, "Chat box not found. Text copied — paste it.", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun startSession() = work("PULL") {
        setPipelineState("PULL", 14, "Loading repo map from GitHub...", running = true)
        val map = files(headSha()).keys.joinToString("\n")
        send(
            listOf(
                "You are patching the Android repo $REPO. Never guess existing code.",
                "To read code, reply ONLY with one code block:",
                "$pullStart\npath:10-80\npath#symbol\ngrep:term\n$pullEnd",
                "To change code, reply with ONE code block:",
                "$fileTag<path>$fileTail\n<exact unique old lines>\n$splitMark\n<new lines>",
                "Put $blockMark between edits. Directly after the code block write $endMark on its own line.",
                "Files:\n$map",
                "Reply only: ready."
            ).joinToString("\n\n")
        )
        setPipelineState("AI", 22, "Session map sent — waiting for AI...", running = true)
    }

    private fun manualScanNow() {
        val host = Uri.parse(web.url ?: "").host ?: ""
        if (host !in hosts) {
            Toast.makeText(this, "Open Claude, ChatGPT or Gemini first", Toast.LENGTH_SHORT).show()
            return
        }
        setPipelineState("CHECK", 55, "Scanning latest AI reply...", running = true)
        web.evaluateJavascript(readJs) { handleReply(it, true) }
    }

    private fun extractPullBlock(codes: List<String>, fullText: String): String? {
        val inCode = codes.lastOrNull { it.contains(pullStart) && it.contains(pullEnd) }
        if (inCode != null && !inCode.contains("path:10-80")) return inCode
        if (fullText.contains("You are patching the Android repo")) return null
        val s = fullText.lastIndexOf(pullStart)
        val e = if (s >= 0) fullText.indexOf(pullEnd, s + pullStart.length) else -1
        if (s >= 0 && e > s) return fullText.substring(s, e + pullEnd.length)
        return null
    }

    private fun extractPatchBlock(codes: List<String>, fullText: String, requireEndMark: Boolean): String? {
        val matchedCodes = codes.filter { it.contains(fileTag) && !it.contains("<exact unique old lines>") }
        if (matchedCodes.isNotEmpty()) {
            val joined = matchedCodes.joinToString("\n$blockMark\n")
            val hasEnd = joined.contains(endMark) || fullText.contains(endMark)
            if (hasEnd || !requireEndMark) return joined
            return null
        }
        if (fullText.contains("You are patching the Android repo")) return null
        val start = fullText.indexOf(fileTag)
        if (start < 0 || !fullText.contains(splitMark)) return null
        val end = fullText.indexOf(endMark, start)
        if (end > start) return fullText.substring(start, end).trim()
        if (!requireEndMark) return fullText.substring(start).trim()
        return null
    }

    private fun handleReply(raw: String?, forceManual: Boolean) {
        if (raw.isNullOrBlank() || raw == "null") {
            if (forceManual) setPipelineState("CHECK", 0, "No assistant message found on page", running = false)
            return
        }
        val decoded = runCatching { JSONTokener(raw).nextValue() as? String }.getOrNull() ?: return
        val reply = runCatching { JSONObject(decoded) }.getOrNull() ?: return
        val isBusyNow = reply.optBoolean("busy")
        val msgN = reply.optInt("n")
        val len = reply.optInt("len")
        val fullText = reply.optString("text").replace("\r\n", "\n")

        if (isBusyNow && !forceManual) {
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
        }

        val codesArr = reply.optJSONArray("codes") ?: JSONArray()
        val codes = (0 until codesArr.length()).map { codesArr.getString(it).replace("\r\n", "\n") }

        val pullCode = extractPullBlock(codes, fullText)
        val patchCode = if (pullCode == null) extractPatchBlock(codes, fullText, !forceManual) else null
        val payload = pullCode ?: patchCode

        if (payload == null) {
            if (forceManual) {
                val hint = if (fullText.contains(fileTag)) "Found FILE header but missing ===SPLIT===" else "No ===PULL=== or patch block in last reply"
                setPipelineState("CHECK", 0, hint, running = false)
                Toast.makeText(this, hint, Toast.LENGTH_SHORT).show()
            } else if (currentStage == "AI" && isRunning) {
                setPipelineState("AI", 0, "AI ready (waiting for patch/pull)", running = false)
            }
            return
        }

        val isPull = pullCode != null
        val sig = "$msgN:${payload.hashCode()}"
        if (!forceManual) {
            if (sig != lastSig) {
                lastSig = sig
                setPipelineState("CHECK", 56, if (isPull) "Pull detected — verifying..." else "END_PATCH detected — verifying...", running = true)
                return
            }
            val done = prefs.getStringSet("done", emptySet()).orEmpty()
            if (sig in done || sig in seenSigs) return
            seenSigs.add(sig)
        } else {
            seenSigs.add(sig)
        }

        if (isPull) {
            prefs.edit().putStringSet("done", HashSet(prefs.getStringSet("done", emptySet()).orEmpty()).apply { add(sig) }).apply()
            answerPull(payload)
        } else {
            setPipelineState("CHECK", 58, "Patch ready — tap Commit", running = false)
            confirmPatch(payload, sig)
        }
    }

    private fun answerPull(code: String) = work("PULL") {
        val requests = code.substringAfter(pullStart).substringBefore(pullEnd)
            .lines().map { it.trim() }.filter { it.isNotEmpty() }
        setPipelineState("PULL", 20, "Pulling ${requests.size} slice(s) from GitHub...", running = true)
        val all = files(headSha())
        val out = StringBuilder()
        for (req in requests) {
            if (out.length > 30000) {
                out.append("\n[Limit reached. Request the rest again.]")
                break
            }
            out.append("\n## $req\n")
            if (req.startsWith("grep:")) {
                val term = req.removePrefix("grep:").trim()
                var hits = 0
                for ((path, sha) in all) {
                    blob(sha).lines().forEachIndexed { i, line ->
                        if (hits < 40 && line.contains(term, ignoreCase = true)) {
                            out.append("$path:${i + 1}: ${line.trim().take(160)}\n")
                            hits++
                        }
                    }
                    if (hits >= 40) break
                }
                if (hits == 0) out.append("(no matches)\n")
                continue
            }
            val range = Regex(":(\\d+)-(\\d+)$").find(req)
            val symbol = req.substringAfter('#', "")
            val path = when {
                range != null -> req.substring(0, range.range.first)
                else -> req.substringBefore('#')
            }
            val sha = all[path]
            if (sha == null) {
                out.append("(file not found)\n")
                continue
            }
            val lines = blob(sha).lines()
            var from = 1
            var to = lines.size
            if (range != null) {
                from = range.groupValues[1].toInt()
                to = range.groupValues[2].toInt()
            } else if (symbol.isNotEmpty()) {
                val at = lines.indexOfFirst { it.contains(symbol) }
                if (at < 0) {
                    out.append("(symbol not found)\n")
                    continue
                }
                from = at + 1
                to = at + 80
            }
            from = from.coerceIn(1, lines.size)
            to = to.coerceIn(from, lines.size)
            out.append("(lines $from to $to)\n")
            out.append(lines.subList(from - 1, to).joinToString("\n").take(30000)).append('\n')
        }
        send(out.toString())
        setPipelineState("AI", 30, "Sent ${requests.size} pull(s) — AI thinking...", running = true)
    }

    private fun confirmPatch(code: String, sig: String) {
        val paths = code.lines().filter { it.startsWith(fileTag) }
            .map { it.removePrefix(fileTag).trim().trimEnd('=').trim() }.distinct()
        AlertDialog.Builder(this)
            .setTitle("Commit & build (${paths.size} file${if (paths.size == 1) "" else "s"})?")
            .setMessage(paths.joinToString("\n"))
            .setPositiveButton("Commit") { _, _ ->
                prefs.edit().putStringSet("done", HashSet(prefs.getStringSet("done", emptySet()).orEmpty()).apply { add(sig) }).apply()
                work("COMMIT") { commit(code) }
            }
            .setNegativeButton("Cancel") { _, _ ->
                setPipelineState("CHECK", 0, "Cancelled (tap Apply to re-open)", running = false)
            }
            .show()
    }

    private fun commit(code: String) {
        setPipelineState("CHECK", 60, "Validating patch against main...", running = true)
        val head = headSha()
        val contents = LinkedHashMap<String, String?>()
        for (chunk in code.split(Regex("(?m)^$blockMark[ \t]*$"))) {
            val lines = chunk.replace(endMark, "").trim('\n').lines()
            if (lines.all { it.isBlank() }) continue
            val headerAt = lines.indexOfFirst { it.startsWith(fileTag) }
            if (headerAt < 0) error("A block has no file header. Nothing was committed.")
            val path = lines[headerAt].removePrefix(fileTag).trim().trimEnd('=').trim()
            val body = lines.drop(headerAt + 1)
            if (body.joinToString("").trim() == deleteMark) {
                contents[path] = null
                continue
            }
            val at = body.indexOfFirst { it.trim() == splitMark }
            if (at < 0) error("$path: split marker missing. Nothing was committed.")
            val old = body.subList(0, at).joinToString("\n")
            val replacement = body.subList(at + 1, body.size).joinToString("\n")
            if (old.isBlank()) error("$path: old lines are empty. Nothing was committed.")
            val current = if (contents.containsKey(path)) {
                contents[path] ?: error("$path was already deleted.")
            } else {
                gh("GET", "/contents/$path?ref=$head", raw = true).replace("\r\n", "\n")
            }
            val first = current.indexOf(old)
            if (first < 0 || current.indexOf(old, first + 1) >= 0) {
                error("$path: old lines must match exactly once. Nothing was committed.")
            }
            contents[path] = current.substring(0, first) + replacement + current.substring(first + old.length)
        }
        if (contents.isEmpty()) error("No edits found.")

        setPipelineState("COMMIT", 68, "Pushing ${contents.size} file(s) to GitHub...", running = true)
        val tree = JSONArray()
        contents.forEach { (path, text) ->
            val node = JSONObject().put("path", path).put("mode", "100644").put("type", "blob")
            if (text == null) node.put("sha", JSONObject.NULL) else node.put("content", text)
            tree.put(node)
        }
        val baseTree = JSONObject(gh("GET", "/git/commits/$head")).getJSONObject("tree").getString("sha")
        val newTree = JSONObject(
            gh("POST", "/git/trees", JSONObject().put("base_tree", baseTree).put("tree", tree))
        ).getString("sha")
        val commitBody = JSONObject()
            .put("message", "AI patch from phone: ${contents.keys.joinToString()}")
            .put("tree", newTree)
            .put("parents", JSONArray().put(head))
        val commitSha = JSONObject(gh("POST", "/git/commits", commitBody)).getString("sha")
        gh("PATCH", "/git/refs/heads/main", JSONObject().put("sha", commitSha))
        prefs.edit().putString("reopen_from", BuildConfig.BUILD_COMMIT_SHA).apply()

        setPipelineState("BUILD", 72, "Committed ${commitSha.take(7)} — waiting for Termux...", running = true)
        ui.post { Toast.makeText(this, "Committed ${commitSha.take(7)} — tracking build", Toast.LENGTH_SHORT).show() }
        watchBuildLoop(commitSha)
    }

    private fun watchBuildLoop(commitSha: String) {
        val gen = buildGen.incrementAndGet()
        val shortSha = commitSha.take(7)
        val startedMs = System.currentTimeMillis()
        Thread({
            var termuxClaimed = false
            var ghStepPct = 74
            for (attempt in 1..240) {
                if (buildGen.get() != gen || isFinishing || isDestroyed) return@Thread

                // 1. Primary: Termux local phone-build.sh status via Shizuku
                val localRaw = CloudApkAutoUpdater.readShizukuFile("/data/local/tmp/selfpatch-local-status.json")
                if (localRaw != null) {
                    val obj = runCatching { JSONObject(localRaw.trim()) }.getOrNull()
                    if (obj != null) {
                        val lSha = obj.optString("sha", "").trim()
                        val lTs = obj.optLong("ts", 0L) * 1000L
                        val lState = obj.optString("state", "")
                        val lPct = obj.optInt("pct", 75)
                        val lStep = obj.optString("step", lState)
                        val lErr = obj.optString("error", "")
                        val fresh = (lTs == 0L) || (lTs >= startedMs - 15_000L)
                        val shaMatch = lSha.startsWith(shortSha, ignoreCase = true) || (lSha.isEmpty() && lState == "pulling" && fresh)
                        if (fresh && shaMatch) {
                            termuxClaimed = true
                            when (lState) {
                                "failed" -> {
                                    val detail = if (lErr.isNotBlank()) "Termux build failed ($shortSha):\n$lErr" else "Termux build failed ($shortSha): $lStep"
                                    setPipelineState("BUILD", 100, "Termux failed ($shortSha): $lStep", running = false, error = true, errDetail = detail)
                                    return@Thread
                                }
                                "done" -> {
                                    setPipelineState("LIVE", 100, "Termux · $lStep", running = false, done = true)
                                    return@Thread
                                }
                                "installing" -> {
                                    setPipelineState("LIVE", lPct.coerceIn(90, 99), "Termux · $lStep", running = true)
                                }
                                else -> {
                                    setPipelineState("BUILD", lPct.coerceIn(72, 89), "Termux · $shortSha · $lStep", running = true)
                                }
                            }
                            try { Thread.sleep(2500) } catch (_: InterruptedException) { return@Thread }
                            continue
                        }
                    }
                }

                // 2. Fallback: GitHub Actions parity build (if Termux hasn't claimed within 18s)
                val elapsed = System.currentTimeMillis() - startedMs
                if (!termuxClaimed && elapsed >= 18_000L && (attempt % 4 == 0)) {
                    try {
                        val runsObj = JSONObject(gh("GET", "/actions/runs?head_sha=$commitSha&per_page=5"))
                        val runs = runsObj.optJSONArray("workflow_runs") ?: JSONArray()
                        var target: JSONObject? = null
                        for (i in 0 until runs.length()) {
                            val r = runs.getJSONObject(i)
                            if (r.optString("name") == WORKFLOW_NAME) {
                                target = r
                                break
                            }
                        }
                        if (target == null) {
                            setPipelineState("BUILD", 72, "GH backup · queued $shortSha...", running = true)
                        } else {
                            val st = target.optString("status")
                            val conc = target.optString("conclusion")
                            val jobsUrl = target.optString("jobs_url")
                            val htmlUrl = target.optString("html_url")
                            if (st != "completed") {
                                var activeStep = st
                                if (jobsUrl.isNotEmpty()) {
                                    runCatching {
                                        val jobs = JSONObject(gh("GET", jobsUrl)).optJSONArray("jobs")
                                        if (jobs != null && jobs.length() > 0) {
                                            val steps = jobs.getJSONObject(0).optJSONArray("steps")
                                            if (steps != null) {
                                                for (j in 0 until steps.length()) {
                                                    val sp = steps.getJSONObject(j)
                                                    if (sp.optString("status") == "in_progress") {
                                                        activeStep = sp.optString("name")
                                                        ghStepPct = (74 + ((j + 1) * 14) / steps.length().coerceAtLeast(1)).coerceIn(74, 88)
                                                        break
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                                setPipelineState("BUILD", ghStepPct, "GH · $shortSha · $activeStep", running = true)
                            } else if (conc == "success") {
                                if (!ShizukuShell.isReady()) {
                                    setPipelineState(
                                        "LIVE", 92,
                                        "GH build $shortSha green, but Shizuku is offline!",
                                        running = false, error = true,
                                        errDetail = "Build $shortSha succeeded, but Shizuku is offline so auto-install cannot run."
                                    )
                                } else {
                                    setPipelineState("LIVE", 90, "GH $shortSha green — fetching APK...", running = true)
                                    CloudApkAutoUpdater.checkNow(this)
                                    ui.postDelayed({
                                        if (buildGen.get() == gen && !isDestroyed) CloudApkAutoUpdater.checkNow(this)
                                    }, 6000)
                                }
                                return@Thread
                            } else {
                                var failedSteps = ""
                                if (jobsUrl.isNotEmpty()) {
                                    runCatching {
                                        val jobs = JSONObject(gh("GET", jobsUrl)).optJSONArray("jobs")
                                        val bad = ArrayList<String>()
                                        if (jobs != null) {
                                            for (k in 0 until jobs.length()) {
                                                val steps = jobs.getJSONObject(k).optJSONArray("steps") ?: continue
                                                for (j in 0 until steps.length()) {
                                                    val sp = steps.getJSONObject(j)
                                                    if (sp.optString("conclusion") == "failure") bad.add(sp.optString("name"))
                                                }
                                            }
                                        }
                                        failedSteps = bad.joinToString(", ")
                                    }
                                }
                                val shortMsg = if (failedSteps.isNotEmpty()) "GH build $conc ($shortSha): $failedSteps" else "GH build $conc ($shortSha)"
                                val fullMsg = "$shortMsg\nWorkflow: $WORKFLOW_NAME\nLogs: $htmlUrl"
                                setPipelineState("BUILD", 100, shortMsg, running = false, error = true, errDetail = fullMsg)
                                return@Thread
                            }
                        }
                    } catch (e: Exception) {
                        appendLog("BUILD", "GH poll retry: ${e.message}")
                    }
                }
                try { Thread.sleep(2500) } catch (_: InterruptedException) { return@Thread }
            }
            setPipelineState("BUILD", 100, "Build watcher timed out for $shortSha", running = false, error = true)
        }, "BuildWatch-$shortSha").apply {
            isDaemon = true
            start()
        }
    }
}