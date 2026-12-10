package com.selfpatch.app.cerberus

import android.content.Context
import com.selfpatch.app.vani.Tier0Shell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Task 1 (CERBERUS / t1-5): Dual-mode Privilege Gateway.
 * Resolves ROOT (su) > SHIZUKU (Binder) > STANDARD (Accessibility API fallback) without crashes.
 */
object PrivilegeGateway {

    enum class Tier { ROOT, SHIZUKU, STANDARD }

    private val SU_PATHS = listOf(
        "/system/bin/su",
        "/system/xbin/su",
        "/sbin/su",
        "/su/bin/su",
        "/vendor/bin/su",
        "/data/adb/ksu/bin/su",
        "/data/adb/magisk/su",
    )

    @Volatile private var rootCached: Boolean = false
    @Volatile private var rootCheckedAt: Long = 0L

    fun isSuBinaryPresent(): Boolean = SU_PATHS.any { runCatching { File(it).exists() }.getOrDefault(false) }

    fun probeRootSync(force: Boolean = false): Boolean {
        val now = System.currentTimeMillis()
        if (!force && now - rootCheckedAt < 30_000L) return rootCached
        rootCheckedAt = now
        if (!isSuBinaryPresent()) {
            rootCached = false
            return false
        }
        val ok = runCatching {
            val p = ProcessBuilder("su", "-c", "id").redirectErrorStream(true).start()
            val finished = p.waitFor(1200L, TimeUnit.MILLISECONDS)
            if (!finished) {
                p.destroy()
                false
            } else {
                val out = p.inputStream.bufferedReader().use { it.readText() }
                p.exitValue() == 0 && out.contains("uid=0")
            }
        }.getOrDefault(false)
        rootCached = ok
        return ok
    }

    fun currentTier(): Tier = when {
        rootCached -> Tier.ROOT
        Tier0Shell.isGranted() -> Tier.SHIZUKU
        else -> Tier.STANDARD
    }

    /** Executes via Root su if available, else Shizuku Binder, else returns null for clean Standard fallback. */
    suspend fun execPrivileged(cmd: String, timeoutMs: Long = 2500L): Tier0Shell.ShellRes? = withContext(Dispatchers.IO) {
        if (rootCached || probeRootSync(false)) {
            val res = runCatching {
                val p = ProcessBuilder("su", "-c", cmd).start()
                val outBuf = StringBuilder()
                val errBuf = StringBuilder()
                val tOut = Thread { runCatching { outBuf.append(p.inputStream.bufferedReader().readText()) } }.apply { start() }
                val tErr = Thread { runCatching { errBuf.append(p.errorStream.bufferedReader().readText()) } }.apply { start() }
                val done = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
                if (!done) {
                    p.destroy()
                    return@runCatching Tier0Shell.ShellRes(false, -1, outBuf.toString().trim(), "timeout")
                }
                tOut.join(350)
                tErr.join(350)
                val code = p.exitValue()
                Tier0Shell.ShellRes(code == 0, code, outBuf.toString().trim(), errBuf.toString().trim())
            }.getOrNull()
            if (res != null && res.ok) return@withContext res
        }
        Tier0Shell.exec(cmd, timeoutMs)
    }

    fun statusJson(ctx: Context): JSONObject {
        val tier = currentTier()
        return JSONObject().apply {
            put("tier", tier.name)
            put("suBinaryPresent", isSuBinaryPresent())
            put("rootGranted", rootCached)
            put("shizukuRunning", Tier0Shell.isBinderAlive())
            put("shizukuGranted", Tier0Shell.isGranted())
            put("writeSecureSettings", Tier0Shell.hasSecureSettings(ctx))
            put("canReadDevInput", tier == Tier.ROOT)
            put("canReadFullLogcat", tier == Tier.ROOT || tier == Tier.SHIZUKU)
        }
    }
}