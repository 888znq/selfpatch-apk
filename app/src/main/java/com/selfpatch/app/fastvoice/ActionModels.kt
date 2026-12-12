package com.selfpatch.app.fastvoice

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class SystemOp(val label: String) {
    TORCH_ON("Flash ON"),
    TORCH_OFF("Flash OFF"),
    TORCH_TOGGLE("Flash Toggle"),
    WIFI_ON("Wi-Fi ON"),
    WIFI_OFF("Wi-Fi OFF"),
    BT_ON("Bluetooth ON"),
    BT_OFF("Bluetooth OFF"),
    BRIGHTNESS_UP("Brightness +"),
    BRIGHTNESS_DOWN("Brightness -"),
    BRIGHTNESS_SET("Brightness %"),
    VOLUME_UP("Volume +"),
    VOLUME_DOWN("Volume -"),
    VOLUME_SET("Volume %"),
    VOLUME_MUTE("Volume Mute"),
    VOLUME_UNMUTE("Volume Unmute"),
    MEDIA_PLAY("Media Play"),
    MEDIA_PAUSE("Media Pause"),
    MEDIA_PLAY_PAUSE("Media Play/Pause"),
    MEDIA_NEXT("Media Next"),
    MEDIA_PREVIOUS("Media Previous"),
    MEDIA_STOP("Media Stop"),
    CLIP_COPY("Copy"),
    CLIP_PASTE("Paste"),
    CLIP_CUT("Cut"),
    CLIP_SELECT_ALL("Select All"),
    CLEAR_TEXT("Clear Text"),
    KEY_ENTER("Press Enter"),
    KEY_DELETE("Backspace"),
    OPEN_URL("Open URL"),
    MAPS_SEARCH("Maps Search"),
    MAPS_ROUTE("Maps Route"),
    APP_SEARCH("App Search"),
    LAUNCH_APP("Launch App"),
    DIRECT_CALL("Direct Call"),
    GLOBAL_HOME("Home"),
    GLOBAL_BACK("Back"),
    GLOBAL_RECENTS("Recents"),
    GLOBAL_NOTIFICATIONS("Notifications"),
    GLOBAL_QUICK_SETTINGS("Quick Settings"),
    GLOBAL_DISMISS_SHADE("Close Shade"),
    GLOBAL_POWER_DIALOG("Power Menu"),
    GLOBAL_SCREENSHOT("Screenshot"),
    GLOBAL_LOCK("Lock Screen");

    companion object {
        fun fromString(raw: String): SystemOp? =
            entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) }
    }
}

sealed class MacroStep {
    data class OpenApp(val packageName: String, val appLabel: String = "") : MacroStep()
    data class ClickByTextOrId(
        val text: String = "",
        val viewId: String = "",
        val fallbackX: Int = -1,
        val fallbackY: Int = -1
    ) : MacroStep()
    data class ClickCoordinates(val x: Int, val y: Int) : MacroStep()
    data class InputText(val text: String, val submit: Boolean = false) : MacroStep()
    data class Scroll(val direction: String) : MacroStep()
    data class WaitForNode(val query: String, val timeoutMs: Long = 3000L) : MacroStep()
    data class SystemAction(val op: SystemOp, val target: String = "", val value: String = "") : MacroStep()
    data object Back : MacroStep()
    data object Home : MacroStep()
    data class Delay(val ms: Long) : MacroStep()

    fun summary(): String = when (this) {
        is OpenApp -> "Open(${appLabel.ifBlank { packageName }})"
        is ClickByTextOrId -> {
            val lbl = text.ifBlank { viewId.substringAfter(":id/", viewId) }
            if (lbl.isNotBlank()) "Click($lbl)" else "Tap($fallbackX,$fallbackY)"
        }
        is ClickCoordinates -> "Tap($x,$y)"
        is InputText -> "Type(${text.take(18)})"
        is Scroll -> "Scroll($direction)"
        is WaitForNode -> "Wait($query)"
        is SystemAction -> op.label
        Back -> "Back"
        Home -> "Home"
        is Delay -> "Delay(${ms}ms)"
    }

    fun toJson(): JSONObject = JSONObject().apply {
        when (this@MacroStep) {
            is OpenApp -> {
                put("type", "OpenApp")
                put("packageName", packageName)
                put("appLabel", appLabel)
            }
            is ClickByTextOrId -> {
                put("type", "ClickByTextOrId")
                put("text", text)
                put("viewId", viewId)
                if (fallbackX >= 0 && fallbackY >= 0) {
                    put("fallbackX", fallbackX)
                    put("fallbackY", fallbackY)
                }
            }
            is ClickCoordinates -> {
                put("type", "ClickCoordinates")
                put("x", x)
                put("y", y)
            }
            is InputText -> {
                put("type", "InputText")
                put("text", text)
                put("submit", submit)
            }
            is Scroll -> {
                put("type", "Scroll")
                put("direction", direction)
            }
            is WaitForNode -> {
                put("type", "WaitForNode")
                put("query", query)
                put("timeoutMs", timeoutMs)
            }
            is SystemAction -> {
                put("type", "SystemAction")
                put("op", op.name)
                put("target", target)
                put("value", value)
            }
            Back -> put("type", "Back")
            Home -> put("type", "Home")
            is Delay -> {
                put("type", "Delay")
                put("ms", ms)
            }
        }
    }

