package com.selfpatch.app.fastvoice

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.Toast
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONTokener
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

class AiPatchActivity : Activity() {

    companion object {
        private const val REPO = "888znq/selfpatch-apk"
        private const val PREFS = "ai_patch"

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
    private lateinit var web: WebView
    private var auto = true
    private var lastSig = ""
    @Volatile private var busy = false

    private val readJs = """
        (function(){
          var L=['.font-claude-response','.font-claude-message','[data-message-author-role="assistant"]','message-content','.model-response-text'];
          var els=[];
          for(var i=0;i<L.length;i++){els=document.querySelectorAll(L[i]);if(els.length)break;}
          if(!els.length)return null;
          var el=els[els.length-1];
          var nodes=el.querySelectorAll('pre code');
          if(!nodes.length)nodes=el.querySelectorAll('pre');
          var codes=[].map.call(nodes,function(n){return n.textContent;});
          var stop=document.querySelector('button[aria-label="Stop response"],button[aria-label="Stop Response"],button[data-testid="stop-button"]');
          return JSON.stringify({text:el.innerText,codes:codes,busy:!!stop,n:els.length});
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
            if (auto && !busy && host in hosts) web.evaluateJavascript(readJs) { handleReply(it) }
            ui.postDelayed(this, 2000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        web.webViewClient = WebViewClient()

        val bar = LinearLayout(this)
        fun add(label: String, onTap: (Button) -> Unit) {
            val b = Button(this)
            b.text = label
            b.setOnClickListener { onTap(b) }
            bar.addView(b)
        }
        add("Claude") { web.loadUrl("https://claude.ai/new") }
        add("ChatGPT") { web.loadUrl("https://chatgpt.com/") }
        add("Gemini") { web.loadUrl("https://gemini.google.com/app") }
        add("Start session") { startSession() }
        add("Auto: ON") { b ->
            auto = !auto
            b.text = if (auto) "Auto: ON" else "Auto: OFF"
        }
        add("GitHub key") { loadTokenFromFirebase(true) }

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.fitsSystemWindows = true
        root.addView(HorizontalScrollView(this).apply { addView(bar) })
        root.addView(web, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)

        web.loadUrl(prefs.getString("url", null) ?: "https://claude.ai/new")
        loadTokenFromFirebase(false)
        ui.postDelayed(poll, 2000)
    }

    override fun onPause() {
        super.onPause()
        web.url?.let { prefs.edit().putString("url", it).apply() }
        CookieManager.getInstance().flush()
    }

    override fun onDestroy() {
        ui.removeCallbacks(poll)
        web.destroy()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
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

    private fun show(title: String, message: String) {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                AlertDialog.Builder(this).setTitle(title).setMessage(message).setPositiveButton("OK", null).show()
            }
        }
    }

    private fun work(job: () -> Unit) {
        if (busy) return
        busy = true
        Thread {
            try {
                job()
            } catch (t: Throwable) {
                show("AI Patch error", t.message ?: t.toString())
            } finally {
                busy = false
            }
        }.start()
    }

    private fun gh(method: String, path: String, body: JSONObject? = null, raw: Boolean = false): String {
        val request = Request.Builder()
            .url("https://api.github.com/repos/$REPO$path")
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
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("ai-patch", text))
            web.evaluateJavascript("($sendJs)(${JSONObject.quote(text)})") { result ->
                if (!result.contains("ok")) {
                    Toast.makeText(this, "Chat box not found. Text is copied, so paste it.", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun startSession() = work {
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
    }

    private fun handleReply(raw: String) {
        val reply = runCatching { JSONObject(JSONTokener(raw).nextValue() as String) }.getOrNull() ?: return
        if (reply.optBoolean("busy")) return
        val codes = reply.getJSONArray("codes")
        val code = (codes.length() - 1 downTo 0)
            .map { codes.getString(it).replace("\r\n", "\n") }
            .firstOrNull { it.contains(pullEnd) || it.contains(fileTag) } ?: return
        val isPull = code.contains(pullStart) && code.contains(pullEnd)
        if (!isPull && !reply.optString("text").contains(endMark)) return
        val sig = "${reply.optInt("n")}:${code.hashCode()}"
        if (sig != lastSig) {
            lastSig = sig
            return
        }
        val done = prefs.getStringSet("done", emptySet()).orEmpty()
        if (sig in done) return
        prefs.edit().putStringSet("done", HashSet(done).apply { add(sig) }).apply()
        if (isPull) answerPull(code) else confirmPatch(code)
    }

    private fun answerPull(code: String) = work {
        val requests = code.substringAfter(pullStart).substringBefore(pullEnd)
            .lines().map { it.trim() }.filter { it.isNotEmpty() }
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
    }

    private fun confirmPatch(code: String) {
        val paths = code.lines().filter { it.startsWith(fileTag) }
            .map { it.removePrefix(fileTag).trim().trimEnd('=').trim() }.distinct()
        AlertDialog.Builder(this).setTitle("Commit and build?").setMessage(paths.joinToString("\n"))
            .setPositiveButton("Commit") { _, _ -> work { commit(code) } }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun commit(code: String) {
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
        show("Committed ${commitSha.take(7)}", "The build has started. The app restarts when it is installed.")
    }
}