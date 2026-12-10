package com.selfpatch.app.cerberus

import android.accessibilityservice.AccessibilityService
import android.content.Context
import com.selfpatch.app.condylostylus.CondylostylusOpCodes
import com.selfpatch.app.eaglehawk.EaglehawkCore
import com.selfpatch.app.odonata.OdonataScanScheduler
import com.selfpatch.app.vani.SkillStore
import com.selfpatch.app.vani.Tier0Shell
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

// Task 1+3 Bridge (CERBERUS Routine Store):
// Stores preloaded and user-saved work routines inside the encrypted CerberusVault.
// Hephaestus resolves spoken phrases here first and compiles verified CND1 opcode bursts.
object CerberusRoutineStore {

    private const val VAULT_ROUTINES_KEY = "cerberus_routines_v1"

    data class RoutineMatch(
        val name: String,
        val reply: String,
        val frames: List<CondylostylusOpCodes.Frame>,
    )

    private fun flags(boolTrue: Boolean): Byte {
        var f = CondylostylusOpCodes.FLAG_TIER0.toInt()
        if (boolTrue) f = f or CondylostylusOpCodes.FLAG_BOOL_TRUE.toInt()
        return f.toByte()
    }

    fun ensureSeeded(ctx: Context) {
        val vault = CerberusVault.get(ctx)
        val raw = vault.getSecret(VAULT_ROUTINES_KEY)
        if (raw.trim().startsWith("[")) return

        val defaults = JSONArray().apply {
            put(JSONObject().apply {
                put("name", "lockdown")
                put("triggers", JSONArray(listOf("lockdown", "lock down", "stealth mode", "night protocol")))
                put("actions", JSONArray(listOf("wifi_off", "bt_off", "flash_off", "dark_on")))
                put("reply", "Lockdown executed. Wi-Fi, Bluetooth, and flash off. Dark mode enabled.")
            })
            put(JSONObject().apply {
                put("name", "work_mode")
                put("triggers", JSONArray(listOf("work mode", "trading mode", "online mode", "start work")))
                put("actions", JSONArray(listOf("wifi_on", "dark_on", "flash_off")))
                put("reply", "Work mode active. Wi-Fi and dark mode enabled.")
            })
            put(JSONObject().apply {
                put("name", "quiet_screen")
                put("triggers", JSONArray(listOf("quiet screen", "go home", "clear desk")))
                put("actions", JSONArray(listOf("home", "dark_on")))
                put("reply", "Returned home in dark mode.")
            })
        }
        vault.putSecret(VAULT_ROUTINES_KEY, defaults.toString())
    }

    fun loadCustomArray(ctx: Context): JSONArray {
        ensureSeeded(ctx)
        val raw = CerberusVault.get(ctx).getSecret(VAULT_ROUTINES_KEY)
        return runCatching { JSONArray(raw) }.getOrDefault(JSONArray())
    }

    fun saveCustomRoutine(
        ctx: Context,
        name: String,
        triggersCsv: String,
        actionsCsv: String,
        reply: String,
    ): Boolean {
        val cleanName = name.trim().lowercase(Locale.US).replace(Regex("""\s+"""), "_")
        if (cleanName.isEmpty()) return false
        val triggers = triggersCsv.split(",").map { it.trim().lowercase(Locale.US) }.filter { it.isNotEmpty() }
        val actions = actionsCsv.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        if (triggers.isEmpty() || actions.isEmpty()) return false

        val existing = loadCustomArray(ctx)
        val next = JSONArray()
        for (i in 0 until existing.length()) {
            val item = existing.optJSONObject(i) ?: continue
            if (!item.optString("name").equals(cleanName, ignoreCase = true)) {
                next.put(item)
            }
        }
        next.put(JSONObject().apply {
            put("name", cleanName)
            put("triggers", JSONArray(triggers))
            put("actions", JSONArray(actions))
            put("reply", reply.trim().ifEmpty { "Executed Cerberus routine $cleanName." })
        })
        CerberusVault.get(ctx).putSecret(VAULT_ROUTINES_KEY, next.toString())
        return true
    }

