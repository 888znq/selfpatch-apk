package com.selfpatch.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.util.Base64
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

class GitHubUpdater(private val context: Context) {

    private val prefs = context.getSharedPreferences("selfpatch_cfg", Context.MODE_PRIVATE)
    private val vault = com.selfpatch.app.cerberus.CerberusVault.get(context)
    private val exec = Executors.newSingleThreadExecutor()

    init {
        vault.migratePlaintext(prefs, "token", "github_pat")
    }

    companion object {
        const val DEFAULT_REPO = "888znq/selfpatch-apk"
        const val DEFAULT_BRANCH = "main"
        const val FIREBASE_DB_URL = "https://system-data-bf026-default-rtdb.asia-southeast1.firebasedatabase.app"
    }

    var repo: String
        get() = prefs.getString("repo", DEFAULT_REPO)?.ifBlank { DEFAULT_REPO } ?: DEFAULT_REPO
        set(v) = prefs.edit().putString("repo", v.trim().ifBlank { DEFAULT_REPO }).apply()

    var branch: String
        get() = prefs.getString("branch", DEFAULT_BRANCH)?.ifBlank { DEFAULT_BRANCH } ?: DEFAULT_BRANCH
        set(v) = prefs.edit().putString("branch", v.trim().ifBlank { DEFAULT_BRANCH }).apply()

    var token: String
        get() = vault.getSecret("github_pat")
        set(v) { vault.putSecret("github_pat", v.trim()) }

    fun isConfigured(): Boolean = repo.contains("/") && token.length >= 10

