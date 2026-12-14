package com.selfpatch.app.fastvoice

import android.content.Context
import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Self-healing Semantic Workflow Preference Store:
 * - O(1) RAM cache + pre-built PREFS wire string for zero-allocation IR packet injection
 * - Local JSON disk mirror for instant offline boots
 * - Lightweight OkHttp Firebase RTDB REST sync under dedicated branch `selfpatch/appWorkflows`
 *   (strictly isolated from `splitView/main`, `textNotes/...`, and `grids/...`).
 */
object WorkflowPreferenceStore {

    private const val TAG = "HotCache"
    private const val DB_BASE_URL = "https://system-data-bf026-default-rtdb.asia-southeast1.firebasedatabase.app"
    private const val DB_BRANCH = "selfpatch/appWorkflows"
    private const val LOCAL_FILE_NAME = "workflow_prefs_v1.json"

    data class WorkflowPref(
        val intent: String,
        val targetPkg: String,
        val appLabel: String,
        val method: String,
        val opcodeTemplate: String,
        val notes: String = "",
        val updatedAt: Long = System.currentTimeMillis(),
        val triggerPhrase: String = ""
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("targetPkg", targetPkg)
            put("appLabel", appLabel)
            put("method", method)
            put("opcodeTemplate", opcodeTemplate)
            put("notes", notes)
            put("triggerPhrase", triggerPhrase)
            put("updatedAt", updatedAt)
        }