    fun count(ctx: Context): Int = 4 + loadCustomArray(ctx).length()

    fun listJson(ctx: Context): String {
        val arr = JSONArray()
        arr.put(JSONObject().put("name", "cerberus_status").put("builtin", true))
        arr.put(JSONObject().put("name", "privacy_shield").put("builtin", true))
        arr.put(JSONObject().put("name", "odonata_scan").put("builtin", true))
        arr.put(JSONObject().put("name", "list_routines").put("builtin", true))
        val custom = loadCustomArray(ctx)
        for (i in 0 until custom.length()) {
            custom.optJSONObject(i)?.let { arr.put(it) }
        }
        return arr.toString()
    }

    fun matchAndBuild(ctx: Context, utterance: String): RoutineMatch? {
        val q = utterance.trim().lowercase(Locale.US)
        if (q.isEmpty()) return null

        // Built-in Cerberus live diagnostic & vault routines
        if (q.contains("cerberus status") || q.contains("security status") ||
            q.contains("system status") || q.contains("system check") || q == "status"
        ) {
            val score = CerberusGates.score(ctx)
            val shizuku = if (Tier0Shell.isGranted()) "ready" else "not active"
            val sec = if (Tier0Shell.hasSecureSettings(ctx)) "granted" else "missing"
            val events = EaglehawkCore.ring.totalPublished()
            val msg = "Cerberus online. ${score.first} of ${score.second} gates green. " +
                "Shizuku is $shizuku, secure settings $sec, and Eaglehawk logged $events events."
            return RoutineMatch("cerberus_status", msg, emptyList())
        }

        if (q.contains("privacy shield") || q.contains("safe zone") || q.contains("toggle shield")) {
            val active = PrivacySafeZone.toggleManualShield()
            val msg = if (active) "Privacy safe zone shield enabled." else "Privacy safe zone shield disabled."
            return RoutineMatch("privacy_shield", msg, emptyList())
        }

        if (q.contains("security scan") || q.contains("odonata scan") || q.contains("scan device") || q == "scan") {
            val scanRaw = runCatching {
                OdonataScanScheduler.runScanSync(ctx, "quick", syncRemote = false)
            }.getOrDefault("{}")
            val obj = runCatching { JSONObject(scanRaw) }.getOrDefault(JSONObject())
            val indexed = obj.optLong("totalIndexedCount", obj.optLong("indexedFiles", 0L))
            val findings = obj.optInt("findingCount", 0)
            val msg = if (findings == 0) {
                "Odonata quick scan finished cleanly. $indexed files indexed, zero threats detected."
            } else {
                "Odonata scan finished. $indexed files indexed, $findings findings flagged for review."
            }
            return RoutineMatch("odonata_scan", msg, emptyList())
        }

        if (q.contains("list routines") || q.contains("what can you do") || q == "routines" || q == "help") {
            val names = mutableListOf("cerberus status", "privacy shield", "security scan")
            val custom = loadCustomArray(ctx)
            for (i in 0 until custom.length()) {
                val n = custom.optJSONObject(i)?.optString("name", "").orEmpty().replace('_', ' ')
                if (n.isNotEmpty()) names.add(n)
            }
            val skills = SkillStore.load(ctx).map { it.name }.take(5)
            val skillPart = if (skills.isEmpty()) "" else " Saved skills: ${skills.joinToString(", ")}."
            val msg = "Preloaded Cerberus routines: ${names.joinToString(", ")}.$skillPart"
            return RoutineMatch("list_routines", msg, emptyList())
        }

        // Vault-stored custom & seeded multi-opcode routines
        val custom = loadCustomArray(ctx)
        for (i in 0 until custom.length()) {
            val obj = custom.optJSONObject(i) ?: continue
            val triggers = obj.optJSONArray("triggers") ?: continue
            var matched = false
            for (t in 0 until triggers.length()) {
                val phrase = triggers.optString(t).trim().lowercase(Locale.US)
                if (phrase.isNotEmpty() && (q == phrase || q.contains(phrase))) {
                    matched = true
                    break
                }
            }
            if (!matched) continue
            val actions = obj.optJSONArray("actions") ?: JSONArray()
            val frames = ArrayList<CondylostylusOpCodes.Frame>()
            for (a in 0 until actions.length()) {
                compileActionToken(actions.optString(a))?.let { frames.add(it) }
            }
            val name = obj.optString("name", "custom_routine")
            val reply = obj.optString("reply", "Executed $name.")
            return RoutineMatch(name, reply, frames)
        }
        return null
    }

