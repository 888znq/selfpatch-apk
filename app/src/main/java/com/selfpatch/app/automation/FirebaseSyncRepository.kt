package com.selfpatch.app.automation

import android.content.Context
import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Asynchronous Firebase RTDB persistence & cache hydration layer.
 * Uses dedicated isolated branch `selfpatch/automationV2` so local execution stays 100% offline-fast
 * while verified screen maps, learned exception rules, and multi-step transition graphs persist
 * permanently across app restarts and reinstalls.
 */
object FirebaseSyncRepository {

    private const val TAG = "HotCache"
    private const val DB_BASE_URL = "https://system-data-bf026-default-rtdb.asia-southeast1.firebasedatabase.app"
    private const val DB_BRANCH = "selfpatch/automationV2"

    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    private val ioExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AutomationFbSync").apply {
            priority = Thread.NORM_PRIORITY
            isDaemon = true
        }
    }
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .build()

    fun sanitizeKey(raw: String): String {
        val cleaned = raw.trim()
            .replace('.', '_')
            .replace('#', '_')
            .replace('$', '_')
            .replace('[', '_')
            .replace(']', '_')
            .replace('/', '_')
        return cleaned.ifBlank { "unknown" }.take(96)
    }

    fun hydrateAllAsync(ctx: Context, targetPkg: String = "") {
        val appCtx = ctx.applicationContext
        ioExec.execute {
            hydrateExceptionRules(appCtx)
            if (targetPkg.isNotBlank()) {
                hydratePackageArtifacts(appCtx, targetPkg)
            }
        }
    }

    fun persistExceptionRuleAsync(rule: ExceptionRule) {
        ioExec.execute {
            val key = sanitizeKey(rule.screenSignature)
            val url = "$DB_BASE_URL/$DB_BRANCH/exceptionRules/$key.json"
            putWithRetry(url, rule.toJson().toString(), "EX-RULE:$key")
        }
    }

    fun persistSessionArtifactsAsync(
        ctx: Context,
        packageName: String,
        snapshots: List<ScreenSnapshot>,
        transitions: List<TransitionEdge>
    ) {
        val appCtx = ctx.applicationContext
        val cleanPkg = packageName.trim()
        if (cleanPkg.isBlank()) return
        ioExec.execute {
            DynamicHotCache.saveToLocalDisk(appCtx)
            val pkgKey = sanitizeKey(cleanPkg)

            if (snapshots.isNotEmpty()) {
                val screensObj = JSONObject()
                for (snap in snapshots) {
                    screensObj.put(sanitizeKey(snap.screenSignature), snap.toPersistJson())
                }
                val screenUrl = "$DB_BASE_URL/$DB_BRANCH/screenMaps/$pkgKey.json"
                patchWithRetry(screenUrl, screensObj.toString(), "SCREENS:$pkgKey(${snapshots.size})")
            }

            if (transitions.isNotEmpty()) {
                val arr = JSONArray()
                for (t in transitions) arr.put(t.toJson())
                val transUrl = "$DB_BASE_URL/$DB_BRANCH/transitionGraphs/$pkgKey.json"
                putWithRetry(transUrl, arr.toString(), "TRANS:$pkgKey(${transitions.size})")
            }
        }
    }

    private fun hydrateExceptionRules(ctx: Context) {
        val url = "$DB_BASE_URL/$DB_BRANCH/exceptionRules.json"
        val body = getJsonString(url) ?: return
        if (body.isEmpty() || body == "null") return
        runCatching {
            val root = JSONObject(body)
            val remoteRules = ArrayList<ExceptionRule>()
            val keys = root.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val obj = root.optJSONObject(k) ?: continue
                ExceptionRule.fromJson(obj)?.let(remoteRules::add)
            }
            if (remoteRules.isNotEmpty()) {
                ExceptionRuleEngine.mergeHydratedRules(ctx, remoteRules)
                Log.i(TAG, "FB-HYDRATE exceptionRules=${remoteRules.size}")
            }
        }.onFailure {
            Log.w(TAG, "FB-HYDRATE exceptionRules parse err: ${it.message}")
        }
    }

    private fun hydratePackageArtifacts(ctx: Context, packageName: String) {
        val pkgKey = sanitizeKey(packageName.lowercase(Locale.US))
        val hydratedScreens = ArrayList<ScreenSnapshot>()
        val hydratedTransitions = ArrayList<TransitionEdge>()

        val screenBody = getJsonString("$DB_BASE_URL/$DB_BRANCH/screenMaps/$pkgKey.json")
        if (!screenBody.isNullOrBlank() && screenBody != "null") {
            runCatching {
                val root = JSONObject(screenBody)
                val keys = root.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val obj = root.optJSONObject(k) ?: continue
                    ScreenSnapshot.fromPersistJson(obj)?.let(hydratedScreens::add)
                }
            }.onFailure {
                Log.w(TAG, "FB-HYDRATE screenMaps($pkgKey) err: ${it.message}")
            }
        }

        val transBody = getJsonString("$DB_BASE_URL/$DB_BRANCH/transitionGraphs/$pkgKey.json")
        if (!transBody.isNullOrBlank() && transBody != "null") {
            runCatching {
                val arr = JSONArray(transBody)
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { TransitionEdge.fromJson(it)?.let(hydratedTransitions::add) }
                }
            }.onFailure {
                Log.w(TAG, "FB-HYDRATE transitionGraphs($pkgKey) err: ${it.message}")
            }
        }

        if (hydratedScreens.isNotEmpty() || hydratedTransitions.isNotEmpty()) {
            DynamicHotCache.mergeHydrated(hydratedScreens, hydratedTransitions)
            DynamicHotCache.saveToLocalDisk(ctx)
            Log.i(TAG, "FB-HYDRATE pkg=$pkgKey screens=${hydratedScreens.size} transitions=${hydratedTransitions.size}")
        }
    }

    private fun getJsonString(url: String): String? = runCatching {
        val req = Request.Builder().url(url).get().build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                Log.w(TAG, "FB-GET HTTP ${resp.code} $url")
                return@use null
            }
            resp.body?.string()?.trim()
        }
    }.onFailure {
        Log.w(TAG, "FB-GET err: ${it.message}")
    }.getOrNull()

    private fun putWithRetry(url: String, jsonBody: String, label: String) {
        for (attempt in 1..2) {
            val ok = runCatching {
                val req = Request.Builder()
                    .url(url)
                    .put(jsonBody.toRequestBody(JSON_MEDIA))
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        Log.i(TAG, "FB-PUT ok $label")
                        true
                    } else {
                        Log.w(TAG, "FB-PUT HTTP ${resp.code} $label (try $attempt)")
                        false
                    }
                }
            }.onFailure {
                Log.w(TAG, "FB-PUT err $label (try $attempt): ${it.message}")
            }.getOrDefault(false)
            if (ok) return
            if (attempt == 1) runCatching { Thread.sleep(300L) }
        }
    }

    private fun patchWithRetry(url: String, jsonBody: String, label: String) {
        for (attempt in 1..2) {
            val ok = runCatching {
                val req = Request.Builder()
                    .url(url)
                    .patch(jsonBody.toRequestBody(JSON_MEDIA))
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        Log.i(TAG, "FB-PATCH ok $label")
                        true
                    } else {
                        Log.w(TAG, "FB-PATCH HTTP ${resp.code} $label (try $attempt)")
                        false
                    }
                }
            }.onFailure {
                Log.w(TAG, "FB-PATCH err $label (try $attempt): ${it.message}")
            }.getOrDefault(false)
            if (ok) return
            if (attempt == 1) runCatching { Thread.sleep(300L) }
        }
    }
}
