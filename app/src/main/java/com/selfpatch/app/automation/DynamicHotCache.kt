package com.selfpatch.app.automation

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Thread-safe Dynamic Hot Cache keyed by (packageName, screenSignature).
 * Updated automatically on every debounced Accessibility transition during an active session,
 * hydrated offline-fast from local storage + async Firebase, and flushed on DISARM.
 */
object DynamicHotCache {

    private const val TAG = "HotCache"
    private const val LOCAL_CACHE_FILE = "automation_hot_cache_v2.json"
    private const val MAX_SCREENS_PER_PKG = 40
    private const val MAX_TRANSITIONS_PER_PKG = 80

    private val screenMap = ConcurrentHashMap<String, ScreenSnapshot>()
    private val latestByPackage = ConcurrentHashMap<String, ScreenSnapshot>()
    private val verifiedScreenKeys = ConcurrentHashMap.newKeySet<String>()
    private val transitionGraphs = ConcurrentHashMap<String, MutableList<TransitionEdge>>()
    private val activeSnapshotRef = AtomicReference<ScreenSnapshot?>(null)

    fun compositeKey(packageName: String, screenSignature: String): String =
        "${packageName.trim()}::${screenSignature.trim()}"

    fun putLive(snapshot: ScreenSnapshot) {
        if (snapshot.packageName.isBlank() || snapshot.screenSignature.isBlank()) return
        val key = compositeKey(snapshot.packageName, snapshot.screenSignature)
        screenMap[key] = snapshot
        latestByPackage[snapshot.packageName] = snapshot
        activeSnapshotRef.set(snapshot)
    }

    fun getActiveSnapshot(): ScreenSnapshot? = activeSnapshotRef.get()

    fun getLatestForPackage(packageName: String): ScreenSnapshot? =
        if (packageName.isBlank()) activeSnapshotRef.get() else latestByPackage[packageName]

    fun getBySignature(packageName: String, screenSignature: String): ScreenSnapshot? =
        screenMap[compositeKey(packageName, screenSignature)]

    fun markScreenVerified(snapshot: ScreenSnapshot) {
        if (snapshot.packageName.isBlank() || snapshot.screenSignature.isBlank()) return
        val key = compositeKey(snapshot.packageName, snapshot.screenSignature)
        screenMap[key] = snapshot
        verifiedScreenKeys.add(key)
    }

    fun recordTransition(edge: TransitionEdge) {
        if (edge.packageName.isBlank() || edge.fromSignature.isBlank() || edge.toSignature.isBlank()) return
        val list = transitionGraphs.computeIfAbsent(edge.packageName) { mutableListOf() }
        synchronized(list) {
            val idx = list.indexOfFirst {
                it.fromSignature == edge.fromSignature &&
                    it.targetKey == edge.targetKey &&
                    it.toSignature == edge.toSignature
            }
            if (idx >= 0) {
                val existing = list[idx]
                list[idx] = existing.copy(
                    successCount = existing.successCount + 1,
                    updatedAtMs = System.currentTimeMillis()
                )
            } else {
                list.add(edge)
                if (list.size > MAX_TRANSITIONS_PER_PKG) {
                    list.sortByDescending { it.updatedAtMs }
                    while (list.size > MAX_TRANSITIONS_PER_PKG) list.removeAt(list.lastIndex)
                }
            }
        }
    }

    fun getTransitionsFor(packageName: String, fromSignature: String): List<TransitionEdge> {
        val list = transitionGraphs[packageName] ?: return emptyList()
        return synchronized(list) {
            list.filter { it.fromSignature == fromSignature }
                .sortedByDescending { it.successCount }
                .take(8)
        }
    }

    fun getVerifiedSnapshotsForPackage(packageName: String): List<ScreenSnapshot> {
        val prefix = "${packageName.trim()}::"
        val out = ArrayList<ScreenSnapshot>()
        for (k in verifiedScreenKeys) {
            if (k.startsWith(prefix)) {
                screenMap[k]?.let(out::add)
            }
        }
        return out.sortedByDescending { it.capturedAtMs }.take(MAX_SCREENS_PER_PKG)
    }

    fun getAllTransitionsForPackage(packageName: String): List<TransitionEdge> {
        val list = transitionGraphs[packageName] ?: return emptyList()
        return synchronized(list) { list.toList() }
    }

    fun mergeHydrated(
        snapshots: List<ScreenSnapshot>,
        transitions: List<TransitionEdge>
    ) {
        for (snap in snapshots) {
            val key = compositeKey(snap.packageName, snap.screenSignature)
            val existing = screenMap[key]
            if (existing == null || snap.capturedAtMs > existing.capturedAtMs) {
                screenMap[key] = snap
                verifiedScreenKeys.add(key)
            }
        }
        for (edge in transitions) {
            val list = transitionGraphs.computeIfAbsent(edge.packageName) { mutableListOf() }
            synchronized(list) {
                val idx = list.indexOfFirst {
                    it.fromSignature == edge.fromSignature &&
                        it.targetKey == edge.targetKey &&
                        it.toSignature == edge.toSignature
                }
                if (idx < 0) {
                    list.add(edge)
                } else if (edge.updatedAtMs > list[idx].updatedAtMs) {
                    list[idx] = edge
                }
                Unit
            }
        }
    }

    fun hydrateFromLocalDisk(ctx: Context) {
        runCatching {
            val file = File(ctx.applicationContext.filesDir, LOCAL_CACHE_FILE)
            if (!file.exists()) return
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val screensArr = root.optJSONArray("screens") ?: JSONArray()
            val loadedScreens = ArrayList<ScreenSnapshot>(screensArr.length())
            for (i in 0 until screensArr.length()) {
                screensArr.optJSONObject(i)?.let { ScreenSnapshot.fromPersistJson(it)?.let(loadedScreens::add) }
            }
            val transArr = root.optJSONArray("transitions") ?: JSONArray()
            val loadedTrans = ArrayList<TransitionEdge>(transArr.length())
            for (i in 0 until transArr.length()) {
                transArr.optJSONObject(i)?.let { TransitionEdge.fromJson(it)?.let(loadedTrans::add) }
            }
            mergeHydrated(loadedScreens, loadedTrans)
            Log.i(TAG, "HOT-LOCAL hydrated screens=${loadedScreens.size} transitions=${loadedTrans.size}")
        }.onFailure {
            Log.w(TAG, "HOT-LOCAL read failed: ${it.message}")
        }
    }

    fun saveToLocalDisk(ctx: Context) {
        runCatching {
            val root = JSONObject()
            val screensArr = JSONArray()
            for (key in verifiedScreenKeys) {
                screenMap[key]?.let { screensArr.put(it.toPersistJson()) }
            }
            val transArr = JSONArray()
            for (list in transitionGraphs.values) {
                synchronized(list) {
                    for (edge in list) transArr.put(edge.toJson())
                }
            }
            root.put("screens", screensArr)
            root.put("transitions", transArr)
            root.put("updatedAtMs", System.currentTimeMillis())

            val dir = ctx.applicationContext.filesDir
            val tmp = File(dir, "$LOCAL_CACHE_FILE.tmp")
            val dst = File(dir, LOCAL_CACHE_FILE)
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(dst)) {
                dst.writeText(root.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        }.onFailure {
            Log.w(TAG, "HOT-LOCAL write failed: ${it.message}")
        }
    }

    fun releaseTransient() {
        activeSnapshotRef.set(null)
        latestByPackage.clear()
        val iter = screenMap.keys.iterator()
        while (iter.hasNext()) {
            val k = iter.next()
            if (k !in verifiedScreenKeys) iter.remove()
        }
    }
}