    companion object {
        fun fromJson(o: JSONObject): MacroStep? = when (o.optString("type").trim().lowercase()) {
            "openapp", "open_app" -> OpenApp(
                packageName = o.optString("packageName").ifBlank { o.optString("package_name") },
                appLabel = o.optString("appLabel").ifBlank { o.optString("app_name") }
            )
            "clickbytextorid", "tap_element", "click_element", "click" -> ClickByTextOrId(
                text = o.optString("text"),
                viewId = o.optString("viewId").ifBlank { o.optString("view_id") },
                fallbackX = if (o.has("fallbackX")) o.optInt("fallbackX", -1) else o.optInt("fallback_x", -1),
                fallbackY = if (o.has("fallbackY")) o.optInt("fallbackY", -1) else o.optInt("fallback_y", -1)
            )
            "clickcoordinates", "click_at", "tap_coordinates", "tap_at", "tap" ->
                ClickCoordinates(o.optInt("x", -1), o.optInt("y", -1)).takeIf { it.x >= 0 && it.y >= 0 }
            "inputtext", "type_text", "typetext", "input_text", "type" ->
                InputText(o.optString("text"), o.optBoolean("submit", false))
            "scroll", "scroll_screen", "swipe" -> Scroll(o.optString("direction", "down"))
            "waitfornode", "wait_for_node" -> WaitForNode(
                query = o.optString("query"),
                timeoutMs = if (o.has("timeoutMs")) o.optLong("timeoutMs", 3000L) else o.optLong("timeout_ms", 3000L)
            )
            "systemaction", "system_action" -> SystemOp.fromString(o.optString("op"))?.let {
                SystemAction(it, o.optString("target"), o.optString("value"))
            }
            "back", "go_back" -> Back
            "home", "go_home" -> Home
            "delay", "wait" -> Delay(o.optLong("ms", 300L))
            else -> null
        }
    }
}

sealed class ActionSpec {
    data class DirectSystemAction(
        val op: SystemOp,
        val target: String = "",
        val value: String = ""
    ) : ActionSpec()

    data class RecordedMacroAction(
        val steps: List<MacroStep>
    ) : ActionSpec()

    fun compactLabel(): String = when (this) {
        is DirectSystemAction -> buildString {
            append(op.label)
            if (target.isNotBlank()) append(": ").append(target.take(24))
            else if (value.isNotBlank()) append(": ").append(value.take(16))
        }
        is RecordedMacroAction -> "Macro(${steps.size}): " + steps.take(3).joinToString(" -> ") { it.summary() }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        when (this@ActionSpec) {
            is DirectSystemAction -> {
                put("kind", "direct")
                put("op", op.name)
                put("target", target)
                put("value", value)
            }
            is RecordedMacroAction -> {
                put("kind", "macro")
                put("steps", JSONArray().apply { steps.forEach { put(it.toJson()) } })
            }
        }
    }

    companion object {
        fun fromJson(o: JSONObject): ActionSpec? {
            return when (o.optString("kind")) {
                "direct" -> {
                    val op = SystemOp.fromString(o.optString("op")) ?: return null
                    DirectSystemAction(op, o.optString("target"), o.optString("value"))
                }
                "macro" -> {
                    val arr = o.optJSONArray("steps") ?: JSONArray()
                    val list = ArrayList<MacroStep>(arr.length())
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let { MacroStep.fromJson(it)?.let(list::add) }
                    }
                    RecordedMacroAction(list)
                }
                else -> null
            }
        }
    }
}

/**
 * 3-Column Hot Cache Record:
 *   1) triggerName
 *   2) voiceVectors (L2-normalized FloatArrays)
 *   3) preWarmedAction (DirectSystemAction or RecordedMacroAction)
 */
data class CommandRecord(
    val id: String = UUID.randomUUID().toString().take(8),
    val triggerName: String,
    val voiceVectors: List<FloatArray>,
    val preWarmedAction: ActionSpec,
    val enabled: Boolean = true,
    val hitCount: Long = 0L,
    val aliases: List<String> = emptyList()
) {
    fun allPhrases(): List<String> =
        (listOf(triggerName) + aliases)
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .distinct()

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("triggerName", triggerName)
        put("enabled", enabled)
        put("hitCount", hitCount)
        put("aliases", JSONArray().apply { aliases.forEach { put(it) } })
        put("preWarmedAction", preWarmedAction.toJson())
        put("voiceVectors", JSONArray().apply {
            voiceVectors.forEach { vec ->
                val vArr = JSONArray()
                for (f in vec) vArr.put(f.toDouble())
                put(vArr)
            }
        })
    }

    companion object {
        fun fromJson(o: JSONObject): CommandRecord? {
            val trigger = o.optString("triggerName").trim()
            val actionObj = o.optJSONObject("preWarmedAction") ?: return null
            val action = ActionSpec.fromJson(actionObj) ?: return null
            if (trigger.isEmpty()) return null
            val vecsArr = o.optJSONArray("voiceVectors") ?: JSONArray()
            val vecs = ArrayList<FloatArray>(vecsArr.length())
            for (i in 0 until vecsArr.length()) {
                val arr = vecsArr.optJSONArray(i) ?: continue
                val f = FloatArray(arr.length()) { idx -> arr.optDouble(idx, 0.0).toFloat() }
                if (f.isNotEmpty()) vecs.add(f)
            }
            val aliasArr = o.optJSONArray("aliases") ?: JSONArray()
            val aliases = ArrayList<String>(aliasArr.length())
            for (i in 0 until aliasArr.length()) {
                val a = aliasArr.optString(i).trim().lowercase()
                if (a.isNotEmpty() && !a.equals(trigger, ignoreCase = true)) aliases.add(a)
            }
            return CommandRecord(
                id = o.optString("id").ifBlank { UUID.randomUUID().toString().take(8) },
                triggerName = trigger,
                voiceVectors = vecs,
                preWarmedAction = action,
                enabled = o.optBoolean("enabled", true),
                hitCount = o.optLong("hitCount", 0L),
                aliases = aliases.distinct()
            )
        }
    }
}