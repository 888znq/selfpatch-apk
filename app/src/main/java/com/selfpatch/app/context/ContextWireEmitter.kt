package com.selfpatch.app.context

import android.os.SystemClock
import com.selfpatch.app.context.fb.AppCandidate
import com.selfpatch.app.context.fb.DeviceTelemetry
import com.selfpatch.app.context.fb.HistoryEntry
import com.selfpatch.app.context.fb.IntentContext
import com.selfpatch.app.context.fb.PerceptionFrame
import com.selfpatch.app.context.fb.UiElement
import com.selfpatch.app.context.fb.UiFlags
import com.selfpatch.app.fastvoice.MacroStep
import com.selfpatch.app.fastvoice.OpcodeIrEngine

/**
 * Zero-Copy FlatBuffers -> Dense Gemini Opcode IR Emitter.
 * Walks PerceptionFrame binary buffers directly with reusable flyweight cursor objects
 * and a reusable StringBuilder (zero intermediate List/JSONObject allocations).
 */
object ContextWireEmitter {

    private val lock = Any()
    private val sb = StringBuilder(4096)
    private val elCursor = UiElement()
    private val telCursor = DeviceTelemetry()
    private val histCursor = HistoryEntry()
    private val intentCursor = IntentContext()
    private val appCursor = AppCandidate()

    data class EmittedPacket(
        val text: String,
        val wireUs: Int
    )

