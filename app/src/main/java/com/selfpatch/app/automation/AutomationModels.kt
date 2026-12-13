package com.selfpatch.app.automation

import android.graphics.Rect
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

enum class AutomationState {
    IDLE,
    ARMED,
    EXECUTING,
    AWAITING_USER_EXCEPTION,
    DISARMING
}

enum class AtomicActionType {
    CLICK,
    INPUT_TEXT,
    SCROLL,
    BACK,
    WAIT,
    COMPLETE,
    OPEN_APP,
    EXCEPTION;

    companion object {
        fun fromString(raw: String): AtomicActionType? = when (raw.trim().uppercase(Locale.US)) {
            "CLICK", "TAP", "TAP_NODE" -> CLICK
            "INPUT_TEXT", "TYPE", "TYPE_TEXT", "SET_TEXT" -> INPUT_TEXT
            "SCROLL", "SWIPE" -> SCROLL
            "BACK", "GO_BACK" -> BACK
            "WAIT", "DELAY" -> WAIT
            "COMPLETE", "DONE", "FINISH" -> COMPLETE
            "OPEN_APP", "LAUNCH_APP" -> OPEN_APP
            "EXCEPTION", "STUCK", "ASK_USER" -> EXCEPTION
            else -> null
        }
    }
}

data class IndexedNode(
    val index: Int,
    val nodeKey: String,
    val viewId: String,
    val className: String,
    val text: String,
    val contentDescription: String,
    val hintText: String,
    val hierarchyPath: String,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val focused: Boolean,
    val enabled: Boolean,
    val checkable: Boolean,
    val checked: Boolean,
    val selected: Boolean,
    val bounds: Rect,
    val windowType: Int,
    val zLayer: Int
) {
    val cx: Int get() = bounds.centerX()
    val cy: Int get() = bounds.centerY()
    val shortViewId: String get() = viewId.substringAfter(":id/", viewId)

    fun primaryLabel(): String =
        text.ifBlank { contentDescription }.ifBlank { hintText }.ifBlank { shortViewId }.ifBlank { className }

    fun toCompactJson(): JSONObject = JSONObject().apply {
        put("i", index)
        put("k", nodeKey)
        if (viewId.isNotEmpty()) put("id", shortViewId)
        put("cls", className)
        if (text.isNotEmpty()) put("t", text)
        if (contentDescription.isNotEmpty() && !contentDescription.equals(text, ignoreCase = true)) {
            put("d", contentDescription)
        }
        if (hintText.isNotEmpty() && !hintText.equals(text, ignoreCase = true)) {
            put("h", hintText)
        }
        put("p", hierarchyPath)
        val flags = JSONArray().apply {
            if (clickable) put("c")
            if (editable) put("e")
            if (scrollable) put("s")
            if (focused) put("f")
            if (!enabled) put("!en")
            if (checked) put("chk")
            if (selected) put("sel")
        }
        if (flags.length() > 0) put("fl", flags)
        put("b", JSONArray().apply {
            put(bounds.left); put(bounds.top); put(bounds.right); put(bounds.bottom)
        })
    }

    fun toPersistJson(): JSONObject = JSONObject().apply {
        put("nodeKey", nodeKey)
        put("viewId", viewId)
        put("className", className)
        put("text", text)
        put("contentDescription", contentDescription)
        put("hintText", hintText)
        put("hierarchyPath", hierarchyPath)
        put("clickable", clickable)
        put("editable", editable)
        put("scrollable", scrollable)
        put("focused", focused)
        put("enabled", enabled)
        put("checkable", checkable)
        put("checked", checked)
        put("selected", selected)
        put("l", bounds.left)
        put("t", bounds.top)
        put("r", bounds.right)
        put("b", bounds.bottom)
        put("windowType", windowType)
        put("zLayer", zLayer)
    }

    companion object {
        fun fromPersistJson(idx: Int, o: JSONObject): IndexedNode? {
            val key = o.optString("nodeKey").trim()
            if (key.isEmpty()) return null
            return IndexedNode(
                index = idx,
                nodeKey = key,
                viewId = o.optString("viewId"),
                className = o.optString("className", "View"),
                text = o.optString("text"),
                contentDescription = o.optString("contentDescription"),
                hintText = o.optString("hintText"),
                hierarchyPath = o.optString("hierarchyPath"),
                clickable = o.optBoolean("clickable", false),
                editable = o.optBoolean("editable", false),
                scrollable = o.optBoolean("scrollable", false),
                focused = o.optBoolean("focused", false),
                enabled = o.optBoolean("enabled", true),
                checkable = o.optBoolean("checkable", false),
                checked = o.optBoolean("checked", false),
                selected = o.optBoolean("selected", false),
                bounds = Rect(o.optInt("l"), o.optInt("t"), o.optInt("r"), o.optInt("b")),
                windowType = o.optInt("windowType", 1),
                zLayer = o.optInt("zLayer", 0)
            )
        }
    }
}

