package com.selfpatch.app.fastvoice

import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.selfpatch.app.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

/**
 * Thread-safe, atomic in-RAM 3-Column Hot Cache:
 *   Column 1: triggerName
 *   Column 2: voiceVectors (multi-environment L2-normalized embeddings, capped at 18)
 *   Column 3: preWarmedAction (DirectSystemAction / RecordedMacroAction)
 * Persisted atomically to local internal storage; 100% offline.
 */
object CommandRegistry {

    private const val TAG = "HotCache"
    private const val STORAGE_FILE = "fastvoice_registry.json"
    const val HARDCODED_GEMINI_API_KEY = ""
    const val NEGATIVE_NOISE_KEY = "__negative_noise__"
    const val MAX_VECTORS_PER_COMMAND = 18
    const val MAX_NOISE_VECTORS = 36
    const val ADAPT_DELAY_MS = 3000L

    data class Config(
        val matchThreshold: Float = 0.85f,
        val adaptMin: Float = 0.82f,
        val adaptMax: Float = 0.92f,
        val autoAdaptEnabled: Boolean = true,
        val learnerEnabled: Boolean = true,
        val geminiApiKeyOverride: String = "",
        val autoSaveOnAutoSuccess: Boolean = false,
        val fastestModeEnabled: Boolean = true
    )

    data class HotSnapshot(
        val commands: List<CommandRecord>,
        val noiseVectors: List<FloatArray>,
        val config: Config
    )

    sealed class MatchResult {
        data class Hit(val record: CommandRecord, val score: Float, val inAdaptBand: Boolean) : MatchResult()
        data class NoiseSuppressed(val noiseScore: Float) : MatchResult()
        data class Unknown(val bestCmdScore: Float, val bestNoiseScore: Float) : MatchResult()
    }

    data class PendingAdaptation(
        val commandId: String,
        val triggerName: String,
        val vector: FloatArray,
        val score: Float
    )

    private val snapshotRef = AtomicReference(HotSnapshot(emptyList(), emptyList(), Config()))
    private val writeLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    @Volatile private var appCtx: Context? = null
    @Volatile private var initialized = false

    // Pre-warmed OS handles kept hot in RAM for 1-4ms execution
    @Volatile var cameraManager: CameraManager? = null
        private set
    @Volatile var torchCameraId: String? = null
        private set
    @Volatile var torchState: Boolean = false
    val preWarmedAppIntents = ConcurrentHashMap<String, Intent>()
    val installedAppLabels = ConcurrentHashMap<String, String>() // labelLower -> packageName

    @Volatile var pendingAdapt: PendingAdaptation? = null
        private set
    private var adaptRunnable: Runnable? = null

    fun init(context: Context) {
        val c = context.applicationContext
        appCtx = c
        if (initialized) return
        synchronized(writeLock) {
            if (initialized) return
            loadFromDisk(c)
            warmHardwareAndApps(c)
            initialized = true
        }
    }

    fun snapshot(): HotSnapshot = snapshotRef.get()

    fun addListener(cb: () -> Unit) {
        listeners.addIfAbsent(cb)
    }

    fun removeListener(cb: () -> Unit) {
        listeners.remove(cb)
    }

    private fun notifyListeners() {
        mainHandler.post { listeners.forEach { runCatching { it() } } }
    }

    fun effectiveGeminiKey(): String {
        val override = snapshot().config.geminiApiKeyOverride.trim()
        if (override.isNotEmpty()) return override
        if (HARDCODED_GEMINI_API_KEY.isNotBlank()) return HARDCODED_GEMINI_API_KEY
        return BuildConfig.GEMINI_API_KEY.trim()
    }

    fun warmHardwareAndApps(ctx: Context) {
        runCatching {
            val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            cameraManager = cm
            if (cm != null) {
                var picked: String? = null
                for (id in cm.cameraIdList) {
                    val chars = cm.getCameraCharacteristics(id)
                    val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                    val lens = chars.get(CameraCharacteristics.LENS_FACING)
                    if (hasFlash && lens == CameraCharacteristics.LENS_FACING_BACK) {
                        picked = id
                        break
                    }
                    if (hasFlash && picked == null) picked = id
                }
                torchCameraId = picked
                cm.registerTorchCallback(object : CameraManager.TorchCallback() {
                    override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                        if (cameraId == torchCameraId) torchState = enabled
                    }
                }, mainHandler)
            }
        }.onFailure { Log.w(TAG, "Torch pre-warm warning: ${it.message}") }