        companion object {
            fun fromJson(intentKey: String, obj: JSONObject): WorkflowPref? {
                val key = sanitizeIntentKey(intentKey)
                val pkg = obj.optString("targetPkg", "").trim()
                val tpl = obj.optString("opcodeTemplate", "").trim()
                if (key.isEmpty() || (pkg.isEmpty() && tpl.isEmpty())) return null
                return WorkflowPref(
                    intent = key,
                    targetPkg = pkg,
                    appLabel = obj.optString("appLabel", "").trim().ifBlank { pkg.substringAfterLast('.') },
                    method = obj.optString("method", "OPEN_URL").trim().uppercase(Locale.US),
                    opcodeTemplate = tpl,
                    notes = obj.optString("notes", "").trim(),
                    updatedAt = obj.optLong("updatedAt", 0L),
                    triggerPhrase = obj.optString("triggerPhrase", "").trim()
                )
            }
        }
    }

    private val cache = ConcurrentHashMap<String, WorkflowPref>()
    private val localLoaded = AtomicBoolean(false)
    private val syncInFlight = AtomicBoolean(false)
    private val ioExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "WorkflowPrefSync").apply {
            priority = Thread.NORM_PRIORITY
            isDaemon = true
        }
    }
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .build()

    @Volatile private var appCtx: Context? = null
    @Volatile private var cachedWireLine: String = ""
    @Volatile private var localTaughtMap: Map<String, CommandRecord> = emptyMap()
    @Volatile private var localTaughtTemplates: List<OpcodeIrEngine.CompiledTemplate> = emptyList()
    private val volatileTapOpRe = Regex("(^|[;>])\\s*T:\\d+", RegexOption.IGNORE_CASE)

    fun sanitizeIntentKey(raw: String): String {
        val sb = StringBuilder(32)
        var lastUnder = false
        for (ch in raw.trim().uppercase(Locale.US)) {
            if ((ch in 'A'..'Z') || (ch in '0'..'9')) {
                sb.append(ch)
                lastUnder = false
            } else if ((ch == '_' || ch == '-' || ch == ' ') && sb.isNotEmpty() && !lastUnder) {
                sb.append('_')
                lastUnder = true
            }
            if (sb.length >= 48) break
        }
        val cleaned = sb.toString().trimEnd('_')
        if (cleaned.isNotEmpty()) return cleaned
        val trimmed = raw.trim()
        return if (trimmed.isNotEmpty()) "TAUGHT_${kotlin.math.abs(trimmed.hashCode())}" else ""
    }

    fun initLocalOnly(ctx: Context) {
        val app = ctx.applicationContext
        appCtx = app
        if (localLoaded.compareAndSet(false, true)) {
            loadLocalFile(app)
        }
    }

    fun initAndSyncAsync(ctx: Context) {
        val app = ctx.applicationContext
        initLocalOnly(app)
        ioExec.execute { syncFromFirebase(app) }
    }

    fun matchLocalTaughtO1(rawIndic: String, asciiSeg: String): CommandRecord? {
        val map = localTaughtMap
        if (map.isEmpty()) return null
        if (rawIndic.isNotEmpty()) map[rawIndic]?.let { return it }
        if (asciiSeg.isNotEmpty()) map[asciiSeg]?.let { return it }
        return null
    }

    fun matchLocalTaughtTemplateO1(words: List<String>): OpcodeIrEngine.TemplateMatch? {
        val tpls = localTaughtTemplates
        if (tpls.isEmpty() || words.size < 2) return null
        return OpcodeIrEngine.matchTemplates(tpls, words, 0)
    }

    fun get(intent: String): WorkflowPref? {
        val key = sanitizeIntentKey(intent)
        if (key.isEmpty()) return null
        return cache[key]
    }

    fun preferredPackageFor(intent: String): String =
        get(intent)?.targetPkg.orEmpty()

    /**
     * Hardcoded Brave YouTube workflow is always authoritative for PLAY_SONG.
     */
    fun isBraveYoutubeSongPref(): Boolean = true

    fun snapshotAll(): Map<String, WorkflowPref> = HashMap(cache)

    fun wireLine(): String = cachedWireLine

    fun appendPrefsWire(packet: String): String {
        val wire = cachedWireLine
        if (wire.isEmpty()) return packet
        return if (packet.isEmpty()) wire else "$packet\n$wire"
    }

    fun saveAndSync(ctx: Context, rawPref: WorkflowPref): WorkflowPref? {
        val app = ctx.applicationContext
        appCtx = app
        val key = sanitizeIntentKey(rawPref.intent)
        if (key.isEmpty()) return null
        val clean = rawPref.copy(
            intent = key,
            targetPkg = rawPref.targetPkg.trim(),
            appLabel = rawPref.appLabel.trim().ifBlank { rawPref.targetPkg.substringAfterLast('.') },
            method = rawPref.method.trim().uppercase(Locale.US).ifBlank { "OPEN_URL" },
            opcodeTemplate = rawPref.opcodeTemplate.trim(),
            notes = rawPref.notes.trim().take(140),
            updatedAt = System.currentTimeMillis(),
            triggerPhrase = rawPref.triggerPhrase.trim().take(80)
        )
        cache[key] = clean
        rebuildWireLine()
        Log.i(TAG, "PREF-SAVE $key -> ${clean.targetPkg} (${clean.method} | ${clean.opcodeTemplate})")
        ioExec.execute {
            saveLocalFile(app)
            putSingleToFirebase(clean)
        }
        return clean
    }

    private fun rebuildWireLine() {
        if (cache.isEmpty()) {
            cachedWireLine = ""
            localTaughtMap = emptyMap()
            localTaughtTemplates = emptyList()
            return
        }
        val entries = cache.values.sortedBy { it.intent }
        val sb = StringBuilder(entries.size * 84 + 16)
        sb.append("PREFS:")
        for ((idx, p) in entries.withIndex()) {
            if (idx > 0) sb.append(';')
            sb.append(p.intent).append('=').append(p.targetPkg.ifBlank { p.appLabel })
            val trig = p.triggerPhrase.replace(';', ' ').replace('[', ' ').replace(']', ' ').replace('\n', ' ').trim()
            if (trig.isNotEmpty()) {
                sb.append('[').append(trig.take(42)).append(']')
            }
            val tpl = p.opcodeTemplate.replace(';', '>').replace('\n', ' ').trim()
            if (tpl.isNotEmpty()) {
                sb.append('(').append(tpl.take(140)).append(')')
            }
        }
        cachedWireLine = sb.toString()
        rebuildLocalTaughtIndex(entries)
    }

    private fun rebuildLocalTaughtIndex(entries: List<WorkflowPref>) {
        val nextMap = HashMap<String, CommandRecord>(entries.size * 2)
        val nextTpls = ArrayList<OpcodeIrEngine.CompiledTemplate>()
        for (p in entries) {
            if (p.intent == "PLAY_SONG") continue
            val trig = p.triggerPhrase.trim()
            val rawTpl = p.opcodeTemplate.trim()
            if (trig.length < 3 || rawTpl.isEmpty()) continue
            if (TwoStepVoiceMatcher.normalizeSpoken(trig).startsWith("play ")) continue
            if (rawTpl.contains('{') || rawTpl.contains('}')) continue
            if (volatileTapOpRe.containsMatchIn(rawTpl)) continue
            val parsed = OpcodeIrEngine.parseOpcodeProgram(rawTpl)
            if (parsed.isNoop || parsed.badTokens > 0 || parsed.steps.isEmpty()) continue

            val rec = CommandRecord(
                triggerName = trig,
                voiceVectors = emptyList(),
                preWarmedAction = ActionSpec.RecordedMacroAction(parsed.steps),
                enabled = true
            )
            val indicKey = WorkflowDisambiguator.normalizePreserveIndic(trig)
            if (indicKey.length >= 3) nextMap.putIfAbsent(indicKey, rec)
            val asciiKey = TwoStepVoiceMatcher.normalizeSpoken(trig)
            if (asciiKey.length >= 3) nextMap.putIfAbsent(asciiKey, rec)

            val generalized = OpcodeIrEngine.autoGeneralizeOnSave(trig, parsed.steps)
            if (generalized != null) {
                val (tplPhrase, tplSteps) = generalized
                val tplRec = CommandRecord(
                    triggerName = tplPhrase,
                    voiceVectors = emptyList(),
                    preWarmedAction = ActionSpec.RecordedMacroAction(tplSteps),
                    enabled = true
                )
                OpcodeIrEngine.compileTemplate(tplRec, tplPhrase)?.let(nextTpls::add)
            }
        }
        localTaughtMap = nextMap
        localTaughtTemplates = nextTpls
        if (nextMap.isNotEmpty() || nextTpls.isNotEmpty()) {
            Log.i(TAG, "HOT-TAUGHT compiled ${nextMap.size} O(1) key(s) + ${nextTpls.size} template(s) for 0ms local replay")
        }
    }

    private fun loadLocalFile(ctx: Context) {
        runCatching {
            val f = File(ctx.filesDir, LOCAL_FILE_NAME)
            if (!f.exists()) return
            val root = JSONObject(f.readText(Charsets.UTF_8))
            val keys = root.keys()
            var loaded = 0
            while (keys.hasNext()) {
                val k = keys.next()
                val obj = root.optJSONObject(k) ?: continue
                val pref = WorkflowPref.fromJson(k, obj) ?: continue
                cache[pref.intent] = pref
                loaded++
            }
            rebuildWireLine()
            Log.i(TAG, "PREF-LOCAL loaded $loaded rule(s)")
        }.onFailure {
            Log.w(TAG, "PREF-LOCAL read failed: ${it.message}")
        }
    }

    private fun saveLocalFile(ctx: Context) {
        runCatching {
            val root = JSONObject()
            for ((k, v) in cache) {
                root.put(k, v.toJson())
            }
            val tmp = File(ctx.filesDir, "$LOCAL_FILE_NAME.tmp")
            val dst = File(ctx.filesDir, LOCAL_FILE_NAME)
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(dst)) {
                dst.writeText(root.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        }.onFailure {
            Log.w(TAG, "PREF-LOCAL write failed: ${it.message}")
        }
    }

    private fun syncFromFirebase(ctx: Context) {
        if (!syncInFlight.compareAndSet(false, true)) return
        try {
            val url = "$DB_BASE_URL/$DB_BRANCH.json"
            val req = Request.Builder().url(url).get().build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.w(TAG, "PREF-RTDB bootstrap HTTP ${resp.code}")
                    return
                }
                val body = resp.body?.string()?.trim().orEmpty()
                if (body.isEmpty() || body == "null") {
                    if (cache.isNotEmpty()) {
                        for (localPref in cache.values) putSingleToFirebase(localPref)
                    }
                    Log.i(TAG, "PREF-RTDB bootstrap empty (local=${cache.size})")
                    return
                }
                val root = JSONObject(body)
                var mergedRemote = 0
                val remoteKeys = HashSet<String>()
                val keys = root.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val obj = root.optJSONObject(k) ?: continue
                    val remote = WorkflowPref.fromJson(k, obj) ?: continue
                    remoteKeys.add(remote.intent)
                    val local = cache[remote.intent]
                    if (local == null || remote.updatedAt >= local.updatedAt) {
                        cache[remote.intent] = remote
                        mergedRemote++
                    } else if (local.updatedAt > remote.updatedAt) {
                        putSingleToFirebase(local)
                    }
                }
                for ((k, local) in cache) {
                    if (k !in remoteKeys) putSingleToFirebase(local)
                }
                rebuildWireLine()
                saveLocalFile(ctx)
                Log.i(TAG, "PREF-RTDB synced remote=$mergedRemote total=${cache.size}")
            }
        } catch (err: Throwable) {
            Log.w(TAG, "PREF-RTDB bootstrap err: ${err.message}")
        } finally {
            syncInFlight.set(false)
        }
    }

    private fun putSingleToFirebase(pref: WorkflowPref) {
        val url = "$DB_BASE_URL/$DB_BRANCH/${pref.intent}.json"
        val mediaType = "application/json; charset=utf-8".toMediaType()
        val payload = pref.toJson().toString()
        for (attempt in 1..2) {
            val ok = runCatching {
                val req = Request.Builder()
                    .url(url)
                    .put(payload.toRequestBody(mediaType))
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        Log.i(TAG, "PREF-RTDB PUT ok ${pref.intent} -> ${pref.targetPkg}")
                        true
                    } else {
                        Log.w(TAG, "PREF-RTDB PUT ${pref.intent} HTTP ${resp.code} (try $attempt)")
                        false
                    }
                }
            }.onFailure {
                Log.w(TAG, "PREF-RTDB PUT ${pref.intent} err (try $attempt): ${it.message}")
            }.getOrDefault(false)
            if (ok) return
            if (attempt == 1) runCatching { Thread.sleep(350L) }
        }
    }
}