    fun emitToOpcodeIr(
        fb: PerceptionFrame,
        preSteps: List<MacroStep>,
        gen: Long,
        loopWarning: String = "",
        maxNodes: Int = 130
    ): EmittedPacket {
        val t0 = SystemClock.elapsedRealtimeNanos()
        val outStr = synchronized(lock) {
            sb.setLength(0)
            if (gen >= 0L) sb.append("G:").append(gen).append(' ')

            val ic = fb.intent(intentCursor)
            val primary = ic?.primaryUtterance.orEmpty()
            sb.append("U:\"").append(primary.replace('"', '\'').take(480)).append('"')

            // Layer 5: Top STT alternatives, already-executed prefix, and app hint
            if (ic != null) {
                if (ic.altHypothesesLength > 0) {
                    sb.append(" ALT:")
                    for (i in 0 until ic.altHypothesesLength) {
                        if (i > 0) sb.append('|')
                        sb.append(ic.altHypotheses(i).replace('|', ' ').take(48))
                    }
                }
                if (ic.alreadyExecutedPrefix.isNotEmpty()) {
                    sb.append(" PRE:\"").append(ic.alreadyExecutedPrefix.replace('"', '\'').take(48)).append('"')
                }
                if (ic.appHint.isNotEmpty()) {
                    sb.append(" HINT:").append(ic.appHint.replace(' ', '_').take(32))
                }
            }

            val tel = fb.telemetry(telCursor)
            sb.append(" FG:").append(tel?.fgPkg?.ifBlank { "unknown" } ?: "unknown")
            if (tel != null && tel.fgActivity.isNotEmpty()) {
                sb.append(" ACT:").append(tel.fgActivity.replace(' ', '_').take(32))
            }
            if (preSteps.isNotEmpty()) {
                sb.append(" DONE:").append(preSteps.joinToString(">") { it.summary() })
            }

            // Layer 3: Compact zero-polling hardware & window telemetry
            if (tel != null) {
                sb.append("\nTEL:")
                    .append("scr=").append(tel.screenW).append('x').append(tel.screenH)
                if (tel.rotationDeg != 0) sb.append(" rot=").append(tel.rotationDeg)
                if (tel.imeVisible) sb.append(" ime=1@").append(tel.imeTopY)
                if (tel.hasFocusedEditable) {
                    sb.append(" ed=1")
                    if (tel.focusedTextPreview.isNotEmpty()) {
                        sb.append(" foc=\"").append(tel.focusedTextPreview.replace('"', '\'').take(36)).append('"')
                    }
                }
                if (tel.shadeOpen) sb.append(" shade=1")
                if (tel.qsOpen) sb.append(" qs=1")
                if (tel.screenW > tel.screenH) sb.append(" ori=L")
                sb.append(" w=").append(if (tel.wifiOn) 1 else 0)
                    .append(" bt=").append(if (tel.btOn) 1 else 0)
                    .append(" fl=").append(if (tel.torchOn) 1 else 0)
                    .append(" mus=").append(if (tel.musicActive) 1 else 0)
                    .append(" vol=").append(tel.volumePct)
                    .append(" br=").append(tel.brightnessPct)
                    .append(" bat=").append(tel.batteryPct)
                if (tel.isCharging) sb.append(" chg=1")
                sb.append(" net=").append(
                    when (tel.netType) {
                        DeviceTelemetryStore.NET_WIFI -> 'W'
                        DeviceTelemetryStore.NET_CELL -> 'C'
                        else -> '0'
                    }
                )
                if (tel.ringerMode == 0) sb.append(" rng=S")
                else if (tel.ringerMode == 1) sb.append(" rng=V")
                if (tel.clipboardPreview.isNotEmpty()) {
                    sb.append(" clip=\"").append(tel.clipboardPreview.replace('"', '\'').take(32)).append('"')
                }
            }

            // Layer 5: Relevant installed app candidates matched to this utterance
            if (ic != null && ic.appCandidatesLength > 0) {
                sb.append("\nAPPS:")
                for (i in 0 until ic.appCandidatesLength) {
                    val ac = ic.appCandidates(appCursor, i) ?: continue
                    if (i > 0) sb.append(';')
                    sb.append(ac.label).append('=').append(ac.pkg)
                }
            }

            // Layer 4: Recent action history & anti-loop warning
            val hLen = fb.historyLength
            if (hLen > 0) {
                sb.append("\nHIST:")
                for (i in 0 until hLen) {
                    val h = fb.history(histCursor, i) ?: continue
                    if (i > 0) sb.append(';')
                    sb.append(h.opcode).append(':')
                    sb.append(
                        when (h.resultCode) {
                            ActionHistoryRing.RES_OK -> if (h.uiChanged) "okΔ" else "ok"
                            ActionHistoryRing.RES_NO_UI_DELTA -> "noΔ"
                            else -> "err"
                        }
                    )
                }
            }
            if (loopWarning.isNotEmpty()) {
                sb.append("\nWARN:").append(loopWarning)
            }

            // Layer 1 full Hot-Cache DOM nodes (labeled action/editable targets first, then scrollable/text)
            sb.append("\nD:")
            val nodeBudget = maxOf(maxNodes, 125)
            val totalEls = fb.elementsLength
            var emitted = 0
            // Pass 1a: Labeled editable & clickable targets (Send, Search, Keypad, Menu icons)
            for (i in 0 until totalEls) {
                if (emitted >= nodeBudget) break
                val el = fb.elements(elCursor, i) ?: continue
                val f = el.flags
                val primaryAct = (f and (UiFlags.EDITABLE or UiFlags.CLICKABLE)) != 0
                if (!primaryAct) continue
                if (el.text.isEmpty() && el.desc.isEmpty() && el.shortId.isEmpty()) continue
                appendElement(sb, el, emitted > 0)
                emitted++
            }
            // Pass 1b: Remaining scrollable / unlabeled interactive nodes
            if (emitted < nodeBudget) {
                for (i in 0 until totalEls) {
                    if (emitted >= nodeBudget) break
                    val el = fb.elements(elCursor, i) ?: continue
                    val f = el.flags
                    val primaryAct = (f and (UiFlags.EDITABLE or UiFlags.CLICKABLE)) != 0
                    val already = primaryAct && (el.text.isNotEmpty() || el.desc.isNotEmpty() || el.shortId.isNotEmpty())
                    if (already) continue
                    val interactive = (f and (UiFlags.EDITABLE or UiFlags.CLICKABLE or UiFlags.SCROLLABLE)) != 0
                    if (!interactive) continue
                    appendElement(sb, el, emitted > 0)
                    emitted++
                }
            }
            // Pass 2: Remaining informative text nodes if budget allows
            if (emitted < nodeBudget) {
                for (i in 0 until totalEls) {
                    if (emitted >= nodeBudget) break
                    val el = fb.elements(elCursor, i) ?: continue
                    val f = el.flags
                    val interactive = (f and (UiFlags.EDITABLE or UiFlags.CLICKABLE or UiFlags.SCROLLABLE)) != 0
                    if (interactive) continue
                    if (el.text.isEmpty() && el.desc.isEmpty()) continue
                    appendElement(sb, el, emitted > 0)
                    emitted++
                }
            }

            // Full readable screen strip (R:) for reasoning (headings, messages, prices, results, errors)
            var readN = 0
            val seenRead = HashSet<String>(32)
            for (pass in 0..1) {
                if (readN >= 28) break
                for (i in 0 until totalEls) {
                    if (readN >= 28) break
                    val el = fb.elements(elCursor, i) ?: continue
                    val f = el.flags
                    val isClickable = (f and UiFlags.CLICKABLE) != 0
                    if (pass == 0 && isClickable) continue
                    if (pass == 1 && !isClickable) continue
                    val raw = el.text.ifBlank { el.desc }.trim()
                    if (raw.length < 2) continue
                    val clean = raw.replace(';', ' ').replace('\n', ' ').take(56)
                    if (!seenRead.add(clean.lowercase())) continue
                    if (readN == 0) sb.append("\nR:") else sb.append(';')
                    sb.append(clean)
                    readN++
                }
            }

            sb.toString()
        }
        val wireUs = ((SystemClock.elapsedRealtimeNanos() - t0) / 1000L).toInt().coerceAtLeast(1)
        return EmittedPacket(outStr, wireUs)
    }

