package com.selfpatch.app.vani

import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo

/** Wraps AccessibilityNodeInfo as UiNode. Children are read lazily. */
class RealNode(private val n: AccessibilityNodeInfo, private val ctx: Context? = null) : UiNode {
    override val viewId: String? get() = n.viewIdResourceName
    override val text: String? get() = n.text?.toString()
    override val contentDesc: String? get() = n.contentDescription?.toString()
    override val bounds: Bounds
        get() {
            val r = Rect()
            n.getBoundsInScreen(r)
            return Bounds(r.left, r.top, r.right, r.bottom)
        }
    override val editable: Boolean get() = n.isEditable
    override val password: Boolean get() = n.isPassword
    override val scrollable: Boolean get() = n.isScrollable
    override val children: List<UiNode> get() = (0 until n.childCount).mapNotNull { i -> n.getChild(i)?.let { c -> RealNode(c, ctx) } }
    override val className: String? get() = n.className?.toString()
    override val clickable: Boolean get() = n.isClickable
    override val checked: Boolean? get() = if (n.isCheckable) n.isChecked else null
    override val focused: Boolean get() = n.isFocused
    override val enabled: Boolean get() = n.isEnabled
    override val visible: Boolean get() = n.isVisibleToUser
    override val showingHint: Boolean get() = n.isShowingHintText
    override val canScrollFwd: Boolean get() = n.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD }
    override val canScrollBack: Boolean get() = n.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD }

    override fun selectRange(start: Int, end: Int): Boolean {
        n.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        return n.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, end)
        })
    }

    override fun copy(): Boolean = n.performAction(AccessibilityNodeInfo.ACTION_COPY)
    override fun cut(): Boolean = n.performAction(AccessibilityNodeInfo.ACTION_CUT)
    override fun paste(): Boolean = n.performAction(AccessibilityNodeInfo.ACTION_PASTE)

    private fun clickableAncestor(): AccessibilityNodeInfo? {
        var c: AccessibilityNodeInfo? = n
        while (c != null && !c.isClickable) c = c.parent
        return c
    }

    override fun click(): Boolean = clickableAncestor()?.performAction(AccessibilityNodeInfo.ACTION_CLICK) ?: false
    override fun longClick(): Boolean = n.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)

    override fun setText(value: String): Boolean {
        n.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        n.performAction(AccessibilityNodeInfo.ACTION_CLICK) // some fields (browser address bars) only accept text once tapped into
        val b = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) }
        if (n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b)) return true
        // Fallback: clipboard paste, for fields that refuse ACTION_SET_TEXT.
        val c = ctx ?: return false
        if (!ClipboardPaste.copy(c, value)) return false
        n.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, n.text?.length ?: 0)
        })
        return n.performAction(AccessibilityNodeInfo.ACTION_PASTE)
    }

    override fun imeEnter(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && n.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)

    override fun scroll(forward: Boolean): Boolean =
        n.performAction(if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
}
