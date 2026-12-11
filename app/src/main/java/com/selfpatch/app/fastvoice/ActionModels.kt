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
    VOLUME_MUTE("Volume Mute"),
    LAUNCH_APP("Launch App"),
    DIRECT_CALL("Direct Call"),
    GLOBAL_HOME("Home"),
    GLOBAL_BACK("Back"),
    GLOBAL_RECENTS("Recents"),
    GLOBAL_NOTIFICATIONS("Notifications"),
    GLOBAL_SCREENSHOT("Screenshot"),
    GLOBAL_LOCK("Lock Screen");

    companion object {
        fun fromString(raw: String): SystemOp? =
            entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) }
    }
}

sealed class MacroStep {
    data class OpenApp(val packageName: String, val appLabel: String = "") : MacroStep()
    data class ClickByTextOrId(val text: String = "", val viewId: String = "") : MacroStep()
    data class ClickCoordinates(val x: Int, val y: Int) : MacroStep()
    data class InputText(val text: String, val submit: Boolean = false) : MacroStep()
    data class Scroll(val direction: String) : MacroStep()
    data class WaitForNode(val query: String, val timeoutMs: Long = 3000L) : MacroStep()
    data object Back : MacroStep()
    data object Home : MacroStep()
    data class Delay(val ms: Long) : MacroStep()

    fun summary(): String = when (this) {
        is OpenApp -> "Open(${appLabel.ifBlank { packageName }})"
        is ClickByTextOrId -> "Click(${text.ifBlank { viewId }})"
        is ClickCoordinates -> "Tap($x,$y)"
        is InputText -> "Type(${text.take(18)})"
        is Scroll -> "Scroll($direction)"
        is WaitForNode -> "Wait($query)"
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
            Back -> put("type", "Back")
            Home -> put("type", "Home")
            is Delay -> {
                put("type", "Delay")
                put("ms", ms)
            }
        }
    }

    companion object {
        fun fromJson(o: JSONObject): MacroStep? = when (o.optString("type")) {
            "OpenApp" -> OpenApp(o.optString("packageName"), o.optString("appLabel"))
            "ClickByTextOrId" -> ClickByTextOrId(o.optString("text"), o.optString("viewId"))
            "ClickCoordinates" -> ClickCoordinates(o.optInt("x"), o.optInt("y"))
            "InputText" -> InputText(o.optString("text"), o.optBoolean("submit", false))
            "Scroll" -> Scroll(o.optString("direction", "down"))
            "WaitForNode" -> WaitForNode(o.optString("query"), o.optLong("timeoutMs", 3000L))
            "Back" -> Back
            "Home" -> Home
            "Delay" -> Delay(o.optLong("ms", 300L))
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
    val hitCount: Long = 0L
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("triggerName", triggerName)
        put("enabled", enabled)
        put("hitCount", hitCount)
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
            return CommandRecord(
                id = o.optString("id").ifBlank { UUID.randomUUID().toString().take(8) },
                triggerName = trigger,
                voiceVectors = vecs,
                preWarmedAction = action,
                enabled = o.optBoolean("enabled", true),
                hitCount = o.optLong("hitCount", 0L)
            )
        }
    }
}