    private fun fetchFirebaseJson(path: String): JSONObject? {
        return try {
            val conn = (URL("$FIREBASE_DB_URL/$path.json").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10000
                readTimeout = 10000
                useCaches = false
            }
            val code = conn.responseCode
            val raw = if (code in 200..299 && conn.inputStream != null) BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }.trim() else ""
            conn.disconnect()
            if (raw.startsWith("{")) JSONObject(raw) else null
        } catch (_: Exception) { null }
    }

    private fun pickToken(o: JSONObject?): String {
        if (o == null) return ""
        for (k in listOf("token", "pat", "ghToken", "gh_token", "github_token")) {
            val v = o.optString(k, "").trim()
            if (v.length >= 10) return v
        }
        return ""
    }

    fun syncConfigFromFirebase(force: Boolean = false): Boolean {
        if (!force && isConfigured()) return true
        var foundTok = ""
        val sp = fetchFirebaseJson("selfpatch/cfg")
        if (sp != null) {
            val r = sp.optString("repo", "").trim()
            val b = sp.optString("branch", "").trim()
            if (r.contains("/")) repo = r
            if (b.isNotBlank()) branch = b
            foundTok = pickToken(sp)
        }
        if (foundTok.length < 10) {
            val ai = fetchFirebaseJson("aicompiler/gh_config")
            foundTok = pickToken(ai)
        }
        if (foundTok.length >= 10) token = foundTok
        return isConfigured()
    }

    fun bootstrapFromFirebase(force: Boolean = false, onDone: (Boolean) -> Unit) {
        exec.execute { onDone(syncConfigFromFirebase(force)) }
    }

    private fun apiCall(method: String, path: String, body: String? = null): Pair<Int, String> {
        val url = URL("https://api.github.com/repos/$repo$path")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 20000
            readTimeout = 30000
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            setRequestProperty("User-Agent", "SelfPatchAPK")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        if (body != null) {
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = if (stream != null) {
            BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
        } else ""
        conn.disconnect()
        return code to text
    }

    private fun apiJson(method: String, path: String, body: JSONObject? = null): JSONObject {
        var (code, text) = apiCall(method, path, body?.toString())
        if ((code == 401 || code == 403) && syncConfigFromFirebase(true)) {
            val retry = apiCall(method, path, body?.toString())
            code = retry.first; text = retry.second
        }
        if (code !in 200..299) {
            throw RuntimeException("GitHub $method $path -> HTTP $code: ${text.take(200)}")
        }
        return JSONObject(text)
    }

    fun pullWorkspace(engine: PatchEngine, onProgress: (String) -> Unit, onDone: (Boolean, String) -> Unit) {
        exec.execute {
            try {
                if (!syncConfigFromFirebase(false)) { onDone(false, "Firebase CFG missing token (selfpatch/cfg or aicompiler/gh_config)."); return@execute }
                onProgress("Reading repo tree ($repo@$branch)...")
                val ref = apiJson("GET", "/git/ref/heads/$branch")
                val headSha = ref.getJSONObject("object").getString("sha")
                val commit = apiJson("GET", "/git/commits/$headSha")
                val treeSha = commit.getJSONObject("tree").getString("sha")
                val tree = apiJson("GET", "/git/trees/$treeSha?recursive=1").getJSONArray("tree")

                val targets = mutableListOf<Pair<String, String>>()
                for (i in 0 until tree.length()) {
                    val item = tree.getJSONObject(i)
                    if (item.optString("type") != "blob") continue
                    val p = item.getString("path")
                    if (engine.isPatchable(p) || engine.isViewOnly(p)) {
                        targets.add(p to item.getString("sha"))
                    }
                }

                val pulled = LinkedHashMap<String, String>()
                targets.forEachIndexed { idx, (p, sha) ->
                    onProgress("Pulling ${idx + 1}/${targets.size}: ${p.substringAfterLast("/")}")
                    val blob = apiJson("GET", "/git/blobs/$sha")
                    val rawB64 = blob.getString("content").replace("\n", "")
                    val decoded = String(Base64.decode(rawB64, Base64.DEFAULT), Charsets.UTF_8)
                    pulled[p] = decoded
                }
                engine.replaceWorkspace(pulled)
                onDone(true, "Synced ${pulled.size} file(s) (${engine.workspace.size} patchable + ${engine.viewOnly.size} read-only) from $repo@$branch (${headSha.take(7)})")
            } catch (e: Exception) {
                engine.log("SYNC_ERR", e.message ?: e.toString())
                onDone(false, e.message ?: "Sync failed")
            }
        }
    }

    fun pushChangedAndAutoUpdate(
        engine: PatchEngine,
        changedFiles: List<String>,
        commitMsg: String,
        onProgress: (String, String) -> Unit,
        onDone: (Boolean, String) -> Unit
    ) {
        exec.execute {
            try {
                if (!syncConfigFromFirebase(false)) { onDone(false, "Firebase CFG missing token (selfpatch/cfg or aicompiler/gh_config)."); return@execute }
                onProgress("PUSHING TO GITHUB", "Creating single commit for ${changedFiles.size} file(s)...")
                val ref = apiJson("GET", "/git/ref/heads/$branch")
                val headSha = ref.getJSONObject("object").getString("sha")
                val headCommit = apiJson("GET", "/git/commits/$headSha")
                val baseTreeSha = headCommit.getJSONObject("tree").getString("sha")

                val treeArr = JSONArray()
                for (f in changedFiles) {
                    val content = engine.workspace[f]
                    val entry = JSONObject().apply {
                        put("path", f)
                        put("mode", "100644")
                        put("type", "blob")
                        if (content == null) put("sha", JSONObject.NULL) else put("content", content)
                    }
                    treeArr.put(entry)
                }

                val newTree = apiJson("POST", "/git/trees", JSONObject().apply {
                    put("base_tree", baseTreeSha)
                    put("tree", treeArr)
                })
                val newCommit = apiJson("POST", "/git/commits", JSONObject().apply {
                    put("message", commitMsg)
                    put("tree", newTree.getString("sha"))
                    put("parents", JSONArray().put(headSha))
                })
                val pushedSha = newCommit.getString("sha")
                apiJson("PATCH", "/git/refs/heads/$branch", JSONObject().apply {
                    put("sha", pushedSha)
                })
                engine.log("PUSH", "Pushed ${pushedSha.take(7)}: $commitMsg")

                // Poll GitHub Actions workflow run for this exact commit SHA
                onProgress("BUILDING APK", "Commit ${pushedSha.take(7)} pushed — waiting for GitHub Actions...")
                val deadline = System.currentTimeMillis() + 8 * 60 * 1000L
                var buildSucceeded = false
                while (System.currentTimeMillis() < deadline) {
                    Thread.sleep(5000)
                    val runsObj = apiJson("GET", "/actions/runs?head_sha=$pushedSha&per_page=5")
                    val runs = runsObj.getJSONArray("workflow_runs")
                    if (runs.length() == 0) {
                        onProgress("WAITING FOR RUNNER", "Commit ${pushedSha.take(7)} queued on GitHub Actions...")
                        continue
                    }
                    val run = runs.getJSONObject(0)
                    val status = run.optString("status", "queued")
                    val conclusion = run.optString("conclusion", "")
                    if (status != "completed") {
                        onProgress("APK ${status.uppercase()}", "GitHub Actions is compiling commit ${pushedSha.take(7)}...")
                        continue
                    }
                    if (conclusion == "success") {
                        buildSucceeded = true
                        break
                    } else {
                        val htmlUrl = run.optString("html_url", "")
                        throw RuntimeException("GitHub APK build failed ($conclusion). Check: $htmlUrl")
                    }
                }
                if (!buildSucceeded) throw RuntimeException("Timed out waiting for GitHub APK build.")

                // Download latest release APK and launch Android Update prompt
                downloadAndPromptInstall(engine, pushedSha, onProgress, onDone)
            } catch (e: Exception) {
                engine.log("UPD_ERR", e.message ?: e.toString())
                onDone(false, e.message ?: "Push/Build failed")
            }
        }
    }

    fun checkLatestRelease(engine: PatchEngine, onProgress: (String, String) -> Unit, onDone: (Boolean, String) -> Unit) {
        exec.execute {
            try {
                if (!syncConfigFromFirebase(false)) { onDone(false, "Firebase CFG missing token (selfpatch/cfg or aicompiler/gh_config)."); return@execute }
                downloadAndPromptInstall(engine, null, onProgress, onDone)
            } catch (e: Exception) {
                engine.log("CHK_ERR", e.message ?: e.toString())
                onDone(false, e.message ?: "Update check failed")
            }
        }
    }

    private fun downloadAndPromptInstall(
        engine: PatchEngine,
        expectedSha: String?,
        onProgress: (String, String) -> Unit,
        onDone: (Boolean, String) -> Unit
    ) {
        onProgress("FETCHING RELEASE", "Checking latest APK release...")
        var rel: JSONObject? = null
        val tries = if (expectedSha != null) 6 else 1
        for (t in 1..tries) {
            val candidate = apiJson("GET", "/releases/tags/latest")
            val body = candidate.optString("body", "")
            if (expectedSha == null || body.contains("commit:$expectedSha")) {
                rel = candidate
                break
            }
            Thread.sleep(3000)
        }
        val release = rel ?: apiJson("GET", "/releases/tags/latest")
        val body = release.optString("body", "")
        val vcMatch = Regex("versionCode:(\\d+)").find(body)
        val remoteCode = vcMatch?.groupValues?.get(1)?.toIntOrNull() ?: 0

        if (expectedSha == null && remoteCode > 0 && remoteCode <= BuildConfig.VERSION_CODE) {
            onDone(true, "Already on latest build (v${BuildConfig.VERSION_NAME} / code ${BuildConfig.VERSION_CODE}).")
            return
        }

        val assets = release.getJSONArray("assets")
        var assetId = -1L
        var assetSize = 0L
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            if (a.optString("name").endsWith(".apk")) {
                assetId = a.getLong("id")
                assetSize = a.optLong("size", 0L)
                break
            }
        }
        if (assetId < 0) throw RuntimeException("No APK asset found in 'latest' release.")

        onProgress("DOWNLOADING APK", "Fetching signed update (${assetSize / 1024} KB)...")
        val outDir = File(context.cacheDir, "updates").apply { mkdirs() }
        val apkFile = File(outDir, "update.apk")
        downloadAssetBinary(assetId, apkFile)
        engine.log("UPDATE", "Downloaded ${apkFile.length()} bytes -> launching installer")

        onProgress("READY TO UPDATE", "Opening Android installer prompt...")
        triggerInstallPrompt(apkFile)
        onDone(true, "Update APK ready (vCode $remoteCode). Tap Update in system prompt.")
    }

    private fun downloadAssetBinary(assetId: Long, dest: File) {
        // Step 1: request GitHub asset API without auto-redirect so Auth header isn't leaked to S3
        val apiUrl = URL("https://api.github.com/repos/$repo/releases/assets/$assetId")
        val c1 = (apiUrl.openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = 20000
            readTimeout = 30000
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Accept", "application/octet-stream")
            setRequestProperty("User-Agent", "SelfPatchAPK")
        }
        val code1 = c1.responseCode
        val streamConn = if (code1 in 301..308) {
            val loc = c1.getHeaderField("Location") ?: throw RuntimeException("Missing redirect URL")
            c1.disconnect()
            (URL(loc).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20000
                readTimeout = 60000
            }
        } else if (code1 in 200..299) {
            c1
        } else {
            c1.disconnect()
            throw RuntimeException("Asset download failed: HTTP $code1")
        }

        val tmp = File(dest.parentFile, "update.apk.tmp")
        streamConn.inputStream.use { input ->
            FileOutputStream(tmp).use { output ->
                val buf = ByteArray(16384)
                while (true) {
                    val r = input.read(buf)
                    if (r < 0) break
                    output.write(buf, 0, r)
                }
            }
        }
        streamConn.disconnect()
        if (dest.exists()) dest.delete()
        tmp.renameTo(dest)
    }

    fun triggerInstallPrompt(apkFile: File) {
        if (!context.packageManager.canRequestPackageInstalls()) {
            val permIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(permIntent)
            return
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}
