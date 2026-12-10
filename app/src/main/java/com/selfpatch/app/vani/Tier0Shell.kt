package com.selfpatch.app.vani

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.util.concurrent.TimeUnit

/**
 * Tier 0 non-root silent execution layer:
 * 1) Direct WRITE_SECURE_SETTINGS writes (~10-25 ms, survives reboot)
 * 2) Non-root Shizuku ADB shell commands (~20-80 ms, zero UI flash)
 * Returns null when unavailable so SystemControl seamlessly falls back to Accessibility/Quick Settings.
 */
object Tier0Shell {
    data class ShellRes(val ok: Boolean, val code: Int, val out: String, val err: String)

    private val newProcessMethod by lazy {
        runCatching {
            Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java,
            ).apply { isAccessible = true }
        }.getOrNull()
    }

    private var permListener: Shizuku.OnRequestPermissionResultListener? = null

    fun isBinderAlive(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    fun isGranted(): Boolean = runCatching {
        Shizuku.pingBinder() && !Shizuku.isPreV11() &&
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    fun hasSecureSettings(ctx: Context): Boolean =
        ctx.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    fun requestPermission(requestCode: Int = 104): Boolean = runCatching {
        if (!Shizuku.pingBinder() || Shizuku.isPreV11()) return false
        if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) return true
        Shizuku.requestPermission(requestCode)
        true
    }.getOrDefault(false)

    fun registerPermissionListener(onResult: (granted: Boolean) -> Unit) {
        unregisterPermissionListener()
        val l = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
            onResult(grantResult == PackageManager.PERMISSION_GRANTED)
        }
        permListener = l
        runCatching { Shizuku.addRequestPermissionResultListener(l) }
    }

    fun unregisterPermissionListener() {
        val l = permListener ?: return
        permListener = null
        runCatching { Shizuku.removeRequestPermissionResultListener(l) }
    }

    fun statusJson(ctx: Context): String = JSONObject().apply {
        put("shizukuRunning", isBinderAlive())
        put("shizukuGranted", isGranted())
        put("writeSecureSettings", hasSecureSettings(ctx))
        put("writeSettings", Settings.System.canWrite(ctx))
    }.toString()

    suspend fun exec(cmd: String, timeoutMs: Long = 2500L): ShellRes? = withContext(Dispatchers.IO) {
        if (!isGranted()) return@withContext null
        val m = newProcessMethod ?: return@withContext null
        runCatching {
            val proc = m.invoke(null, arrayOf("sh", "-c", cmd), null, null) as? Process
                ?: return@runCatching null
            val outBuf = StringBuilder()
            val errBuf = StringBuilder()
            val tOut = Thread { runCatching { outBuf.append(proc.inputStream.bufferedReader().readText()) } }.apply { start() }
            val tErr = Thread { runCatching { errBuf.append(proc.errorStream.bufferedReader().readText()) } }.apply { start() }
            val done = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!done) {
                proc.destroy()
                return@runCatching ShellRes(false, -1, outBuf.toString().trim(), "timeout")
            }
            tOut.join(400)
            tErr.join(400)
            val code = proc.exitValue()
            ShellRes(code == 0, code, outBuf.toString().trim(), errBuf.toString().trim())
        }.getOrNull()
    }

    /** Uses Shizuku once to permanently grant WRITE_SECURE_SETTINGS to EXT OS (survives reboots). */
    suspend fun selfGrantSecureSettings(ctx: Context): Boolean {
        if (hasSecureSettings(ctx)) return true
        val r = exec("pm grant ${ctx.packageName} android.permission.WRITE_SECURE_SETTINGS") ?: return false
        return r.ok && hasSecureSettings(ctx)
    }

    private suspend fun readGlobalInt(key: String, def: Int): Int {
        val r = exec("settings get global $key")
        return r?.out?.trim()?.toIntOrNull() ?: def
    }

    private suspend fun readSecureInt(key: String, def: Int): Int {
        val r = exec("settings get secure $key")
        return r?.out?.trim()?.toIntOrNull() ?: def
    }

    suspend fun wifi(want: Boolean?): String? {
        if (!isGranted()) return null
        val target = want ?: (readGlobalInt("wifi_on", 0) == 0)
        val r = exec("svc wifi ${if (target) "enable" else "disable"}") ?: return null
        return if (r.ok) "Wi-Fi ${if (target) "on" else "off"} (Tier 0)" else null
    }

    suspend fun mobileData(want: Boolean?): String? {
        if (!isGranted()) return null
        val target = want ?: (readGlobalInt("mobile_data", 0) == 0)
        val r = exec("svc data ${if (target) "enable" else "disable"}") ?: return null
        return if (r.ok) "Mobile data ${if (target) "on" else "off"} (Tier 0)" else null
    }

    suspend fun bluetooth(want: Boolean?): String? {
        if (!isGranted()) return null
        val target = want ?: (readGlobalInt("bluetooth_on", 0) == 0)
        val arg = if (target) "enable" else "disable"
        val r = exec("svc bluetooth $arg || cmd bluetooth_manager $arg") ?: return null
        return if (r.ok) "Bluetooth ${if (target) "on" else "off"} (Tier 0)" else null
    }

    suspend fun airplane(want: Boolean?): String? {
        if (!isGranted()) return null
        val target = want ?: (readGlobalInt("airplane_mode_on", 0) == 0)
        val r = exec("cmd connectivity airplane-mode ${if (target) "enable" else "disable"}") ?: return null
        return if (r.ok) "Airplane mode ${if (target) "on" else "off"} (Tier 0)" else null
    }

    suspend fun nfc(want: Boolean?): String? {
        if (!isGranted()) return null
        val target = want ?: return null
        val r = exec("svc nfc ${if (target) "enable" else "disable"}") ?: return null
        return if (r.ok) "NFC ${if (target) "on" else "off"} (Tier 0)" else null
    }

    suspend fun batterySaver(ctx: Context, want: Boolean?): String? {
        if (hasSecureSettings(ctx)) {
            val cur = Settings.Global.getInt(ctx.contentResolver, "low_power", 0) == 1
            val target = want ?: !cur
            val ok = runCatching {
                Settings.Global.putInt(ctx.contentResolver, "low_power", if (target) 1 else 0)
            }.getOrDefault(false)
            if (ok) return "Battery saver ${if (target) "on" else "off"} (Tier 0)"
        }
        if (!isGranted()) return null
        val target = want ?: (readGlobalInt("low_power", 0) == 0)
        val r = exec("settings put global low_power ${if (target) 1 else 0}") ?: return null
        return if (r.ok) "Battery saver ${if (target) "on" else "off"} (Tier 0)" else null
    }

    suspend fun location(ctx: Context, want: Boolean?): String? {
        if (hasSecureSettings(ctx)) {
            val cur = Settings.Secure.getInt(ctx.contentResolver, "location_mode", 0) != 0
            val target = want ?: !cur
            val ok = runCatching {
                Settings.Secure.putInt(ctx.contentResolver, "location_mode", if (target) 3 else 0)
            }.getOrDefault(false)
            if (ok) return "Location ${if (target) "on" else "off"} (Tier 0)"
        }
        if (!isGranted()) return null
        val target = want ?: (readSecureInt("location_mode", 0) == 0)
        val r = exec("settings put secure location_mode ${if (target) 3 else 0}") ?: return null
        return if (r.ok) "Location ${if (target) "on" else "off"} (Tier 0)" else null
    }

    suspend fun darkMode(ctx: Context, want: Boolean?): String? {
        if (hasSecureSettings(ctx)) {
            val cur = Settings.Secure.getInt(ctx.contentResolver, "ui_night_mode", 1) == 2
            val target = want ?: !cur
            val ok = runCatching {
                Settings.Secure.putInt(ctx.contentResolver, "ui_night_mode", if (target) 2 else 1)
            }.getOrDefault(false)
            if (ok) return "Dark mode ${if (target) "on" else "off"} (Tier 0)"
        }
        if (!isGranted()) return null
        val target = want ?: (readSecureInt("ui_night_mode", 1) != 2)
        val r = exec("cmd uimode night ${if (target) "yes" else "no"}") ?: return null
        return if (r.ok) "Dark mode ${if (target) "on" else "off"} (Tier 0)" else null
    }

    suspend fun hotspot(want: Boolean?): String? {
        if (!isGranted()) return null
        if (want == false) {
            val r = exec("cmd wifi stop-softap")
            if (r?.ok == true) return "Hotspot off (Tier 0)"
        }
        return null
    }

    suspend fun closeApp(pkg: String): String? {
        val clean = pkg.trim()
        if (clean.isEmpty() || !clean.matches(Regex("[A-Za-z0-9._]+"))) return null
        if (!isGranted()) return null
        val r = exec("am force-stop $clean") ?: return null
        return if (r.ok) "Closed $clean (Tier 0)" else null
    }
}