    private fun appendElement(sb: StringBuilder, el: UiElement, needSep: Boolean) {
        if (needSep) sb.append(';')
        val f = el.flags
        val tag = when {
            (f and UiFlags.OCR_VIRTUAL) != 0 -> 'O'
            (f and UiFlags.EDITABLE) != 0 -> 'E'
            (f and UiFlags.CLICKABLE) != 0 -> 'C'
            (f and UiFlags.SCROLLABLE) != 0 -> 'S'
            else -> 'T'
        }
        val sid = el.shortId.replace(';', ' ').take(18)
        sb.append(el.id).append(tag).append(':').append(sid)
        val extra = el.text.ifBlank { el.desc }
        if (extra.isNotEmpty() && !extra.equals(el.shortId, ignoreCase = true)) {
            sb.append('(').append(extra.replace(';', ' ').replace(')', ' ').take(34)).append(')')
        }
        if (el.text.isNotEmpty() && el.desc.isNotEmpty() &&
            !el.desc.equals(el.text, ignoreCase = true) && !el.desc.equals(el.shortId, ignoreCase = true)
        ) {
            sb.append("[d=").append(el.desc.replace(';', ' ').take(22)).append(']')
        }
        if (el.hint.isNotEmpty() && !el.hint.equals(extra, ignoreCase = true)) {
            sb.append("[h=").append(el.hint.replace(';', ' ').take(20)).append(']')
        }
        if (el.stateDesc.isNotEmpty()) sb.append("[st=").append(el.stateDesc.replace(';', ' ').take(16)).append(']')
        if ((f and UiFlags.CHECKED) != 0) sb.append("[chk]")
        if ((f and UiFlags.SELECTED) != 0) sb.append("[sel]")
        if ((f and UiFlags.FOCUSED) != 0) sb.append("[foc]")
        if ((f and UiFlags.ENABLED) == 0 && (f and (UiFlags.CLICKABLE or UiFlags.EDITABLE)) != 0) sb.append("[dis]")
        if (el.rangeInfo.isNotEmpty()) sb.append("[rng=").append(el.rangeInfo).append(']')
        if (el.paneTitle.isNotEmpty() && !el.paneTitle.equals(el.shortId, ignoreCase = true)) {
            sb.append("[p=").append(el.paneTitle.replace(';', ' ').take(14)).append(']')
        }
        if (el.targetUrl.isNotEmpty()) sb.append("[u=").append(el.targetUrl.replace(';', ' ').take(36)).append(']')
        if (tag != 'T') sb.append('@').append(el.cx).append(',').append(el.cy)
    }
}
