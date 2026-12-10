package com.selfpatch.app.vani

import java.util.Locale

data class Bounds(val l: Int, val t: Int, val r: Int, val b: Int) {
    val cx get() = (l + r) / 2
    val cy get() = (t + b) / 2
}

/** How to find a UI element. Tried in order: viewId, text, contentDesc, then relative position. */
data class Target(
    val viewId: String? = null,
    val text: String? = null,
    val contentDesc: String? = null,
    val relX: Float? = null,
    val relY: Float? = null,
) {
    fun describe(): String = listOfNotNull(
        viewId?.let { "id=$it" },
        text?.let { "text=\"$it\"" },
        contentDesc?.let { "desc=\"$it\"" },
        if (relX != null && relY != null) String.format(Locale.US, "pos=(%.2f,%.2f)", relX, relY) else null,
    ).joinToString(", ").ifEmpty { "screen" }
}

fun Target?.isSet(): Boolean = this != null &&
    (!viewId.isNullOrBlank() || !text.isNullOrBlank() || !contentDesc.isNullOrBlank() || (relX != null && relY != null))

/** [acted] = the gesture/click WAS delivered (it just had no visible effect), so it must never be repeated automatically. */
class StepFailure(message: String, val acted: Boolean = false) : Exception(message)

data class OcrLine(val text: String, val cx: Int, val cy: Int)

/** Abstraction over AccessibilityNodeInfo so the executor can be tested with a fake tree. */
interface UiNode {
    val viewId: String?
    val text: String?
    val contentDesc: String?
    val bounds: Bounds
    val editable: Boolean
    val password: Boolean
    val scrollable: Boolean
    val children: List<UiNode>
    val className: String? get() = null
    val clickable: Boolean get() = false
    /** null = not a checkable control. */
    val checked: Boolean? get() = null
    val focused: Boolean get() = false
    val enabled: Boolean get() = true
    val visible: Boolean get() = true
    /** The text shown is only the field's hint (the field is empty). */
    val showingHint: Boolean get() = false
    val canScrollFwd: Boolean get() = scrollable
    val canScrollBack: Boolean get() = scrollable
    fun selectRange(start: Int, end: Int): Boolean = false
    fun copy(): Boolean = false
    fun cut(): Boolean = false
    fun paste(): Boolean = false
    fun click(): Boolean
    fun longClick(): Boolean
    fun setText(value: String): Boolean
    fun scroll(forward: Boolean): Boolean
    /** Fires the keyboard's Enter/Search action on this field (Android 11+). */
    fun imeEnter(): Boolean = false
}

interface ScreenDriver {
    suspend fun root(): UiNode?
    suspend fun currentPackage(): String?
    suspend fun screenSize(): Pair<Int, Int>
    suspend fun tapAt(x: Int, y: Int): Boolean
    suspend fun longPressAt(x: Int, y: Int): Boolean
    suspend fun holdAt(x: Int, y: Int, durationMs: Long = 700): Boolean = longPressAt(x, y)
    /** direction = up | down | left | right (finger direction). gentle = middle band, used by scroll. */
    suspend fun swipe(direction: String, gentle: Boolean = false): Boolean
    suspend fun back(): Boolean
    suspend fun launch(packageName: String): Boolean
    suspend fun pause(ms: Long)
    /** Indexed, role-tagged text view of the screen for the AI (see [ScreenReader]). */
    suspend fun snapshot(): String = ScreenReader.describe(this)
    /** Two-finger gesture around (cx, cy). zoomIn = fingers move apart. */
    suspend fun pinch(zoomIn: Boolean, cx: Int, cy: Int, span: Int, durationMs: Long = 450): Boolean = false
    /** Straight finger drag; short durations behave like a fling. */
    suspend fun swipeBy(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean = false
    /** Long-press at (x1,y1) for [holdMs], then drag to (x2,y2) over [moveMs]: picks up an item for drag and drop. */
    suspend fun dragHold(x1: Int, y1: Int, x2: Int, y2: Int, holdMs: Long, moveMs: Long): Boolean = false
    /** home, back, recents, notifications, quick_settings, power_dialog, lock_screen, screenshot, split_screen, all_apps, dismiss_shade */
    suspend fun global(action: String): Boolean = false
    /** System settings and device controls (Phase 2: SystemControl). Returns a note; throws [StepFailure]. */
    suspend fun system(key: String, value: String): String = throw StepFailure("System control is not available yet")
    /** One line: screen on/off, locked, keyboard, battery. */
    suspend fun deviceInfo(): String = ""
    /** Screenshot + OCR lines. No on-device OCR is bundled (keeps the APK small), so this is empty by default. */
    suspend fun ocrLines(): List<OcrLine> = emptyList()
    /** Presses Enter/Search: IME action on the focused field, then a search/go button, then a tap near the keyboard's action key. */
    suspend fun submit(): Boolean = false
    suspend fun openUrl(url: String, packageName: String? = null): Boolean = false
    suspend fun webSearch(query: String, packageName: String? = null): Boolean = false
    suspend fun ocrFind(label: String): Pair<Int, Int>? = null
    /** Downscaled JPEG (base64) of the current screen for a vision model (Android 11+), or null. */
    suspend fun screenshotJpeg(): String? = null
}

fun UiNode.walk(): Sequence<UiNode> = sequence { yield(this@walk); for (c in children) yieldAll(c.walk()) }

fun UiNode.signature(): Int = walk().fold(17) { h, n ->
    31 * h + (n.text ?: "").hashCode() + 7 * (n.viewId ?: "").hashCode() + n.bounds.hashCode() +
        13 * (n.contentDesc ?: "").hashCode() + 3 * (n.checked?.hashCode() ?: 0)
}

data class Match(val node: UiNode?, val x: Int, val y: Int, val how: String)

object NodeFinder {
    /** viewId -> text -> contentDescription -> relative position. */
    fun find(root: UiNode, t: Target, screen: Pair<Int, Int>): Match? {
        val all = root.walk().toList()
        t.viewId?.takeIf { it.isNotBlank() }?.let { id ->
            val short = id.substringAfter(":id/")
            all.firstOrNull { it.viewId == id } ?: all.firstOrNull { n -> n.viewId?.endsWith(":id/$short") == true }
        }?.let { return Match(it, it.bounds.cx, it.bounds.cy, "view id") }
        t.text?.takeIf { it.isNotBlank() }?.let { s ->
            all.firstOrNull { it.text.equals(s, true) } ?: all.firstOrNull { it.text?.contains(s, true) == true }
        }?.let { return Match(it, it.bounds.cx, it.bounds.cy, "text") }
        t.contentDesc?.takeIf { it.isNotBlank() }?.let { s ->
            all.firstOrNull { it.contentDesc.equals(s, true) } ?: all.firstOrNull { it.contentDesc?.contains(s, true) == true }
        }?.let { return Match(it, it.bounds.cx, it.bounds.cy, "description") }
        val rx = t.relX
        val ry = t.relY
        if (rx != null && ry != null) {
            val x = (rx * screen.first).toInt()
            val y = (ry * screen.second).toInt()
            val under = all.filter { it.visible && it.bounds.l <= x && x <= it.bounds.r && it.bounds.t <= y && y <= it.bounds.b }
            // Smallest visible node under the point (a hidden or off-screen node behind it must never win).
            fun area(n: UiNode) = (n.bounds.r - n.bounds.l).toLong() * (n.bounds.b - n.bounds.t)
            val hit = under.filter { it.clickable || it.checked != null }.minByOrNull { area(it) }
                ?: under.minByOrNull { area(it) }
            return Match(hit, x, y, "position")
        }
        return null
    }
}