    private fun compileActionToken(raw: String): CondylostylusOpCodes.Frame? {
        val tok = raw.trim()
        val low = tok.lowercase(Locale.US)
        return when {
            low == "flash_on" -> CondylostylusOpCodes.Frame(CondylostylusOpCodes.OP_FLASH_SET, flags(true))
            low == "flash_off" -> CondylostylusOpCodes.Frame(CondylostylusOpCodes.OP_FLASH_SET, flags(false))
            low == "wifi_on" -> CondylostylusOpCodes.Frame(CondylostylusOpCodes.OP_WIFI_SET, flags(true))
            low == "wifi_off" -> CondylostylusOpCodes.Frame(CondylostylusOpCodes.OP_WIFI_SET, flags(false))
            low == "bt_on" -> CondylostylusOpCodes.Frame(CondylostylusOpCodes.OP_BT_SET, flags(true))
            low == "bt_off" -> CondylostylusOpCodes.Frame(CondylostylusOpCodes.OP_BT_SET, flags(false))
            low == "airplane_on" -> CondylostylusOpCodes.Frame(CondylostylusOpCodes.OP_AIRPLANE_SET, flags(true))
            low == "airplane_off" -> CondylostylusOpCodes.Frame(CondylostylusOpCodes.OP_AIRPLANE_SET, flags(false))
            low == "data_on" -> CondylostylusOpCodes.Frame(CondylostylusOpCodes.OP_DATA_SET, flags(true))
            low == "data_off" -> CondylostylusOpCodes.Frame(CondylostylusOpCodes.OP_DATA_SET, flags(false))
            low == "dark_on" -> CondylostylusOpCodes.Frame(CondylostylusOpCodes.OP_DARK_MODE_SET, flags(true))
            low == "dark_off" -> CondylostylusOpCodes.Frame(CondylostylusOpCodes.OP_DARK_MODE_SET, flags(false))
            low == "home" -> CondylostylusOpCodes.Frame(
                CondylostylusOpCodes.OP_GLOBAL_ACTION, flags(false), arg1 = AccessibilityService.GLOBAL_ACTION_HOME
            )
            low == "back" -> CondylostylusOpCodes.Frame(
                CondylostylusOpCodes.OP_GLOBAL_ACTION, flags(false), arg1 = AccessibilityService.GLOBAL_ACTION_BACK
            )
            low == "recents" -> CondylostylusOpCodes.Frame(
                CondylostylusOpCodes.OP_GLOBAL_ACTION, flags(false), arg1 = AccessibilityService.GLOBAL_ACTION_RECENTS
            )
            low == "screenshot" -> CondylostylusOpCodes.Frame(
                CondylostylusOpCodes.OP_GLOBAL_ACTION, flags(false), arg1 = AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT
            )
            low.startsWith("launch:") -> CondylostylusOpCodes.Frame(
                CondylostylusOpCodes.OP_INTENT_LAUNCH, 0, payload = tok.substringAfter(':').trim()
            )
            low.startsWith("sh:") -> CondylostylusOpCodes.Frame(
                CondylostylusOpCodes.OP_SHIZUKU_SHELL, 0, payload = tok.substringAfter(':').trim()
            )
            else -> null
        }
    }
}