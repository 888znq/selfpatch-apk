package com.selfpatch.app.automation

import java.security.MessageDigest
import java.util.Locale

/**
 * Deterministic screen, modal, permission prompt, ad, and pop-up fingerprinter.
 * Hashes (packageName + normalizedWindowClass + structural viewIds + top-level static titles/actions)
 * while stripping dynamic user-input text and volatile numbers so recurring screens/modals
 * produce the exact same signature across sessions and devices.
 */
object ScreenSignatureGenerator {

    private val DIGITS_RE = Regex("\\d+")
    private val WHITESPACE_RE = Regex("\\s+")
    private val MODAL_CLASS_HINTS = listOf(
        "dialog", "popup", "alert", "bottomsheet", "grantpermissions", "resolver", "chooser"
    )
    private val MODAL_BUTTON_HINTS = setOf(
        "allow", "deny", "don't allow", "while using the app", "only this time",
        "not now", "skip", "dismiss", "cancel", "no thanks", "later", "close",
        "accept", "agree", "continue", "got it", "ok", "yes", "no"
    )

    fun generate(
        packageName: String,
        windowClass: String,
        nodes: List<IndexedNode>
    ): String {
        val pkg = packageName.trim().lowercase(Locale.US).ifBlank { "unknown" }
        val winCls = windowClass.trim().substringAfterLast('.').lowercase(Locale.US)

        val structuralTokens = ArrayList<String>(48)
        for (n in nodes) {
            val depth = n.hierarchyPath.count { it == '/' }
            val hasStableId = n.viewId.isNotEmpty()
            val isActionControl = n.clickable || n.editable
            val isTopTitle = !n.editable && depth <= 4 && n.text.length in 2..40

            if (hasStableId) {
                structuralTokens.add("id:${n.shortViewId.lowercase(Locale.US)}:${n.className.lowercase(Locale.US)}")
            } else if (isActionControl) {
                val stableLbl = normalizeStaticText(n.contentDescription.ifBlank { n.text })
                if (stableLbl.isNotEmpty()) {
                    structuralTokens.add("act:${n.className.lowercase(Locale.US)}:$stableLbl")
                } else {
                    structuralTokens.add("skel:${n.className.lowercase(Locale.US)}@${n.hierarchyPath}")
                }
            } else if (isTopTitle) {
                val titleNorm = normalizeStaticText(n.text)
                if (titleNorm.isNotEmpty()) {
                    structuralTokens.add("ttl:$titleNorm")
                }
            }
            if (structuralTokens.size >= 40) break
        }

        structuralTokens.sort()
        val canonical = buildString(512) {
            append("pkg=").append(pkg)
            append("|win=").append(winCls)
            for (tok in structuralTokens.distinct().take(28)) {
                append('|').append(tok)
            }
        }

        val digest = MessageDigest.getInstance("SHA-256")
            .digest(canonical.toByteArray(Charsets.UTF_8))
        val hex = StringBuilder(20).append("sig_")
        for (i in 0 until 8) {
            hex.append(String.format(Locale.US, "%02x", digest[i].toInt() and 0xFF))
        }
        return hex.toString()
    }

    fun computeStructuralHash64(packageName: String, nodes: List<IndexedNode>): Long {
        var h = -3750763034362895579L
        val prime = 1099511628211L
        for (c in packageName) h = (h xor c.code.toLong()) * prime
        h = (h xor nodes.size.toLong()) * prime
        for (n in nodes) {
            h = (h xor n.nodeKey.hashCode().toLong()) * prime
            h = (h xor (if (n.focused) 1L else 0L)) * prime
            h = (h xor (if (n.checked) 2L else 0L)) * prime
            h = (h xor (if (n.enabled) 4L else 0L)) * prime
            for (c in n.text) h = (h xor c.code.toLong()) * prime
        }
        return h
    }

    fun isLikelyBlockingModal(snapshot: ScreenSnapshot): Boolean {
        val winLow = snapshot.windowClass.lowercase(Locale.US)
        val pkgLow = snapshot.packageName.lowercase(Locale.US)
        if (pkgLow.contains("permissioncontroller") || pkgLow.contains("packageinstaller")) return true
        if (MODAL_CLASS_HINTS.any { winLow.contains(it) }) return true

        var modalBtnHits = 0
        for (n in snapshot.nodes) {
            if (!n.clickable) continue
            val lbl = n.primaryLabel().trim().lowercase(Locale.US)
            if (lbl in MODAL_BUTTON_HINTS) modalBtnHits++
        }
        return modalBtnHits >= 2 && snapshot.nodes.size <= 24
    }

    private fun normalizeStaticText(raw: String): String {
        val cleaned = raw.trim().lowercase(Locale.US)
            .replace(DIGITS_RE, "#")
            .replace(WHITESPACE_RE, " ")
            .trim()
        return if (cleaned.length <= 28) cleaned else cleaned.take(28)
    }
}