        refreshPreWarmedApps(ctx)
    }

    fun refreshPreWarmedApps(ctx: Context) {
        runCatching {
            val pm = ctx.packageManager
            val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = pm.queryIntentActivities(query, 0)
            val nextIntents = HashMap<String, Intent>(resolved.size * 2)
            val nextLabels = HashMap<String, String>(resolved.size * 2)
            for (ri in resolved) {
                val ai = ri.activityInfo ?: continue
                val pkg = ai.packageName ?: continue
                val label = ri.loadLabel(pm)?.toString()?.trim().orEmpty()
                // Build the launch intent straight from the resolved component: no per-app binder round-trip.
                val launch = Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                    .setClassName(pkg, ai.name)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                nextIntents.putIfAbsent(pkg.lowercase(Locale.US), launch)
                if (label.isNotEmpty()) {
                    val low = label.lowercase(Locale.US)
                    nextIntents[low] = launch
                    nextLabels[low] = pkg
                }
            }
            // Swap in without an empty window so concurrent resolvePreWarmedIntent() never misses.
            preWarmedAppIntents.keys.retainAll(nextIntents.keys)
            preWarmedAppIntents.putAll(nextIntents)
            installedAppLabels.keys.retainAll(nextLabels.keys)
            installedAppLabels.putAll(nextLabels)
            Log.i(TAG, "Pre-warmed ${installedAppLabels.size} launcher intents + torchId=$torchCameraId")
        }.onFailure { Log.w(TAG, "App intent pre-warm warning: ${it.message}") }
    }

    fun resolvePreWarmedIntent(query: String): Intent? {
        val q = query.trim().lowercase(Locale.US)
        if (q.isEmpty()) return null
        preWarmedAppIntents[q]?.let { return Intent(it) }
        val hitKey = installedAppLabels.keys.firstOrNull { it.startsWith(q) || it.contains(q) }
        if (hitKey != null) preWarmedAppIntents[hitKey]?.let { return Intent(it) }
        return null
    }

    /**
     * Lock-free <1ms in-RAM cosine similarity scan across Hot Cache + __negative_noise__ bucket.
     */
    fun match(embedding: FloatArray): MatchResult {
        val snap = snapshotRef.get()
        val cfg = snap.config

        var bestNoise = -1f
        for (nv in snap.noiseVectors) {
            val s = AudioEmbeddingHelper.cosineSimilarity(embedding, nv)
            if (s > bestNoise) bestNoise = s
        }

        var bestRec: CommandRecord? = null
        var bestScore = -1f
        for (rec in snap.commands) {
            if (!rec.enabled || rec.voiceVectors.isEmpty()) continue
            for (v in rec.voiceVectors) {
                val s = AudioEmbeddingHelper.cosineSimilarity(embedding, v)
                if (s > bestScore) {
                    bestScore = s
                    bestRec = rec
                }
            }
        }

        if (bestNoise >= 0.80f && bestNoise >= bestScore - 0.02f) {
            return MatchResult.NoiseSuppressed(bestNoise)
        }

        if (bestRec != null && bestScore >= cfg.matchThreshold) {
            val inAdapt = cfg.autoAdaptEnabled && bestScore in cfg.adaptMin..cfg.adaptMax
            return MatchResult.Hit(bestRec, bestScore, inAdapt)
        }

        return MatchResult.Unknown(bestScore, bestNoise)
    }

    fun recordHitAndMaybeAdapt(record: CommandRecord, embedding: FloatArray, score: Float, inAdaptBand: Boolean) {
        synchronized(writeLock) {
            val cur = snapshotRef.get()
            val updated = cur.commands.map {
                if (it.id == record.id) it.copy(hitCount = it.hitCount + 1L) else it
            }
            snapshotRef.set(cur.copy(commands = updated))
        }
        if (inAdaptBand) {
            scheduleSelfAdapt(record.id, record.triggerName, embedding, score)
        }
    }

    private fun scheduleSelfAdapt(commandId: String, triggerName: String, vec: FloatArray, score: Float) {
        adaptRunnable?.let { mainHandler.removeCallbacks(it) }
        val pending = PendingAdaptation(commandId, triggerName, vec.copyOf(), score)
        pendingAdapt = pending
        notifyListeners()

        val r = Runnable {
            val active = pendingAdapt
            if (active === pending) {
                pendingAdapt = null
                addVoiceSample(commandId, active.vector)
                Log.i(TAG, "Self-adapted '$triggerName' with new env vector (score=${"%.2f".format(score)})")
                notifyListeners()
            }
        }
        adaptRunnable = r
        mainHandler.postDelayed(r, ADAPT_DELAY_MS)
    }

    fun cancelPendingAdaptation(): Boolean {
        val had = pendingAdapt != null
        adaptRunnable?.let { mainHandler.removeCallbacks(it) }
        adaptRunnable = null
        pendingAdapt = null
        if (had) {
            Log.i(TAG, "User reverted/cancelled pending 3s self-adaptation")
            notifyListeners()
        }
        return had
    }

    /**
     * Appends vector to command, capping at MAX_VECTORS_PER_COMMAND (18).
     * When full, replaces the existing vector with highest cosine similarity to preserve acoustic diversity.
     */
    fun addVoiceSample(commandId: String, vector: FloatArray): Boolean {
        val normVec = AudioEmbeddingHelper.l2Normalize(vector.copyOf())
        synchronized(writeLock) {
            val cur = snapshotRef.get()
            var found = false
            val updated = cur.commands.map { rec ->
                if (rec.id != commandId) rec
                else {
                    found = true
                    val nextList = rec.voiceVectors.toMutableList()
                    if (nextList.size < MAX_VECTORS_PER_COMMAND) {
                        nextList.add(normVec)
                    } else {
                        var mostSimilarIdx = 0
                        var maxSim = -2f
                        for (i in nextList.indices) {
                            val sim = AudioEmbeddingHelper.cosineSimilarity(nextList[i], normVec)
                            if (sim > maxSim) {
                                maxSim = sim
                                mostSimilarIdx = i
                            }
                        }
                        nextList[mostSimilarIdx] = normVec
                    }
                    rec.copy(voiceVectors = nextList)
                }
            }
            if (!found) return false
            val nextSnap = cur.copy(commands = updated)
            snapshotRef.set(nextSnap)
            persistAtomic(nextSnap)
        }
        notifyListeners()
        return true
    }

    fun addNoiseSample(vector: FloatArray) {
        val normVec = AudioEmbeddingHelper.l2Normalize(vector.copyOf())
        synchronized(writeLock) {
            val cur = snapshotRef.get()
            val nextNoise = cur.noiseVectors.toMutableList()
            if (nextNoise.size < MAX_NOISE_VECTORS) {
                nextNoise.add(normVec)
            } else {
                var mostSimilarIdx = 0
                var maxSim = -2f
                for (i in nextNoise.indices) {
                    val sim = AudioEmbeddingHelper.cosineSimilarity(nextNoise[i], normVec)
                    if (sim > maxSim) {
                        maxSim = sim
                        mostSimilarIdx = i
                    }
                }
                nextNoise[mostSimilarIdx] = normVec
            }
            val nextSnap = cur.copy(noiseVectors = nextNoise)
            snapshotRef.set(nextSnap)
            persistAtomic(nextSnap)
        }
        notifyListeners()
    }

    fun clearNoiseSamples() {
        synchronized(writeLock) {
            val cur = snapshotRef.get()
            val nextSnap = cur.copy(noiseVectors = emptyList())
            snapshotRef.set(nextSnap)
            persistAtomic(nextSnap)
        }
        notifyListeners()
    }

    fun upsertCommand(
        triggerName: String,
        action: ActionSpec,
        initialVectors: List<FloatArray> = emptyList(),
        aliases: List<String> = emptyList()
    ): CommandRecord {
        val cleanTrigger = OpcodeIrEngine.normalizeTriggerPreservingSlots(triggerName)
            .ifBlank { triggerName.trim().lowercase(Locale.US) }
        val cleanAliases = aliases
            .map { OpcodeIrEngine.normalizeTriggerPreservingSlots(it) }
            .filter { it.isNotEmpty() && !it.equals(cleanTrigger, ignoreCase = true) }
            .distinct()
        val normVecs = initialVectors.map { AudioEmbeddingHelper.l2Normalize(it.copyOf()) }
        var result: CommandRecord
        synchronized(writeLock) {
            val cur = snapshotRef.get()
            val existing = cur.commands.firstOrNull {
                it.triggerName.equals(cleanTrigger, ignoreCase = true) ||
                    it.aliases.any { a -> a.equals(cleanTrigger, ignoreCase = true) }
            }
            val nextList = cur.commands.toMutableList()
            if (existing != null) {
                val mergedVecs = existing.voiceVectors.toMutableList()
                for (v in normVecs) {
                    if (mergedVecs.size < MAX_VECTORS_PER_COMMAND) mergedVecs.add(v)
                    else {
                        val idx = mergedVecs.indices.maxByOrNull { AudioEmbeddingHelper.cosineSimilarity(mergedVecs[it], v) } ?: 0
                        mergedVecs[idx] = v
                    }
                }
                val mergedAliases = (existing.aliases + cleanAliases + if (!existing.triggerName.equals(cleanTrigger, true)) listOf(cleanTrigger) else emptyList())
                    .map { OpcodeIrEngine.normalizeTriggerPreservingSlots(it) }
                    .filter { it.isNotEmpty() && !it.equals(existing.triggerName, ignoreCase = true) }
                    .distinct()
                result = existing.copy(
                    voiceVectors = mergedVecs,
                    preWarmedAction = action,
                    enabled = true,
                    aliases = mergedAliases
                )
                val pos = nextList.indexOfFirst { it.id == existing.id }
                nextList[pos] = result
            } else {
                result = CommandRecord(
                    triggerName = cleanTrigger,
                    voiceVectors = normVecs.take(MAX_VECTORS_PER_COMMAND),
                    preWarmedAction = action,
                    enabled = true,
                    aliases = cleanAliases
                )
                nextList.add(0, result)
            }
            val nextSnap = cur.copy(commands = nextList)
            snapshotRef.set(nextSnap)
            persistAtomic(nextSnap)
        }
        Log.i(TAG, "Hot-injected '${result.triggerName}' (${result.allPhrases().size} phrases, ${result.voiceVectors.size} vecs) -> ${result.preWarmedAction.compactLabel()}")
        notifyListeners()
        return result
    }

    fun addVoiceAliases(commandId: String, phrases: List<String>): CommandRecord? {
        val cleaned = phrases.map { TwoStepVoiceMatcher.normalizeSpoken(it) }.filter { it.isNotEmpty() }.distinct()
        if (cleaned.isEmpty()) return null
        var updatedRec: CommandRecord? = null
        synchronized(writeLock) {
            val cur = snapshotRef.get()
            val updated = cur.commands.map { rec ->
                if (rec.id != commandId) rec
                else {
                    val nextAliases = (rec.aliases + cleaned)
                        .map { TwoStepVoiceMatcher.normalizeSpoken(it) }
                        .filter { it.isNotEmpty() && !it.equals(rec.triggerName, ignoreCase = true) }
                        .distinct()
                    rec.copy(aliases = nextAliases).also { updatedRec = it }
                }
            }
            if (updatedRec == null) return null
            val nextSnap = cur.copy(commands = updated)
            snapshotRef.set(nextSnap)
            persistAtomic(nextSnap)
        }
        Log.i(TAG, "Bound ${cleaned.size} voice alias(es) to '${updatedRec?.triggerName}': $cleaned")
        notifyListeners()
        return updatedRec
    }

    fun removeVoiceAlias(commandId: String, alias: String): CommandRecord? {
        val target = TwoStepVoiceMatcher.normalizeSpoken(alias)
        var updatedRec: CommandRecord? = null
        synchronized(writeLock) {
            val cur = snapshotRef.get()
            val updated = cur.commands.map { rec ->
                if (rec.id != commandId) rec
                else rec.copy(aliases = rec.aliases.filterNot { it.equals(target, ignoreCase = true) }).also { updatedRec = it }
            }
            if (updatedRec == null) return null
            val nextSnap = cur.copy(commands = updated)
            snapshotRef.set(nextSnap)
            persistAtomic(nextSnap)
        }
        notifyListeners()
        return updatedRec
    }

    fun recordHitFast(commandId: String) {
        synchronized(writeLock) {
            val cur = snapshotRef.get()
            val updated = cur.commands.map {
                if (it.id == commandId) it.copy(hitCount = it.hitCount + 1L) else it
            }
            snapshotRef.set(cur.copy(commands = updated))
        }
    }

    fun clearCommandVectors(commandId: String) {
        synchronized(writeLock) {
            val cur = snapshotRef.get()
            val updated = cur.commands.map { if (it.id == commandId) it.copy(voiceVectors = emptyList()) else it }
            val nextSnap = cur.copy(commands = updated)
            snapshotRef.set(nextSnap)
            persistAtomic(nextSnap)
        }
        notifyListeners()
    }

    fun toggleCommandEnabled(commandId: String) {
        synchronized(writeLock) {
            val cur = snapshotRef.get()
            val updated = cur.commands.map { if (it.id == commandId) it.copy(enabled = !it.enabled) else it }
            val nextSnap = cur.copy(commands = updated)
            snapshotRef.set(nextSnap)
            persistAtomic(nextSnap)
        }
        notifyListeners()
    }

    fun deleteCommand(commandId: String) {
        synchronized(writeLock) {
            val cur = snapshotRef.get()
            val updated = cur.commands.filterNot { it.id == commandId }
            val nextSnap = cur.copy(commands = updated)
            snapshotRef.set(nextSnap)
            persistAtomic(nextSnap)
        }
        notifyListeners()
    }

    fun isAutoSaveEnabled(): Boolean = snapshot().config.autoSaveOnAutoSuccess

    fun toggleAutoSave(): Boolean {
        var nextVal = false
        updateConfig { cfg ->
            nextVal = !cfg.autoSaveOnAutoSuccess
            cfg.copy(autoSaveOnAutoSuccess = nextVal)
        }
        Log.i(TAG, "Auto-save on Gemini first-try -> $nextVal")
        return nextVal
    }

    fun isFastestMode(): Boolean = snapshot().config.fastestModeEnabled

    fun setFastestMode(enabled: Boolean): Boolean {
        updateConfig { cfg -> cfg.copy(fastestModeEnabled = enabled) }
        Log.i(TAG, "Voice mode switched -> ${if (enabled) "FASTEST (O1)" else "GEMINI (DEFAULT)"}")
        return enabled
    }

    fun toggleFastestMode(): Boolean = setFastestMode(!isFastestMode())

    fun updateConfig(transform: (Config) -> Config) {
        synchronized(writeLock) {
            val cur = snapshotRef.get()
            val nextSnap = cur.copy(config = transform(cur.config))
            snapshotRef.set(nextSnap)
            persistAtomic(nextSnap)
        }
        notifyListeners()
    }

    private fun loadFromDisk(ctx: Context) {
        val file = File(ctx.filesDir, STORAGE_FILE)
        if (!file.exists()) {
            val seeded = HotSnapshot(emptyList(), emptyList(), Config())
            snapshotRef.set(seeded)
            persistAtomic(seeded)
            Log.i(TAG, "Seeded ${seeded.commands.size} default pre-warmed commands")
            return
        }

        runCatching {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val cmdsArr = root.optJSONArray("commands") ?: JSONArray()
            val cmds = ArrayList<CommandRecord>(cmdsArr.length())
            for (i in 0 until cmdsArr.length()) {
                cmdsArr.optJSONObject(i)?.let { CommandRecord.fromJson(it)?.let(cmds::add) }
            }

            val noiseArr = root.optJSONArray(NEGATIVE_NOISE_KEY) ?: JSONArray()
            val noise = ArrayList<FloatArray>(noiseArr.length())
            for (i in 0 until noiseArr.length()) {
                val arr = noiseArr.optJSONArray(i) ?: continue
                val f = FloatArray(arr.length()) { idx -> arr.optDouble(idx, 0.0).toFloat() }
                if (f.isNotEmpty()) noise.add(f)
            }

            val cObj = root.optJSONObject("config") ?: JSONObject()
            val cfg = Config(
                matchThreshold = cObj.optDouble("matchThreshold", 0.85).toFloat().coerceIn(0.50f, 0.98f),
                adaptMin = cObj.optDouble("adaptMin", 0.82).toFloat().coerceIn(0.50f, 0.95f),
                adaptMax = cObj.optDouble("adaptMax", 0.92).toFloat().coerceIn(0.60f, 0.99f),
                autoAdaptEnabled = cObj.optBoolean("autoAdaptEnabled", true),
                learnerEnabled = cObj.optBoolean("learnerEnabled", true),
                geminiApiKeyOverride = cObj.optString("geminiApiKeyOverride", ""),
                autoSaveOnAutoSuccess = cObj.optBoolean("autoSaveOnAutoSuccess", false),
                fastestModeEnabled = true
            )

            val wiped = HotSnapshot(emptyList(), emptyList(), cfg)
            snapshotRef.set(wiped)
            persistAtomic(wiped)
            Log.i(TAG, "NO-SAVE: wiped ${cmds.size} saved commands, ${noise.size} noise vecs")
        }.onFailure { err ->
            Log.e(TAG, "Failed reading registry, using defaults: ${err.message}")
            snapshotRef.set(HotSnapshot(emptyList(), emptyList(), Config()))
        }
    }

    private fun persistAtomic(snap: HotSnapshot) {
        val ctx = appCtx ?: return
        runCatching {
            val root = JSONObject().apply {
                put("version", 1)
                put("commands", JSONArray().apply { snap.commands.forEach { put(it.toJson()) } })
                put(NEGATIVE_NOISE_KEY, JSONArray().apply {
                    snap.noiseVectors.forEach { vec ->
                        val vArr = JSONArray()
                        for (f in vec) vArr.put(f.toDouble())
                        put(vArr)
                    }
                })
                put("config", JSONObject().apply {
                    put("matchThreshold", snap.config.matchThreshold.toDouble())
                    put("adaptMin", snap.config.adaptMin.toDouble())
                    put("adaptMax", snap.config.adaptMax.toDouble())
                    put("autoAdaptEnabled", snap.config.autoAdaptEnabled)
                    put("learnerEnabled", snap.config.learnerEnabled)
                    put("geminiApiKeyOverride", snap.config.geminiApiKeyOverride)
                    put("autoSaveOnAutoSuccess", snap.config.autoSaveOnAutoSuccess)
                    put("fastestModeEnabled", snap.config.fastestModeEnabled)
                })
            }
            val dest = File(ctx.filesDir, STORAGE_FILE)
            val tmp = File(ctx.filesDir, "$STORAGE_FILE.tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
        }.onFailure { err ->
            Log.e(TAG, "Persist failed: ${err.message}")
        }
    }

    private fun defaultSeedCommands(): List<CommandRecord> = listOf(
        CommandRecord(triggerName = "flash on", voiceVectors = emptyList(), preWarmedAction = ActionSpec.DirectSystemAction(SystemOp.TORCH_ON)),
        CommandRecord(triggerName = "flash off", voiceVectors = emptyList(), preWarmedAction = ActionSpec.DirectSystemAction(SystemOp.TORCH_OFF)),
        CommandRecord(triggerName = "wifi on", voiceVectors = emptyList(), preWarmedAction = ActionSpec.DirectSystemAction(SystemOp.WIFI_ON)),
        CommandRecord(triggerName = "wifi off", voiceVectors = emptyList(), preWarmedAction = ActionSpec.DirectSystemAction(SystemOp.WIFI_OFF)),
        CommandRecord(triggerName = "go home", voiceVectors = emptyList(), preWarmedAction = ActionSpec.DirectSystemAction(SystemOp.GLOBAL_HOME)),
        CommandRecord(triggerName = "go back", voiceVectors = emptyList(), preWarmedAction = ActionSpec.DirectSystemAction(SystemOp.GLOBAL_BACK))
    )
}