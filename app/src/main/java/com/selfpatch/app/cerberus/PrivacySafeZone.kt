package com.selfpatch.app.cerberus

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicLong

/**
 * Task 1 (CERBERUS / t1-9): Privacy Redaction & Safe-Zone Blacklist Filter.
 * Blocks Eaglehawk / Accessibility / ScreenReader capture on banking, UPI, and password apps.
 */
object PrivacySafeZone {
    private const val PREFS = "cerberus_safezone"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_CUSTOM = "custom_pkgs"

    private val DEFAULT_BLOCKED_PACKAGES = setOf(
        // Indian UPI & Banking
        "com.google.android.apps.nbu.paisa.user", // Google Pay
        "com.phonepe.app",                        // PhonePe
        "net.one97.paytm",                        // Paytm
        "in.org.npci.upiapp",                     // BHIM
        "com.sbi.lotusintouch",                   // YONO SBI
        "com.sbi.SBIFreedomPlus",                 // YONO Lite
        "com.snapwork.hdfc",                      // HDFC Bank
        "com.csam.icici.bank.imobile",            // iMobile Pay
        "com.axis.mobile",                        // Axis Mobile
        "com.msf.kbank.mobile",                   // Kotak
        "com.dreamplug.androidapp",               // CRED
        // Password Managers & 2FA
        "com.x8bit.bitwarden",
        "com.agilebits.onepassword",
        "keepass2android.keepass2android",
        "com.google.android.apps.authenticator2",
        "com.authy.authy",
        "com.azure.authenticator",
        "com.lastpass.lpandroid",
        "proton.android.pass",
        // System Credential / Keyguard
        "com.android.settings.password",
        "com.google.android.gms.auth",
    )

    private val DEFAULT_BLOCKED_PATTERNS = listOf(
        "netbanking", "mobilebanking", "authenticator",
        "keepass", "bitwarden", "1password", "lastpass", "dashlane", "protonpass",
    )

    private val OTP_REGEX = Regex("(?i)\\b(otp|pin|cvv|mpin|passcode|verification\\s*code|secret)\\b([^\\n]{0,16}?)(\\d{4,8})")
    private val CARD_REGEX = Regex("\\b(?:\\d[ -]?){12,16}\\b")

    @Volatile var enabled: Boolean = true
        private set
    @Volatile var manualShieldPaused: Boolean = false
        private set

    private val customBlocked = CopyOnWriteArraySet<String>()
    private val runtimeSecurePackages = CopyOnWriteArraySet<String>()
    private val blockedHits = AtomicLong(0L)

    fun init(ctx: Context) {
        val p = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        enabled = p.getBoolean(KEY_ENABLED, true)
        customBlocked.clear()
        p.getStringSet(KEY_CUSTOM, emptySet())?.forEach { pkg ->
            val c = pkg.trim().lowercase(Locale.US)
            if (c.isNotEmpty()) customBlocked.add(c)
        }
    }

    fun setEnabled(ctx: Context, on: Boolean) {
        enabled = on
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, on).apply()
    }

    fun toggleManualShield(): Boolean {
        manualShieldPaused = !manualShieldPaused
        return manualShieldPaused
    }

    fun addCustomPackage(ctx: Context, pkg: String) {
        val clean = pkg.trim().lowercase(Locale.US)
        if (clean.isEmpty() || clean == ctx.packageName) return
        customBlocked.add(clean)
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putStringSet(KEY_CUSTOM, customBlocked.toSet()).apply()
    }

    fun removeCustomPackage(ctx: Context, pkg: String) {
        val clean = pkg.trim().lowercase(Locale.US)
        customBlocked.remove(clean)
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putStringSet(KEY_CUSTOM, customBlocked.toSet()).apply()
    }

    /** Called when FLAG_SECURE blocks screenshot capture on an app window. */
    fun markRuntimeSecurePackage(pkg: String?) {
        val clean = pkg?.trim()?.lowercase(Locale.US).orEmpty()
        if (clean.isNotEmpty() && clean != "com.selfpatch.app") {
            runtimeSecurePackages.add(clean)
        }
    }

    fun isBlockedPackage(pkg: String?): Boolean {
        if (manualShieldPaused) {
            blockedHits.incrementAndGet()
            return true
        }
        if (!enabled) return false
        val clean = pkg?.trim()?.lowercase(Locale.US).orEmpty()
        if (clean.isEmpty() || clean == "com.selfpatch.app") return false
        val hit = clean in DEFAULT_BLOCKED_PACKAGES ||
            clean in customBlocked ||
            clean in runtimeSecurePackages ||
            DEFAULT_BLOCKED_PATTERNS.any { clean.contains(it) }
        if (hit) blockedHits.incrementAndGet()
        return hit
    }

    fun redactSensitiveText(input: String): String {
        if (!enabled || input.isEmpty()) return input
        var out = OTP_REGEX.replace(input) { m -> "${m.groupValues[1]}${m.groupValues[2]}[REDACTED]" }
        out = CARD_REGEX.replace(out, "[CARD/ID REDACTED]")
        return out
    }

    fun statusJson(): JSONObject = JSONObject().apply {
        put("enabled", enabled)
        put("manualShieldPaused", manualShieldPaused)
        put("defaultCount", DEFAULT_BLOCKED_PACKAGES.size)
        put("customCount", customBlocked.size)
        put("runtimeSecureCount", runtimeSecurePackages.size)
        put("blockedHits", blockedHits.get())
        put("customPackages", JSONArray(customBlocked.toList().sorted()))
    }
}