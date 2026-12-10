package com.selfpatch.app.vani

import org.json.JSONArray
import org.json.JSONObject

enum class StepType(val label: String) {
    LAUNCH("Launch app"), TAP("Tap"), LONG_PRESS("Long-press"), HOLD("Hold"), SET_TEXT("Set text"),
    SCROLL("Scroll"), SWIPE("Swipe"), BACK("Back"), WAIT("Wait"), WAIT_UNTIL("Wait until"),
    IF_PRESENT("If present"), ON_ERROR("On error"), AI_STEP("AI step"),
    SUBMIT("Enter / Search"), OPEN_URL("Open URL"), WEB_SEARCH("Web search"),
    IF("If"), ELSE("Else"), END_IF("End if"), LOOP("Repeat"), END_LOOP("End repeat"), END("End"), SET_VAR("Set variable"),
    PINCH("Pinch / zoom"), SELECT_TEXT("Select text"), GLOBAL("System action"), SYSTEM("System setting"),
}

data class Step(
    val type: StepType,
    val target: Target? = null,
    val value: String? = null,
    val timeoutMs: Long = 5000,
    val retries: Int = 1,
    val holdMs: Long = 700,
    val elseAction: String? = null,
    val mode: String? = null,
    val amount: Float? = null,
)

sealed interface StepEvent {
    data class Started(val index: Int, val step: Step, val label: String) : StepEvent
    data class Done(val index: Int, val note: String) : StepEvent
    data class Failed(val index: Int, val message: String) : StepEvent
    object Finished : StepEvent
}

fun describeStep(s: Step): String = when (s.type) {
    StepType.LAUNCH -> "Launch ${s.value}"
    StepType.TAP -> "Tap ${s.target?.describe()}"
    StepType.LONG_PRESS -> "Long-press ${s.target?.describe()}"
    StepType.HOLD -> "Hold ${s.target?.describe()} (${s.holdMs} ms)"
    StepType.SET_TEXT -> "Type text into ${s.target?.describe()} (${s.value?.length ?: 0} chars)"
    StepType.SCROLL -> "Scroll ${s.value}${s.mode?.let { " ($it)" } ?: ""}"
    StepType.SWIPE -> "Swipe ${s.value}"
    StepType.BACK -> "Press Back"
    StepType.WAIT -> "Wait ${s.value} ms"
    StepType.WAIT_UNTIL -> "Wait until \"${s.value}\""
    StepType.IF_PRESENT -> "If present \"${s.value}\""
    StepType.ON_ERROR -> "On error -> ${s.value}"
    StepType.AI_STEP -> "AI step: \"${s.value}\""
    StepType.SUBMIT -> "Press Enter / Search"
    StepType.OPEN_URL -> "Open ${s.value}"
    StepType.WEB_SEARCH -> "Search the web for \"${s.value}\""
    StepType.IF -> "If ${s.value}"
    StepType.ELSE -> "Else"
    StepType.END_IF -> "End if"
    StepType.LOOP -> "Repeat ${s.value} times"
    StepType.END_LOOP -> "End repeat"
    StepType.END -> "End (stop action)"
    StepType.SET_VAR -> "Set variable ${s.value}"
    StepType.PINCH -> "Pinch ${if (s.value == "out") "out (zoom out)" else "in (zoom in)"}"
    StepType.SELECT_TEXT -> "Text: ${s.value ?: "all"}"
    StepType.GLOBAL -> "System: ${s.value}"
    StepType.SYSTEM -> "Setting: ${s.value}"
}

object InputTemplate {
    private val rx = Regex("\\{([A-Za-z_][A-Za-z0-9_ ]{0,30})\\}")

    private fun texts(s: Step) = listOfNotNull(s.value, s.target?.text, s.target?.contentDesc)

    fun variablesIn(steps: List<Step>): List<String> =
        steps.flatMap { texts(it) }.flatMap { t -> rx.findAll(t).map { it.groupValues[1].trim() }.toList() }.distinct()

