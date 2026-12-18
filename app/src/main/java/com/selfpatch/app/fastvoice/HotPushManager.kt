package com.selfpatch.app.fastvoice

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Instant Hot Push engine: pulls changed non-compiled assets from the local Termux daemon
 * (127.0.0.1:18765), stores overrides in filesDir/hot_overrides, and notifies live views
 * in milliseconds with zero Gradle build and zero APK reinstall.
 */
object HotPushManager {

    const val ACTION_HOT_PUSH = "com.selfpatch.app.HOT_PUSH_APPLIED"
    private const val TAG = "HotPushManager"
    private const val LOCAL_BASE = "http://127.0.0.1:18765"
    private const val PREFS = "hot_push_state"
    private const val KEY_HASHES = "file_hashes_json"
    private const val KEY_GEN = "last_gen"

    private val initialized = AtomicBoolean(false)
    private val syncing = AtomicBoolean(false)
    private val ui = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<(List<String>) -> Unit>()

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        if (!initialized.compareAndSet(false, true)) return

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                if (intent?.action != ACTION_HOT_PUSH) return
                val sha = intent.getStringExtra("sha").orEmpty()
                Log.i(TAG, "Broadcast received for hot push ($sha)")
                syncFromDaemon(ctx, showToast = true)
            }
        }
        val filter = IntentFilter(ACTION_HOT_PUSH)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ctx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                ctx.registerReceiver(receiver, filter)
            }
        }.onFailure {
            Log.w(TAG, "Receiver register failed: ${it.message}")
        }

        // Quiet startup sync so any hot overrides applied before app open take effect immediately
        syncFromDaemon(ctx, showToast = false)
    }

    fun addListener(listener: (List<String>) -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: (List<String>) -> Unit) {
        listeners.remove(listener)
    }

    fun overrideRoot(context: Context): File =
        File(context.applicationContext.filesDir, "hot_overrides")

    fun normalizeAssetPath(path: String): String =
        path.replace('\\', '/')
            .removePrefix("app/src/main/assets/")
            .trimStart('/')

    fun readAssetText(context: Context, assetPath: String): String? {
        val rel = normalizeAssetPath(assetPath)
        if (rel.isEmpty() || rel.contains("..")) return null
        val ctx = context.applicationContext
        val overrideFile = File(overrideRoot(ctx), rel)
        if (overrideFile.isFile) {
            runCatching { return overrideFile.readText(Charsets.UTF_8) }
        }
        return runCatching {
            ctx.assets.open(rel).bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrNull()
    }

    fun syncFromDaemon(
        context: Context,
        showToast: Boolean = false,
        onComplete: ((List<String>) -> Unit)? = null
    ) {
        val ctx = context.applicationContext
        if (!syncing.compareAndSet(false, true)) {
            onComplete?.let { cb -> ui.post { cb(emptyList()) } }
            return
        }
        Thread({
            val changed = ArrayList<String>()
            var shortSha = ""
            try {
                val req = Request.Builder().url("$LOCAL_BASE/hot-manifest").build()
                val manifestRaw = client.newCall(req).execute().use { r ->
                    if (!r.isSuccessful) return@Thread
                    r.body?.string().orEmpty()
                }
                if (manifestRaw.isBlank()) return@Thread
                val manifest = JSONObject(manifestRaw)
                if (!manifest.optBoolean("ok", false)) return@Thread

                val gen = manifest.optInt("gen", 0)
                shortSha = manifest.optString("sha", "").take(7)
                val remoteFiles = manifest.optJSONObject("files") ?: JSONObject()

                val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val prevHashes = runCatching {
                    JSONObject(prefs.getString(KEY_HASHES, "{}") ?: "{}")
                }.getOrDefault(JSONObject())
                val nextHashes = JSONObject()
                val root = overrideRoot(ctx)
                root.mkdirs()

                // 1. Remove any previously hot-overridden files no longer in manifest (e.g. after Revert or full APK build)
                val prevKeys = prevHashes.keys()
                while (prevKeys.hasNext()) {
                    val oldRel = prevKeys.next()
                    if (!remoteFiles.has(oldRel)) {
                        val f = File(root, oldRel)
                        if (f.exists()) runCatching { f.delete() }
                        changed.add(oldRel)
                    }
                }

                // 2. Download any new or modified hot asset overrides
                val rKeys = remoteFiles.keys()
                while (rKeys.hasNext()) {
                    val rel = normalizeAssetPath(rKeys.next())
                    if (rel.isEmpty() || rel.contains("..")) continue
                    val wantHash = remoteFiles.optString(rel, "")
                    val dest = File(root, rel)
                    val haveHash = prevHashes.optString(rel, "")
                    if (wantHash.isNotEmpty() && wantHash == haveHash && dest.isFile) {
                        nextHashes.put(rel, wantHash)
                        continue
                    }
                    val enc = URLEncoder.encode(rel, "UTF-8")
                    val fReq = Request.Builder().url("$LOCAL_BASE/hot-file?path=$enc").build()
                    val ok = runCatching {
                        client.newCall(fReq).execute().use { resp ->
                            if (!resp.isSuccessful) return@use false
                            val bytes = resp.body?.bytes() ?: return@use false
                            dest.parentFile?.mkdirs()
                            val tmp = File(dest.parentFile, dest.name + ".tmp")
                            tmp.writeBytes(bytes)
                            if (!tmp.renameTo(dest)) {
                                dest.writeBytes(bytes)
                                tmp.delete()
                            }
                            true
                        }
                    }.getOrDefault(false)
                    if (ok) {
                        nextHashes.put(rel, wantHash)
                        changed.add(rel)
                    }
                }

                val prevGen = prefs.getInt(KEY_GEN, -1)
                prefs.edit()
                    .putString(KEY_HASHES, nextHashes.toString())
                    .putInt(KEY_GEN, gen)
                    .apply()

                if (changed.isNotEmpty() || (showToast && gen != prevGen)) {
                    val snapshot = changed.toList()
                    ui.post {
                        for (l in listeners) {
                            runCatching { l(snapshot) }
                        }
                        if (showToast && snapshot.isNotEmpty()) {
                            val label = if (shortSha.isNotEmpty()) "Hot Push $shortSha" else "Hot Push"
                            Toast.makeText(ctx, "$label: ${snapshot.joinToString(", ")}", Toast.LENGTH_SHORT).show()
                        }
                        onComplete?.invoke(snapshot)
                    }
                } else {
                    onComplete?.let { cb -> ui.post { cb(emptyList()) } }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Hot sync skipped: ${t.message}")
                onComplete?.let { cb -> ui.post { cb(emptyList()) } }
            } finally {
                syncing.set(false)
            }
        }, "HotPushSync").apply {
            isDaemon = true
            start()
        }
    }
}