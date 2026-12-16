package com.selfpatch.app

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.TreeMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bare-Metal L1/L2 HotCache for Android:
 * - L1 RAM: lock-free ConcurrentHashMap per repo (0 ms reads, alphabetical ordering)
 * - L1 Disk: crash-proof SQLite WAL (hotcache_l1.db) for instant cold boot
 * - L2 Edge Sync: persistent Firebase RTDB SSE listener on /hotcache/deltas/<owner>~<repo>.json
 *   with Firebase-safe array upsert decoding, OID echo suppression, and optimistic rollback.
 */
object HotCacheStore {

    const val VERSION = "BARE_METAL_HOTCACHE_ANDROID_V1"
    const val DEFAULT_APK_REPO = "888znq/selfpatch-apk"
    const val DEFAULT_FB_URL = "https://system-data-bf026-default-rtdb.asia-southeast1.firebasedatabase.app"

    private const val TAG = "HotCacheL1"
    private const val MAX_METRICS = 50
    private val SKIP_PREFIXES = listOf(".git/", "node_modules/", "build/", ".gradle/", "app/build/", "app/libs/", "dist/", "out/")
    private val SKIP_FILES = setOf("package-lock.json", "yarn.lock", "pnpm-lock.yaml", "gradle.lockfile")
    private val BINARY_EXT_RE = Regex("(?i)\\.(apk|aar|jar|jks|keystore|png|jpg|jpeg|webp|gif|ico|pdf|zip|gz|tar|onnx|tflite|bin|so|wasm|mp3|mp4|wav|ttf|otf|woff2?)$")

    data class DeltaEvent(
        val repoId: String,
        val headOid: String,
        val upserts: Map<String, String>,
        val deletes: List<String>,
        val fromSelf: Boolean
    )

    data class RollbackToken(
        val repoId: String,
        val prevHeadOid: String,
        val prevFiles: Map<String, String?>
    )