    fun missing(steps: List<Step>, inputs: Map<String, String>): List<String> =
        variablesIn(steps).filter { inputs[it].isNullOrBlank() }

    fun apply(text: String?, inputs: Map<String, String>): String? =
        text?.let { rx.replace(it) { m -> inputs[m.groupValues[1].trim()] ?: m.value } }

    fun apply(step: Step, inputs: Map<String, String>): Step = step.copy(
        value = apply(step.value, inputs),
        target = step.target?.copy(
            text = apply(step.target.text, inputs),
            contentDesc = apply(step.target.contentDesc, inputs),
        ),
    )
}

object Safety {
    private val words = listOf(
        "delete", "remove", "send", "pay", "purchase", "buy",
        "uninstall", "clear data", "clear storage", "transfer",
    )

    fun riskyWords(name: String, steps: List<Step>): List<String> {
        val hay = (listOf(name) + steps.flatMap { listOfNotNull(it.value, it.target?.text, it.target?.contentDesc) })
            .joinToString(" ").lowercase()
        return words.filter { w -> Regex("\\b" + Regex.escape(w)).containsMatchIn(hay) }
    }

    fun isRisky(name: String, steps: List<Step>): Boolean = riskyWords(name, steps).isNotEmpty()
}

object StepJson {
    private fun optStr(o: JSONObject, k: String): String? =
        if (o.has(k) && !o.isNull(k)) o.optString(k).takeIf { it.isNotEmpty() } else null

    private fun optFloat(o: JSONObject, k: String): Float? =
        if (o.has(k) && !o.isNull(k)) o.optDouble(k, Double.NaN).takeIf { !it.isNaN() }?.toFloat() else null

    fun targetToJson(t: Target): JSONObject = JSONObject().apply {
        t.viewId?.let { put("viewId", it) }
        t.text?.let { put("text", it) }
        t.contentDesc?.let { put("contentDesc", it) }
        t.relX?.let { put("relX", it.toDouble()) }
        t.relY?.let { put("relY", it.toDouble()) }
    }

    fun targetFromJson(o: JSONObject?): Target? {
        if (o == null) return null
        return Target(
            viewId = optStr(o, "viewId"),
            text = optStr(o, "text"),
            contentDesc = optStr(o, "contentDesc"),
            relX = optFloat(o, "relX"),
            relY = optFloat(o, "relY"),
        )
    }

    fun stepToJson(s: Step): JSONObject = JSONObject().apply {
        put("type", s.type.name)
        s.target?.let { put("target", targetToJson(it)) }
        s.value?.let { put("value", it) }
        put("timeoutMs", s.timeoutMs)
        put("retries", s.retries)
        put("holdMs", s.holdMs)
        s.elseAction?.let { put("elseAction", it) }
        s.mode?.let { put("mode", it) }
        s.amount?.let { put("amount", it.toDouble()) }
    }

    fun stepFromJson(o: JSONObject?): Step? {
        if (o == null) return null
        val type = runCatching { StepType.valueOf(o.optString("type")) }.getOrNull() ?: return null
        return Step(
            type = type,
            target = targetFromJson(o.optJSONObject("target")),
            value = optStr(o, "value"),
            timeoutMs = o.optLong("timeoutMs", 5000L),
            retries = o.optInt("retries", 1),
            holdMs = o.optLong("holdMs", 700L),
            elseAction = optStr(o, "elseAction"),
            mode = optStr(o, "mode"),
            amount = optFloat(o, "amount"),
        )
    }

    fun listToJson(steps: List<Step>): JSONArray = JSONArray().apply {
        steps.forEach { put(stepToJson(it)) }
    }

    fun listFromJson(arr: JSONArray?): List<Step> {
        if (arr == null) return emptyList()
        val out = ArrayList<Step>(arr.length())
        for (i in 0 until arr.length()) {
            stepFromJson(arr.optJSONObject(i))?.let { out.add(it) }
        }
        return out
    }
}