data class ScreenSnapshot(
    val packageName: String,
    val windowClass: String,
    val screenSignature: String,
    val screenWidth: Int,
    val screenHeight: Int,
    val capturedAtMs: Long,
    val nodes: List<IndexedNode>,
    val structuralHash: Long,
    val isLoadingState: Boolean = false
) {
    fun toGeminiJson(maxNodes: Int = 80): JSONObject = JSONObject().apply {
        put("pkg", packageName)
        if (windowClass.isNotEmpty()) put("win", windowClass.substringAfterLast('.'))
        put("sig", screenSignature)
        put("scr", "${screenWidth}x${screenHeight}")
        if (isLoadingState) put("loading", true)
        val arr = JSONArray()
        for (n in nodes.take(maxNodes)) {
            arr.put(n.toCompactJson())
        }
        put("nodes", arr)
    }

    fun toPersistJson(): JSONObject = JSONObject().apply {
        put("packageName", packageName)
        put("windowClass", windowClass)
        put("screenSignature", screenSignature)
        put("screenWidth", screenWidth)
        put("screenHeight", screenHeight)
        put("capturedAtMs", capturedAtMs)
        put("structuralHash", structuralHash)
        val arr = JSONArray()
        for (n in nodes.take(64)) {
            if (n.clickable || n.editable || n.scrollable || n.viewId.isNotEmpty()) {
                arr.put(n.toPersistJson())
            }
        }
        put("nodes", arr)
    }

    companion object {
        fun fromPersistJson(o: JSONObject): ScreenSnapshot? {
            val pkg = o.optString("packageName").trim()
            val sig = o.optString("screenSignature").trim()
            if (pkg.isEmpty() || sig.isEmpty()) return null
            val arr = o.optJSONArray("nodes") ?: JSONArray()
            val list = ArrayList<IndexedNode>(arr.length())
            for (i in 0 until arr.length()) {
                val no = arr.optJSONObject(i) ?: continue
                IndexedNode.fromPersistJson(list.size + 1, no)?.let(list::add)
            }
            return ScreenSnapshot(
                packageName = pkg,
                windowClass = o.optString("windowClass"),
                screenSignature = sig,
                screenWidth = o.optInt("screenWidth", 1080),
                screenHeight = o.optInt("screenHeight", 2400),
                capturedAtMs = o.optLong("capturedAtMs", 0L),
                nodes = list,
                structuralHash = o.optLong("structuralHash", 0L),
                isLoadingState = false
            )
        }
    }
}

