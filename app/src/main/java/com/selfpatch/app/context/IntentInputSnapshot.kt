package com.selfpatch.app.context

import com.selfpatch.app.fastvoice.CommandRegistry
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

/**
 * LAYER 5: Raw Input, Multi-Hypothesis STT & Relevant Installed-App Matcher.
 * Passes undistorted utterance + top SpeechRecognizer alternatives + already-executed prefix
 * so Gemini resolves Indian-English/Hinglish STT ambiguity on turn 1.
 */
object IntentContextBus {

    const val SRC_UNKNOWN = 0
    const val SRC_STT_PARTIAL = 1
    const val SRC_STT_FINAL = 2
    const val SRC_TEXT_BENCH = 3
    const val SRC_GUIDED = 4
    const val SRC_HOP_FOLLOWUP = 5

    data class IntentInputSnapshot(
        val primaryUtterance: String,
        val altHypotheses: List<String>,
        val alreadyExecutedPrefix: String,
        val remainingTail: String,
        val appHint: String,
        val inputSource: Int,
        val speechEndNs: Long,
        val appCandidates: List<Pair<String, String>>
    )

    private val latestVoiceRef = AtomicReference<IntentInputSnapshot?>(null)

    fun recordVoiceInput(
        primary: String,
        candidates: List<String>,
        alreadyExecutedPrefix: String = "",
        remainingTail: String = "",
        appHint: String = "",
        isPartial: Boolean = false,
        speechEndNs: Long = 0L
    ) {
        val cleanPrimary = primary.trim()
        val alts = ArrayList<String>(3)
        for (c in candidates) {
            val t = c.trim()
            if (t.isNotEmpty() && !t.equals(cleanPrimary, ignoreCase = true) && alts.none { it.equals(t, true) }) {
                alts.add(t)
                if (alts.size >= 3) break
            }
        }
        latestVoiceRef.set(
            IntentInputSnapshot(
                primaryUtterance = cleanPrimary,
                altHypotheses = alts,
                alreadyExecutedPrefix = alreadyExecutedPrefix.trim(),
                remainingTail = remainingTail.trim(),
                appHint = appHint.trim(),
                inputSource = if (isPartial) SRC_STT_PARTIAL else SRC_STT_FINAL,
                speechEndNs = speechEndNs,
                appCandidates = emptyList()
            )
        )
    }

    fun buildForTurn(
        phrase: String,
        inputSource: Int = SRC_TEXT_BENCH,
        appHintOverride: String = ""
    ): IntentInputSnapshot {
        val prev = latestVoiceRef.get()
        val clean = phrase.trim()
        val useVoiceAlts = prev != null && clean.isNotEmpty() &&
            (prev.primaryUtterance.contains(clean, ignoreCase = true) || clean.contains(prev.primaryUtterance, ignoreCase = true))
        val alts = if (useVoiceAlts) prev!!.altHypotheses else emptyList()
        val prefix = if (useVoiceAlts) prev!!.alreadyExecutedPrefix else ""
        val tail = if (useVoiceAlts) prev!!.remainingTail else ""
        val hint = appHintOverride.ifBlank { if (useVoiceAlts) prev!!.appHint else "" }
        val src = if (useVoiceAlts) prev!!.inputSource else inputSource
        val endNs = if (useVoiceAlts) prev!!.speechEndNs else 0L
        val apps = if (clean.isNotEmpty()) matchRelevantApps(clean, alts, maxCount = 5) else emptyList()

        return IntentInputSnapshot(
            primaryUtterance = clean,
            altHypotheses = alts,
            alreadyExecutedPrefix = prefix,
            remainingTail = tail,
            appHint = hint,
            inputSource = src,
            speechEndNs = endNs,
            appCandidates = apps
        )
    }

    fun matchRelevantApps(
        utterance: String,
        alts: List<String> = emptyList(),
        maxCount: Int = 5
    ): List<Pair<String, String>> {
        val labels = CommandRegistry.installedAppLabels
        if (labels.isEmpty()) return emptyList()

        val corpus = buildString(utterance.length + 64) {
            append(utterance.lowercase(Locale.US))
            for (a in alts) append(' ').append(a.lowercase(Locale.US))
        }
        val words = corpus.split(Regex("[^a-z0-9]+")).filter { it.length >= 3 }.toSet()
        if (words.isEmpty()) return emptyList()

        val scored = ArrayList<Triple<String, String, Int>>(8)
        for ((label, pkg) in labels) {
            var score = 0
            if (corpus.contains(label)) {
                score = 100 + label.length
            } else {
                for (w in words) {
                    if (label == w) score += 80
                    else if (label.startsWith(w) || w.startsWith(label) && label.length >= 3) score += 45
                    else if (label.contains(w)) score += 25
                }
            }
            if (score >= 45) scored.add(Triple(label, pkg, score))
        }
        if (scored.isEmpty()) return emptyList()
        scored.sortByDescending { it.third }
        val out = ArrayList<Pair<String, String>>(minOf(maxCount, scored.size))
        val seenPkg = HashSet<String>(maxCount * 2)
        for ((lbl, pkg, _) in scored) {
            if (seenPkg.add(pkg)) {
                out.add(lbl to pkg)
                if (out.size >= maxCount) break
            }
        }
        return out
    }
}
