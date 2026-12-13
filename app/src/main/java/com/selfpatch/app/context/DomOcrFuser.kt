package com.selfpatch.app.context

import com.selfpatch.app.context.fb.UiFlags
import java.util.Locale

/**
 * LAYER 2C: Adaptive OCR Trigger + Integer IoU Spatial DOM-OCR Fuser.
 * Injects unmatched on-screen OCR boxes as virtual clickable #id elements directly into
 * the unified perception table while keeping native text-rich screens at 0ms OCR overhead.
 */
object DomOcrFuser {

    private val VISUAL_OR_WEB_PKGS = arrayOf(
        "brave", "chrome", "firefox", "webview", "maps", "youtube", "games", "unity", "flutter", "camera", "gallery", "photos"
    )

    fun shouldRunOcr(
        dom: LiveDomIndex.RichDomSnapshot,
        @Suppress("UNUSED_PARAMETER") utterance: String,
        lastActionFailed: Boolean
    ): Boolean {
        if (lastActionFailed) return true
        if (dom.nodes.size < 8) return true

        var labeledClickable = 0
        for (n in dom.nodes) {
            if ((n.isClickable || n.isEditable) && (n.text.isNotEmpty() || n.desc.isNotEmpty())) {
                labeledClickable++
            }
        }
        if (labeledClickable < 5) return true

        val pkgLow = dom.activePkg.lowercase(Locale.US)
        return VISUAL_OR_WEB_PKGS.any { pkgLow.contains(it) } && labeledClickable < 18
    }

    fun needsVisualAttachment(dom: LiveDomIndex.RichDomSnapshot, ocrCount: Int): Boolean {
        if (dom.nodes.size < 4 && ocrCount < 3) return true
        val pkgLow = dom.activePkg.lowercase(Locale.US)
        return (pkgLow.contains("maps") || pkgLow.contains("camera") || pkgLow.contains("photos")) && dom.nodes.size < 10
    }

    fun fuse(
        dom: LiveDomIndex.RichDomSnapshot,
        ocrBoxes: List<LocalOcrEngine.OcrBox>,
        maxVirtualNodes: Int = 24
    ): Pair<List<LiveDomIndex.RichDomNode>, Int> {
        if (ocrBoxes.isEmpty()) return dom.nodes to 0

        val out = ArrayList<LiveDomIndex.RichDomNode>(dom.nodes.size + minOf(ocrBoxes.size, maxVirtualNodes))
        out.addAll(dom.nodes)
        var nextId = (dom.nodes.maxOfOrNull { it.id } ?: 0) + 1
        var added = 0
        val w = dom.screenW.coerceAtLeast(1)
        val h = dom.screenH.coerceAtLeast(1)

        for (box in ocrBoxes) {
            if (added >= maxVirtualNodes) break
            if (isCoveredByDom(box, dom.nodes)) continue

            val nx = ((box.cx.toLong() * 1000L) / w).toInt().coerceIn(0, 1000)
            val ny = ((box.cy.toLong() * 1000L) / h).toInt().coerceIn(0, 1000)
            out.add(
                LiveDomIndex.RichDomNode(
                    id = nextId++,
                    parentId = 0,
                    zLayer = 100,
                    windowType = 1,
                    left = box.left,
                    top = box.top,
                    right = box.right,
                    bottom = box.bottom,
                    cx = box.cx,
                    cy = box.cy,
                    nx = nx,
                    ny = ny,
                    flags = UiFlags.OCR_VIRTUAL or UiFlags.CLICKABLE or UiFlags.ENABLED,
                    scrollMask = 0,
                    shortId = box.text.take(16),
                    fullViewId = "",
                    cls = "OcrText",
                    pkg = dom.activePkg,
                    text = box.text,
                    desc = "",
                    hint = "",
                    stateDesc = "",
                    targetUrl = ""
                )
            )
            added++
        }
        return out to added
    }

    private fun isCoveredByDom(box: LocalOcrEngine.OcrBox, nodes: List<LiveDomIndex.RichDomNode>): Boolean {
        val boxArea = (box.right - box.left).coerceAtLeast(1).toLong() * (box.bottom - box.top).coerceAtLeast(1).toLong()
        val boxLow = box.text.lowercase(Locale.US)
        for (n in nodes) {
            if (n.text.isEmpty() && n.desc.isEmpty()) continue
            val ix1 = maxOf(box.left, n.left)
            val iy1 = maxOf(box.top, n.top)
            val ix2 = minOf(box.right, n.right)
            val iy2 = minOf(box.bottom, n.bottom)
            if (ix2 <= ix1 || iy2 <= iy1) continue

            val inter = (ix2 - ix1).toLong() * (iy2 - iy1).toLong()
            val nodeArea = (n.right - n.left).coerceAtLeast(1).toLong() * (n.bottom - n.top).coerceAtLeast(1).toLong()
            val union = (boxArea + nodeArea - inter).coerceAtLeast(1L)
            val iouPct = (inter * 100L) / union
            val containPct = (inter * 100L) / boxArea
            if (iouPct >= 45L || containPct >= 75L) {
                val nt = n.text.lowercase(Locale.US)
                val nd = n.desc.lowercase(Locale.US)
                if (nt.contains(boxLow) || boxLow.contains(nt) || (nd.isNotEmpty() && (nd.contains(boxLow) || boxLow.contains(nd)))) {
                    return true
                }
            }
        }
        return false
    }
}