data class AtomicAction(
    val type: AtomicActionType,
    val targetKey: String = "",
    val nodeIndex: Int = -1,
    val text: String = "",
    val submit: Boolean = false,
    val direction: String = "down",
    val packageName: String = "",
    val waitMs: Long = 1200L,
    val expectedChange: String = "any",
    val reason: String = ""
) {
    fun summary(): String = when (type) {
        AtomicActionType.CLICK -> "CLICK(${targetKey.ifBlank { "#$nodeIndex" }})"
        AtomicActionType.INPUT_TEXT -> "INPUT_TEXT(${text.take(18)},submit=$submit)"
        AtomicActionType.SCROLL -> "SCROLL($direction)"
        AtomicActionType.BACK -> "BACK"
        AtomicActionType.WAIT -> "WAIT(${waitMs}ms)"
        AtomicActionType.COMPLETE -> "COMPLETE(${reason.take(28)})"
        AtomicActionType.OPEN_APP -> "OPEN_APP($packageName)"
        AtomicActionType.EXCEPTION -> "EXCEPTION(${reason.take(28)})"
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("action", type.name)
        if (targetKey.isNotEmpty()) put("targetKey", targetKey)
        if (nodeIndex > 0) put("nodeIndex", nodeIndex)
        if (text.isNotEmpty()) put("text", text)
        if (submit) put("submit", true)
        if (type == AtomicActionType.SCROLL) put("direction", direction)
        if (packageName.isNotEmpty()) put("packageName", packageName)
        if (type == AtomicActionType.WAIT) put("waitMs", waitMs)
        if (expectedChange.isNotEmpty()) put("expectedChange", expectedChange)
        if (reason.isNotEmpty()) put("reason", reason)
    }

    companion object {
        fun fromJson(o: JSONObject): AtomicAction? {
            val raw = o.optString("action").ifBlank { o.optString("type") }
            val type = AtomicActionType.fromString(raw) ?: return null
            return AtomicAction(
                type = type,
                targetKey = o.optString("targetKey").ifBlank { o.optString("selector") }.trim(),
                nodeIndex = if (o.has("nodeIndex")) o.optInt("nodeIndex", -1) else o.optInt("i", -1),
                text = o.optString("text"),
                submit = o.optBoolean("submit", false),
                direction = o.optString("direction", "down").trim().lowercase(Locale.US).ifBlank { "down" },
                packageName = o.optString("packageName").ifBlank { o.optString("pkg") }.trim(),
                waitMs = o.optLong("waitMs", 1200L).coerceIn(150L, 6000L),
                expectedChange = o.optString("expectedChange", "any").trim().lowercase(Locale.US),
                reason = o.optString("reason").trim().take(120)
            )
        }
    }
}

data class ExceptionRule(
    val screenSignature: String,
    val packageName: String,
    val windowClass: String,
    val resolutionAction: AtomicAction,
    val targetSelector: String,
    val contextMetadata: String,
    val hitCount: Int = 0,
    val updatedAtMs: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("screenSignature", screenSignature)
        put("packageName", packageName)
        put("windowClass", windowClass)
        put("resolutionAction", resolutionAction.toJson())
        put("targetSelector", targetSelector)
        put("contextMetadata", contextMetadata)
        put("hitCount", hitCount)
        put("updatedAtMs", updatedAtMs)
    }

    companion object {
        fun fromJson(o: JSONObject): ExceptionRule? {
            val sig = o.optString("screenSignature").trim()
            val actObj = o.optJSONObject("resolutionAction") ?: return null
            val act = AtomicAction.fromJson(actObj) ?: return null
            if (sig.isEmpty()) return null
            return ExceptionRule(
                screenSignature = sig,
                packageName = o.optString("packageName"),
                windowClass = o.optString("windowClass"),
                resolutionAction = act,
                targetSelector = o.optString("targetSelector"),
                contextMetadata = o.optString("contextMetadata"),
                hitCount = o.optInt("hitCount", 0),
                updatedAtMs = o.optLong("updatedAtMs", 0L)
            )
        }
    }
}

data class TransitionEdge(
    val packageName: String,
    val fromSignature: String,
    val actionSummary: String,
    val targetKey: String,
    val toSignature: String,
    val successCount: Int = 1,
    val updatedAtMs: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("packageName", packageName)
        put("fromSignature", fromSignature)
        put("actionSummary", actionSummary)
        put("targetKey", targetKey)
        put("toSignature", toSignature)
        put("successCount", successCount)
        put("updatedAtMs", updatedAtMs)
    }

    companion object {
        fun fromJson(o: JSONObject): TransitionEdge? {
            val from = o.optString("fromSignature").trim()
            val to = o.optString("toSignature").trim()
            if (from.isEmpty() || to.isEmpty()) return null
            return TransitionEdge(
                packageName = o.optString("packageName"),
                fromSignature = from,
                actionSummary = o.optString("actionSummary"),
                targetKey = o.optString("targetKey"),
                toSignature = to,
                successCount = o.optInt("successCount", 1),
                updatedAtMs = o.optLong("updatedAtMs", 0L)
            )
        }
    }
}

data class PendingExceptionPrompt(
    val screenSignature: String,
    val packageName: String,
    val windowClass: String,
    val promptText: String,
    val visibleOptions: List<String>,
    val snapshot: ScreenSnapshot
)

data class TaskResult(
    val success: Boolean,
    val summary: String,
    val stepsExecuted: Int,
    val durationMs: Long,
    val transitions: List<TransitionEdge> = emptyList()
)
