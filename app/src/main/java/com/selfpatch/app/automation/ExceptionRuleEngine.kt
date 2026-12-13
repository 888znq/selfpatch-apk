package com.selfpatch.app.automation

import android.content.Context
import android.util.Log
import com.selfpatch.app.fastvoice.GeminiLearnerService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Self-Learning Exception Handling Engine ("Ask Once, Remember Forever").
 * Checks O(1) Local Rule Cache keyed by deterministic screenSignature.
 * Cache Hit executes silently; Cache Miss pauses task, asks user once, persists locally + queues Firebase sync.
 */
object ExceptionRuleEngine {

    private const val TAG = "HotCache"
    private const val LOCAL_RULES_FILE = "automation_exception_rules_v1.json"
    private const val PREFS_NAME = "selfpatch_exception_rules_meta"

    private val localRules = ConcurrentHashMap<String, ExceptionRule>()
    private val loaded = AtomicBoolean(false)
    private val pendingResponseRef = AtomicReference<CompletableDeferred<String?>?>(null)
    private val pendingPromptRef = AtomicReference<PendingExceptionPrompt?>(null)

    @Volatile var onExceptionPromptListener: ((PendingExceptionPrompt) -> Unit)? = null

    fun hydrateLocal(ctx: Context) {
        if (!loaded.compareAndSet(false, true)) return
        runCatching {
            val file = File(ctx.applicationContext.filesDir, LOCAL_RULES_FILE)
            if (!file.exists()) return
            val root = JSONObject(file.readText(Charsets.UTF_8))
            var count = 0
            val keys = root.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val obj = root.optJSONObject(k) ?: continue
                val rule = ExceptionRule.fromJson(obj) ?: continue
                localRules[rule.screenSignature] = rule
                count++
            }
            Log.i(TAG, "EX-LOCAL hydrated rules=$count")
        }.onFailure {
            Log.w(TAG, "EX-LOCAL read failed: ${it.message}")
        }
    }

    fun lookupRule(screenSignature: String): ExceptionRule? {
        if (screenSignature.isBlank()) return null
        val rule = localRules[screenSignature] ?: return null
        val updated = rule.copy(hitCount = rule.hitCount + 1)
        localRules[screenSignature] = updated
        Log.i(TAG, "EX-CACHE HIT sig=$screenSignature -> ${updated.resolutionAction.summary()} (hits=${updated.hitCount})")
        return updated
    }

    fun ruleCount(): Int = localRules.size

    fun currentPendingPrompt(): PendingExceptionPrompt? = pendingPromptRef.get()

    fun isAwaitingResponse(): Boolean = pendingResponseRef.get()?.isActive == true

    fun submitUserResponse(responseText: String): Boolean {
        val deferred = pendingResponseRef.getAndSet(null) ?: return false
        pendingPromptRef.set(null)
        val clean = responseText.trim()
        if (deferred.isActive) {
            deferred.complete(clean.ifBlank { null })
            return true
        }
        return false
    }

    fun cancelPendingPrompt() {
        val deferred = pendingResponseRef.getAndSet(null)
        pendingPromptRef.set(null)
        if (deferred != null && deferred.isActive) {
            deferred.complete(null)
        }
    }

    fun buildConcisePrompt(snapshot: ScreenSnapshot, reason: String): PendingExceptionPrompt {
        val options = snapshot.nodes
            .filter { it.clickable && it.enabled }
            .map { it.primaryLabel().trim() }
            .filter { it.length in 1..28 }
            .distinct()
            .take(4)

        val appName = snapshot.packageName.substringAfterLast('.').ifBlank { "this app" }
        val optStr = if (options.isNotEmpty()) options.joinToString(", ") else "Back or Skip"
        val prompt = "Unexpected screen in $appName ($reason). Options: $optStr. What should I do?"
        return PendingExceptionPrompt(
            screenSignature = snapshot.screenSignature,
            packageName = snapshot.packageName,
            windowClass = snapshot.windowClass,
            promptText = prompt,
            visibleOptions = options,
            snapshot = snapshot
        )
    }

    suspend fun askUserOnceAndLearn(
        ctx: Context,
        snapshot: ScreenSnapshot,
        reason: String,
        timeoutMs: Long = 30_000L,
        customPromptCallback: ((PendingExceptionPrompt) -> Unit)? = null
    ): ExceptionRule? {
        val prompt = buildConcisePrompt(snapshot, reason)
        val deferred = CompletableDeferred<String?>()
        pendingResponseRef.getAndSet(deferred)?.complete(null)
        pendingPromptRef.set(prompt)

        Log.i(TAG, "EX-CACHE MISS sig=${snapshot.screenSignature} -> asking user once: ${prompt.promptText}")
        customPromptCallback?.invoke(prompt)
        onExceptionPromptListener?.invoke(prompt)
        GeminiLearnerService.speakDisambiguation(prompt.promptText)

        val reply = withTimeoutOrNull(timeoutMs.coerceIn(5_000L, 60_000L)) {
            deferred.await()
        }
        pendingResponseRef.compareAndSet(deferred, null)
        pendingPromptRef.set(null)

        if (reply.isNullOrBlank()) {
            Log.w(TAG, "EX-LEARN timed out or cancelled for sig=${snapshot.screenSignature}")
            return null
        }

        val action = mapUserReplyToAction(reply, snapshot) ?: return null
        val rule = ExceptionRule(
            screenSignature = snapshot.screenSignature,
            packageName = snapshot.packageName,
            windowClass = snapshot.windowClass,
            resolutionAction = action,
            targetSelector = action.targetKey.ifBlank { action.type.name },
            contextMetadata = "reason=$reason|userReply=${reply.take(60)}",
            hitCount = 1,
            updatedAtMs = System.currentTimeMillis()
        )
        saveAndSyncRule(ctx, rule)
        return rule
    }

    fun saveAndSyncRule(ctx: Context, rule: ExceptionRule) {
        localRules[rule.screenSignature] = rule
        saveLocalFile(ctx.applicationContext)
        FirebaseSyncRepository.persistExceptionRuleAsync(rule)
        Log.i(TAG, "EX-LEARNED sig=${rule.screenSignature} -> ${rule.resolutionAction.summary()} (cached + queued Firebase)")
    }

    fun mergeHydratedRules(ctx: Context, remoteRules: List<ExceptionRule>) {
        var changed = false
        for (remote in remoteRules) {
            val local = localRules[remote.screenSignature]
            if (local == null || remote.updatedAtMs > local.updatedAtMs) {
                localRules[remote.screenSignature] = remote
                changed = true
            }
        }
        if (changed) saveLocalFile(ctx.applicationContext)
    }

    fun mapUserReplyToAction(rawReply: String, snapshot: ScreenSnapshot): AtomicAction? {
        val low = rawReply.trim().lowercase(Locale.US)
        if (low.isEmpty() || low == "cancel" || low == "abort" || low == "stop") return null

        if (low == "back" || low == "go back" || low == "press back" || low == "piche" || low == "peeche") {
            return AtomicAction(
                type = AtomicActionType.BACK,
                expectedChange = "dialog_dismissed",
                reason = "user_learned_back"
            )
        }
        if (low.startsWith("scroll ")) {
            val dir = when {
                low.contains("up") -> "up"
                low.contains("left") -> "left"
                low.contains("right") -> "right"
                else -> "down"
            }
            return AtomicAction(
                type = AtomicActionType.SCROLL,
                direction = dir,
                expectedChange = "content_change",
                reason = "user_learned_scroll"
            )
        }
        if (low.startsWith("type ") || low.startsWith("input ") || low.startsWith("enter ")) {
            val payload = rawReply.trim().substringAfter(' ').trim()
            if (payload.isNotEmpty()) {
                val editable = snapshot.nodes.firstOrNull { it.editable && it.enabled }
                return AtomicAction(
                    type = AtomicActionType.INPUT_TEXT,
                    targetKey = editable?.nodeKey.orEmpty(),
                    nodeIndex = editable?.index ?: -1,
                    text = payload,
                    submit = true,
                    expectedChange = "text_populated",
                    reason = "user_learned_input"
                )
            }
        }

        val query = low
            .removePrefix("click on ")
            .removePrefix("tap on ")
            .removePrefix("click ")
            .removePrefix("tap ")
            .removePrefix("press ")
            .removePrefix("select ")
            .trim()

        val idxRef = query.removePrefix("#").toIntOrNull()
        if (idxRef != null) {
            val byIdx = snapshot.nodes.firstOrNull { it.index == idxRef }
            if (byIdx != null) {
                return AtomicAction(
                    type = AtomicActionType.CLICK,
                    targetKey = byIdx.nodeKey,
                    nodeIndex = byIdx.index,
                    expectedChange = "dialog_dismissed",
                    reason = "user_learned_click:${byIdx.primaryLabel().take(24)}"
                )
            }
        }

        var bestNode: IndexedNode? = null
        var bestScore = 0
        for (n in snapshot.nodes) {
            val t = n.text.lowercase(Locale.US)
            val d = n.contentDescription.lowercase(Locale.US)
            val id = n.shortViewId.lowercase(Locale.US)
            var sc = 0
            when {
                t == query || d == query -> sc = 100
                t.contains(query) || d.contains(query) -> sc = 75
                query.contains(t) && t.length >= 2 -> sc = 65
                query.contains(d) && d.length >= 2 -> sc = 65
                id.isNotEmpty() && (id == query || id.contains(query)) -> sc = 55
            }
            if (sc > 0) {
                if (n.clickable) sc += 20
                if (n.enabled) sc += 10
                if (sc > bestScore) {
                    bestScore = sc
                    bestNode = n
                }
            }
        }

        if (bestNode != null) {
            return AtomicAction(
                type = AtomicActionType.CLICK,
                targetKey = bestNode.nodeKey,
                nodeIndex = bestNode.index,
                expectedChange = "dialog_dismissed",
                reason = "user_learned_click:${bestNode.primaryLabel().take(24)}"
            )
        }

        if (query.contains("dismiss") || query.contains("close") || query.contains("skip") || query.contains("ignore")) {
            val dismissNode = snapshot.nodes.firstOrNull { n ->
                n.clickable && listOf("close", "dismiss", "skip", "not now", "cancel", "no thanks")
                    .any { k -> n.primaryLabel().contains(k, ignoreCase = true) }
            }
            if (dismissNode != null) {
                return AtomicAction(
                    type = AtomicActionType.CLICK,
                    targetKey = dismissNode.nodeKey,
                    nodeIndex = dismissNode.index,
                    expectedChange = "dialog_dismissed",
                    reason = "user_learned_dismiss"
                )
            }
            return AtomicAction(
                type = AtomicActionType.BACK,
                expectedChange = "dialog_dismissed",
                reason = "user_learned_dismiss_back"
            )
        }

        return null
    }

    private fun saveLocalFile(ctx: Context) {
        runCatching {
            val root = JSONObject()
            for ((sig, rule) in localRules) {
                root.put(sig, rule.toJson())
            }
            val tmp = File(ctx.filesDir, "$LOCAL_RULES_FILE.tmp")
            val dst = File(ctx.filesDir, LOCAL_RULES_FILE)
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(dst)) {
                dst.writeText(root.toString(), Charsets.UTF_8)
                tmp.delete()
            }
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putInt("rule_count", localRules.size)
                .putLong("updated_at_ms", System.currentTimeMillis())
                .apply()
        }.onFailure {
            Log.w(TAG, "EX-LOCAL write failed: ${it.message}")
        }
    }
}