    data class MetricEntry(
        val ts: Long,
        val repoId: String,
        val op: String,
        val mode: String,
        val headOid: String,
        val fileCount: Int,
        val l1ReadMs: Long,
        val gqlMs: Long,
        val totalMs: Long,
        val retries: Int,
        val ok: Boolean,
        val note: String
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("ts", ts)
            put("repo", repoId)
            put("op", op)
            put("mode", mode)
            put("headOid", headOid.take(7))
            put("files", fileCount)
            put("t_l1_read", l1ReadMs)
            put("t_gql", gqlMs)
            put("t_total", totalMs)
            put("retries", retries)
            put("ok", ok)
            if (note.isNotEmpty()) put("note", note)
        }
    }

    private class RepoEntry(
        val repoId: String,
        @Volatile var branch: String = "main",
        @Volatile var headOid: String = "",
        @Volatile var updatedAt: Long = 0L,
        @Volatile var lastSelfOid: String = "",
        val files: ConcurrentHashMap<String, String> = ConcurrentHashMap()
    )

    private class CacheDbHelper(ctx: Context) : SQLiteOpenHelper(ctx, "hotcache_l1.db", null, 1) {
        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            db.enableWriteAheadLogging()
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS repos (" +
                    "repo_id TEXT PRIMARY KEY, " +
                    "branch TEXT NOT NULL, " +
                    "head_oid TEXT NOT NULL, " +
                    "updated_at INTEGER NOT NULL)"
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS files (" +
                    "repo_id TEXT NOT NULL, " +
                    "path TEXT NOT NULL, " +
                    "content TEXT NOT NULL, " +
                    "PRIMARY KEY (repo_id, path))"
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}
    }

    private val initialized = AtomicBoolean(false)
    private val repos = ConcurrentHashMap<String, RepoEntry>()
    private val activeWatchers = ConcurrentHashMap<String, AtomicBoolean>()
    private val listeners = CopyOnWriteArrayList<(DeltaEvent) -> Unit>()
    private val metricsLock = Any()
    private val metrics = ArrayDeque<MetricEntry>(MAX_METRICS + 2)
    private val dbExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "HotCacheWalIO").apply { isDaemon = true }
    }

    @Volatile private var dbHelper: CacheDbHelper? = null

    fun isTextPatchable(path: String): Boolean {
        val clean = path.trimStart('/')
        if (clean.isEmpty()) return false
        for (p in SKIP_PREFIXES) {
            if (clean.startsWith(p)) return false
        }
        val base = clean.substringAfterLast('/')
        if (base in SKIP_FILES) return false
        if (BINARY_EXT_RE.containsMatchIn(base)) return false
        return true
    }

    fun init(context: Context) {
        if (!initialized.compareAndSet(false, true)) return
        val app = context.applicationContext
        val helper = CacheDbHelper(app)
        dbHelper = helper
        val t0 = SystemClock.elapsedRealtime()
        runCatching { hydrateFromSqlite(helper) }
            .onFailure { Log.w(TAG, "SQLite WAL hydrate warning: ${it.message}") }
        val ms = SystemClock.elapsedRealtime() - t0
        Log.i(TAG, "$VERSION ready in ${ms}ms (repos=${repos.size})")
    }

    private fun hydrateFromSqlite(helper: CacheDbHelper) {
        val db = helper.readableDatabase
        db.rawQuery("SELECT repo_id, branch, head_oid, updated_at FROM repos", null).use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0)
                val entry = RepoEntry(
                    repoId = id,
                    branch = c.getString(1).ifBlank { "main" },
                    headOid = c.getString(2).orEmpty(),
                    updatedAt = c.getLong(3)
                )
                repos[id] = entry
            }
        }
        db.rawQuery("SELECT repo_id, path, content FROM files", null).use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0)
                val entry = repos.computeIfAbsent(id) { RepoEntry(it) }
                entry.files[c.getString(1)] = c.getString(2)
            }
        }
    }

    private fun entryOf(repoId: String): RepoEntry =
        repos.computeIfAbsent(repoId.trim()) { RepoEntry(it) }

    fun getHeadOid(repoId: String): String =
        repos[repoId.trim()]?.headOid.orEmpty()

    fun getFile(repoId: String, path: String): String? =
        repos[repoId.trim()]?.files?.get(path.trimStart('/'))

    fun getFilesSorted(repoId: String): TreeMap<String, String> {
        val out = TreeMap<String, String>()
        val entry = repos[repoId.trim()] ?: return out
        for ((k, v) in entry.files) {
            if (isTextPatchable(k)) out[k] = v
        }
        return out
    }

    /**
     * Resolves a UI asset (e.g. content-swipe.js, adblock_rules.json) directly from L1 RAM
     * before falling back to local disk or APK assets.
     */
    fun getUiAsset(fileName: String, primaryRepo: String = DEFAULT_APK_REPO): String? {
        val clean = fileName.trimStart('/')
        getFile(primaryRepo, "app/src/main/assets/ui/$clean")?.let { return it }
        getFile("888znq/EXTOS", clean)?.let { return it }
        getFile("888znq/EXTOS", "js/$clean")?.let { return it }
        return null
    }

    fun addDeltaListener(cb: (DeltaEvent) -> Unit) {
        listeners.addIfAbsent(cb)
    }

    fun removeDeltaListener(cb: (DeltaEvent) -> Unit) {
        listeners.remove(cb)
    }

    fun markSelfCommitOid(repoId: String, oid: String) {
        if (oid.isBlank()) return
        val e = entryOf(repoId)
        e.lastSelfOid = oid
        e.headOid = oid
        e.updatedAt = System.currentTimeMillis()
    }

    fun snapshotForRollback(repoId: String, paths: Collection<String>): RollbackToken {
        val e = entryOf(repoId)
        val prev = LinkedHashMap<String, String?>(paths.size)
        for (p in paths) {
            val k = p.trimStart('/')
            prev[k] = e.files[k]
        }
        return RollbackToken(repoId.trim(), e.headOid, prev)
    }

    fun applyOptimistic(
        repoId: String,
        upserts: Map<String, String>,
        deletes: List<String>,
        newHeadOid: String = ""
    ) {
        val e = entryOf(repoId)
        val normUpserts = LinkedHashMap<String, String>(upserts.size)
        for ((rawPath, rawTxt) in upserts) {
            val k = rawPath.trimStart('/')
            val v = rawTxt.replace("\r\n", "\n")
            e.files[k] = v
            normUpserts[k] = v
        }
        val normDeletes = deletes.map { it.trimStart('/') }
        for (d in normDeletes) e.files.remove(d)
        if (newHeadOid.isNotBlank()) {
            e.headOid = newHeadOid
            e.lastSelfOid = newHeadOid
        }
        e.updatedAt = System.currentTimeMillis()
        persistDeltaAsync(e.repoId, e.branch, e.headOid, e.updatedAt, normUpserts, normDeletes)
        notifyListeners(DeltaEvent(e.repoId, e.headOid, normUpserts, normDeletes, fromSelf = true))
    }

    fun rollback(token: RollbackToken) {
        val e = entryOf(token.repoId)
        e.headOid = token.prevHeadOid
        val restored = LinkedHashMap<String, String>()
        val removed = ArrayList<String>()
        for ((k, prevVal) in token.prevFiles) {
            if (prevVal == null) {
                e.files.remove(k)
                removed.add(k)
            } else {
                e.files[k] = prevVal
                restored[k] = prevVal
            }
        }
        e.updatedAt = System.currentTimeMillis()
        persistDeltaAsync(e.repoId, e.branch, e.headOid, e.updatedAt, restored, removed)
    }

    fun putFullRepo(repoId: String, branch: String, headOid: String, files: Map<String, String>) {
        val e = entryOf(repoId)
        val clean = TreeMap<String, String>()
        for ((rawPath, rawTxt) in files) {
            val k = rawPath.trimStart('/')
            if (isTextPatchable(k)) clean[k] = rawTxt.replace("\r\n", "\n")
        }
        e.branch = branch.ifBlank { "main" }
        e.headOid = headOid
        e.updatedAt = System.currentTimeMillis()
        e.files.clear()
        e.files.putAll(clean)
        persistFullAsync(e.repoId, e.branch, e.headOid, e.updatedAt, clean)
        notifyListeners(DeltaEvent(e.repoId, e.headOid, clean, emptyList(), fromSelf = true))
    }

    fun recordMetric(
        repoId: String,
        op: String,
        mode: String,
        headOid: String,
        fileCount: Int,
        l1ReadMs: Long,
        gqlMs: Long,
        totalMs: Long,
        retries: Int = 0,
        ok: Boolean = true,
        note: String = ""
    ) {
        val entry = MetricEntry(
            ts = System.currentTimeMillis(),
            repoId = repoId,
            op = op,
            mode = mode,
            headOid = headOid,
            fileCount = fileCount,
            l1ReadMs = l1ReadMs,
            gqlMs = gqlMs,
            totalMs = totalMs,
            retries = retries,
            ok = ok,
            note = note
        )
        synchronized(metricsLock) {
            if (metrics.size >= MAX_METRICS) metrics.removeFirst()
            metrics.addLast(entry)
        }
        Log.i(TAG, "TELEMETRY $op [$mode] repo=$repoId head=${headOid.take(7)} l1=${l1ReadMs}ms gql=${gqlMs}ms total=${totalMs}ms retries=$retries ok=$ok $note")
    }

    fun getMetricsJson(): String {
        val arr = JSONArray()
        synchronized(metricsLock) {
            for (m in metrics) arr.put(m.toJson())
        }
        return arr.toString()
    }

    fun startWatch(repoId: String, fbBaseUrl: String = DEFAULT_FB_URL) {
        val cleanRepo = repoId.trim()
        if (!cleanRepo.contains("/")) return
        val flag = activeWatchers.computeIfAbsent(cleanRepo) { AtomicBoolean(false) }
        if (!flag.compareAndSet(false, true)) return
        Thread({ sseLoop(cleanRepo, fbBaseUrl.trimEnd('/'), flag) }, "HotCacheSSE-$cleanRepo").apply {
            isDaemon = true
            start()
        }
    }

    private fun firebaseDeltaKey(repoId: String): String =
        repoId.replace("/", "~").replace(Regex("[.#$\\[\\]]"), "_")

    private fun sseLoop(repoId: String, fbBaseUrl: String, active: AtomicBoolean) {
        val key = firebaseDeltaKey(repoId)
        val urlStr = "$fbBaseUrl/hotcache/deltas/${URLEncoder.encode(key, "UTF-8")}.json"
        var backoffMs = 2000L

        while (active.get()) {
            var conn: HttpURLConnection? = null
            try {
                // Fast initial snapshot read
                fetchDeltaOnce(repoId, urlStr)

                conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 15000
                    readTimeout = 0 // persistent SSE stream
                    useCaches = false
                    setRequestProperty("Accept", "text/event-stream")
                    setRequestProperty("Cache-Control", "no-cache")
                }
                val code = conn.responseCode
                if (code !in 200..299) {
                    Log.w(TAG, "SSE HTTP $code for $repoId")
                } else {
                    backoffMs = 2000L
                    BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                        var eventName = ""
                        while (active.get()) {
                            val line = reader.readLine() ?: break
                            when {
                                line.startsWith("event:") -> eventName = line.substring(6).trim()
                                line.startsWith("data:") -> {
                                    val payload = line.substring(5).trim()
                                    if ((eventName == "put" || eventName == "patch") &&
                                        payload.isNotEmpty() && payload != "null"
                                    ) {
                                        handleSseEnvelope(repoId, urlStr, payload)
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "SSE reconnect ($repoId): ${t.message}")
            } finally {
                runCatching { conn?.disconnect() }
            }
            try {
                Thread.sleep(backoffMs)
            } catch (_: InterruptedException) {
                return
            }
            backoffMs = (backoffMs * 2L).coerceAtMost(30000L)
        }
    }

    private fun fetchDeltaOnce(repoId: String, urlStr: String) {
        runCatching {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8000
                readTimeout = 10000
                useCaches = false
            }
            val code = conn.responseCode
            val raw = if (code in 200..299 && conn.inputStream != null) {
                BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }.trim()
            } else ""
            conn.disconnect()
            if (raw.startsWith("{")) applyRemoteDelta(repoId, JSONObject(raw))
        }
    }

    private fun handleSseEnvelope(repoId: String, urlStr: String, payload: String) {
        runCatching {
            val env = JSONObject(payload)
            val path = env.optString("path", "/")
            val dataObj = env.optJSONObject("data")
            if (path == "/" && dataObj != null) {
                applyRemoteDelta(repoId, dataObj)
            } else if (path != "/") {
                fetchDeltaOnce(repoId, urlStr)
            }
        }
    }

    fun applyRemoteDelta(repoId: String, delta: JSONObject) {
        val e = entryOf(repoId)
        val remoteOid = delta.optString("headOid", "").trim()
        val remoteBranch = delta.optString("branch", "").trim()
        if (remoteBranch.isNotEmpty()) e.branch = remoteBranch

        // OID echo suppression: skip redundant RAM/WAL writes for our own just-pushed commit
        if (remoteOid.isNotEmpty() &&
            (remoteOid == e.lastSelfOid || (remoteOid == e.headOid && e.files.isNotEmpty()))
        ) {
            return
        }

        val upsertsMap = LinkedHashMap<String, String>()
        val upsertsAny = delta.opt("upserts")
        when (upsertsAny) {
            is JSONArray -> {
                for (i in 0 until upsertsAny.length()) {
                    val item = upsertsAny.optJSONObject(i) ?: continue
                    val fp = item.optString("path", "").trimStart('/')
                    if (fp.isEmpty() || !isTextPatchable(fp)) continue
                    val content = item.optString("content", "").replace("\r\n", "\n")
                    e.files[fp] = content
                    upsertsMap[fp] = content
                }
            }
            is JSONObject -> {
                val keys = upsertsAny.keys()
                while (keys.hasNext()) {
                    val rawKey = keys.next()
                    val fp = rawKey.trimStart('/')
                    if (fp.isEmpty() || !isTextPatchable(fp)) continue
                    val v = upsertsAny.opt(rawKey)
                    val content = when (v) {
                        is String -> v
                        is JSONObject -> v.optString("content", "")
                        else -> ""
                    }.replace("\r\n", "\n")
                    e.files[fp] = content
                    upsertsMap[fp] = content
                }
            }
        }

        val deletesList = ArrayList<String>()
        val delArr = delta.optJSONArray("deletes")
        if (delArr != null) {
            for (i in 0 until delArr.length()) {
                val fp = delArr.optString(i, "").trimStart('/')
                if (fp.isNotEmpty()) {
                    e.files.remove(fp)
                    deletesList.add(fp)
                }
            }
        }

        if (remoteOid.isNotEmpty()) e.headOid = remoteOid
        e.updatedAt = delta.optLong("ts", System.currentTimeMillis())

        persistDeltaAsync(e.repoId, e.branch, e.headOid, e.updatedAt, upsertsMap, deletesList)
        notifyListeners(DeltaEvent(e.repoId, e.headOid, upsertsMap, deletesList, fromSelf = false))
        Log.i(TAG, "L2->L1 delta applied: $repoId head=${e.headOid.take(7)} +${upsertsMap.size}/-${deletesList.size}")
    }

    private fun notifyListeners(ev: DeltaEvent) {
        for (cb in listeners) runCatching { cb(ev) }
    }

    private fun persistFullAsync(
        repoId: String,
        branch: String,
        headOid: String,
        updatedAt: Long,
        files: Map<String, String>
    ) {
        val helper = dbHelper ?: return
        val snapshotCopy = LinkedHashMap(files)
        dbExec.execute {
            runCatching {
                val db = helper.writableDatabase
                db.beginTransaction()
                try {
                    val rcv = ContentValues().apply {
                        put("repo_id", repoId)
                        put("branch", branch)
                        put("head_oid", headOid)
                        put("updated_at", updatedAt)
                    }
                    db.insertWithOnConflict("repos", null, rcv, SQLiteDatabase.CONFLICT_REPLACE)
                    db.delete("files", "repo_id = ?", arrayOf(repoId))
                    for ((fp, txt) in snapshotCopy) {
                        val fcv = ContentValues().apply {
                            put("repo_id", repoId)
                            put("path", fp)
                            put("content", txt)
                        }
                        db.insertWithOnConflict("files", null, fcv, SQLiteDatabase.CONFLICT_REPLACE)
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }.onFailure { Log.w(TAG, "WAL persistFull err: ${it.message}") }
        }
    }

    private fun persistDeltaAsync(
        repoId: String,
        branch: String,
        headOid: String,
        updatedAt: Long,
        upserts: Map<String, String>,
        deletes: List<String>
    ) {
        val helper = dbHelper ?: return
        val upCopy = LinkedHashMap(upserts)
        val delCopy = ArrayList(deletes)
        dbExec.execute {
            runCatching {
                val db = helper.writableDatabase
                db.beginTransaction()
                try {
                    val rcv = ContentValues().apply {
                        put("repo_id", repoId)
                        put("branch", branch)
                        put("head_oid", headOid)
                        put("updated_at", updatedAt)
                    }
                    db.insertWithOnConflict("repos", null, rcv, SQLiteDatabase.CONFLICT_REPLACE)
                    for ((fp, txt) in upCopy) {
                        val fcv = ContentValues().apply {
                            put("repo_id", repoId)
                            put("path", fp)
                            put("content", txt)
                        }
                        db.insertWithOnConflict("files", null, fcv, SQLiteDatabase.CONFLICT_REPLACE)
                    }
                    for (fp in delCopy) {
                        db.delete("files", "repo_id = ? AND path = ?", arrayOf(repoId, fp))
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }.onFailure { Log.w(TAG, "WAL persistDelta err: ${it.message}") }
        }
    }
}