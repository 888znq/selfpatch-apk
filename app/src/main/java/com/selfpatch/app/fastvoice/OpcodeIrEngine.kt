package com.selfpatch.app.fastvoice

import android.util.Log
import java.util.Locale

/**
 * Option A + Option C Bare-Metal Core:
 * - Option A: Compiles voice + RAM Hot DOM into an ultra-dense 1-line text IR packet for Gemini 4 Live
 *   and decodes Gemini's single compact opcode string `x(c="O:...;T:9;I:...")` back into MacroSteps.
 * - Option C: Parameterized Hot-Cache Templates (`$1`, `$2` variable slots) with automatic
 *   generalization on save and <0.2ms in-RAM slot extraction + step materialization.
 */
object OpcodeIrEngine {

    private const val TAG = "CommandRouter"
    const val IR_MAX_NODES = 35

    data class ParsedOpcodeProgram(
        val steps: List<MacroStep>,
        val sawOpenApp: Boolean,
        val stoppedForFreshDom: Boolean,
        val isNoop: Boolean,
        val badTokens: Int = 0
    )

    data class CompiledTemplate(
        val record: CommandRecord,
        val pattern: String,
        val tokens: List<String>,
        val literalCount: Int
    )

    data class TemplateMatch(
        val record: CommandRecord,
        val pattern: String,
        val slotValues: Map<String, String>,
        val materializedSteps: List<MacroStep>
    )

    /**
     * Normalizes a trigger phrase while preserving `$1` / `$2` template slot placeholders.
     */
    fun normalizeTriggerPreservingSlots(raw: String): String {
        val parts = raw.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (parts.isEmpty()) return ""
        val out = ArrayList<String>(parts.size)
        for (p in parts) {
            if (p == "$1" || p == "$2") {
                out.add(p)
            } else {
                val n = TwoStepVoiceMatcher.normalizeSpoken(p)
                if (n.isNotEmpty()) out.addAll(n.split(' ').filter { it.isNotEmpty() })
            }
        }
        return out.joinToString(" ").trim()
    }

    /**
     * Option A Input Compiler: packs user utterance + foreground app + top compact DOM nodes into ~1 compact line.
     */
    fun compileInputPacket(
        spokenPhrase: String,
        preSteps: List<MacroStep>,
        dom: FastAccessibilityActuator.DomSnapshot,
        gen: Long = -1L
    ): String {
        val sb = StringBuilder(900)
        if (gen >= 0L) sb.append("G:").append(gen).append(' ')
        sb.append("U:\"").append(spokenPhrase.replace('"', '\'').take(480)).append("\" ")
        sb.append("FG:").append(dom.activePkg.ifBlank { "unknown" })
        if (preSteps.isNotEmpty()) {
            sb.append(" DONE:").append(preSteps.joinToString(">") { it.summary() })
        }
        sb.append("\nD:")
        // Ultra-compact D: max IR_MAX_NODES nodes, interactive first, original #ids preserved for T:id.
        val picked = ArrayList<FastAccessibilityActuator.DomElement>(IR_MAX_NODES)
        for (el in dom.elements) {
            if (picked.size >= IR_MAX_NODES) break
            if (el.editable || el.clickable || el.scrollable) picked.add(el)
        }
        if (picked.size < IR_MAX_NODES) {
            for (el in dom.elements) {
                if (picked.size >= IR_MAX_NODES) break
                val interactive = el.editable || el.clickable || el.scrollable
                if (!interactive && (el.text.isNotEmpty() || el.contentDesc.isNotEmpty())) picked.add(el)
            }
        }
        picked.sortBy { it.index }
        for ((i, el) in picked.withIndex()) {
            val tag = when {
                el.editable -> "E"
                el.clickable -> "C"
                el.scrollable -> "S"
                else -> "T"
            }
            if (i > 0) sb.append(';')
            sb.append(el.index).append(tag).append(':').append(el.shortCode.replace(';', ' ').take(14))
            val extra = el.text.ifBlank { el.contentDesc }
            if (extra.isNotEmpty() && !extra.equals(el.shortCode, ignoreCase = true)) {
                sb.append('(').append(extra.replace(';', ' ').replace(')', ' ').take(14)).append(')')
            }
            if (tag != "T") sb.append('@').append(el.cx).append(',').append(el.cy)
        }
        var readN = 0
        for (el in dom.elements) {
            if (readN >= 8) break
            if (el.clickable || el.text.isBlank()) continue
            if (readN == 0) sb.append("\nR:") else sb.append(';')
            sb.append(el.text.replace(';', ' ').replace('\n', ' ').take(24))
            readN++
        }
        val prefsWire = WorkflowPreferenceStore.wireLine()
        if (prefsWire.isNotEmpty()) {
            sb.append('\n').append(prefsWire)
        }
        return sb.toString()
    }

    /**
     * Option A Output Decoder: parses compact semicolon-delimited opcode string from single tool `x(c="...")`.
     * Grammar:
     *   O:<pkgOrLabel>      -> OpenApp
     *   T:<domId>           -> Tap Hot DOM element #domId (stops batch cleanly if preceded by O: so fresh DOM loads)
     *   C:<x>,<y>           -> ClickCoordinates(x, y)
     *   I:<text>            -> InputText(text, submit=true)
     *   I0:<text>           -> InputText(text, submit=false)
     *   U:<url>             -> SystemAction(OPEN_URL, target=url)
     *   M:<originToDest>    -> SystemAction(MAPS_ROUTE, target=...)
     *   Q:<app>|<query>     -> SystemAction(APP_SEARCH, target=app, value=query)
     *   S:<u|d|l|r>         -> Scroll(up/down/left/right)
     *   E:<textOrId>        -> ClickByTextOrId
     *   K:<OP>[|t[|v]]      -> SystemAction(op, target, value)
     *   B / H               -> Back / Home
     *   W:<ms>              -> Delay(ms)
     *   N                   -> No-op / ignore noise
     */
    fun parseOpcodeProgram(rawOps: String): ParsedOpcodeProgram {
        val trimmed = rawOps.trim()
        if (trimmed.isEmpty() || trimmed.equals("N", ignoreCase = true) || trimmed.equals("NOOP", ignoreCase = true)) {
            return ParsedOpcodeProgram(emptyList(), sawOpenApp = false, stoppedForFreshDom = false, isNoop = true)
        }

        val steps = ArrayList<MacroStep>(8)
        var sawOpenApp = false
        var stoppedForFreshDom = false
        var sawDirect = false
        var bad = 0

        // Strip leaked [FIN] markers and tolerate Gemini gluing opcodes with '|' or '>' (from PREFS) instead of ';'
        val cleaned = trimmed.replace(Regex("\\[FIN\\]", RegexOption.IGNORE_CASE), "")
        val normalized = cleaned
            .replace(Regex("\\|+(?=(?:O|T|C|I0|I|U|M|Q|S|E|K|W):)"), ";")
            .replace(Regex("\\s*>\\s*(?=(?:O|T|C|I0|I|U|M|Q|S|E|K|W):|[BHN](?:$|\\s|>|;))"), ";")
        val tokens = normalized.split(';').map { it.trim() }.filter { it.isNotEmpty() }
        for (tok in tokens) {
            val upper = tok.uppercase(Locale.US)
            when {
                upper == "N" || upper == "NOOP" -> continue
                upper == "B" || upper == "BACK" -> {
                    steps.add(MacroStep.Back)
                    sawDirect = false
                }
                upper == "H" || upper == "HOME" -> {
                    steps.add(MacroStep.Home)
                    sawDirect = false
                }
                upper.startsWith("O:") -> {
                    if (sawDirect) continue
                    val arg = tok.substring(2).trim()
                    if (arg.isNotEmpty()) {
                        val resolvedPkg = if (arg.contains('.')) {
                            arg
                        } else {
                            CommandRegistry.installedAppLabels[arg.lowercase(Locale.US)]
                                ?: CommandRegistry.installedAppLabels.entries
                                    .firstOrNull { it.key.contains(arg.lowercase(Locale.US)) }?.value
                                ?: ""
                        }
                        steps.add(MacroStep.OpenApp(packageName = resolvedPkg, appLabel = arg))
                        sawOpenApp = true
                    }
                }
                upper.startsWith("T:") -> {
                    val argT = tok.substring(2).trim().removePrefix("#")
                    val id = argT.toIntOrNull()
                    if (id == null) {
                        // Label tap works directly even after O:app in a single bare-metal burst
                        if (argT.isNotEmpty()) steps.add(MacroStep.ClickByTextOrId(text = argT)) else bad++
                    } else if (sawOpenApp) {
                        stoppedForFreshDom = true
                        break
                    } else {
                        val el = FastAccessibilityActuator.resolveDomElement(id)
                        if (el != null) steps.add(FastAccessibilityActuator.domElementToStep(el)) else bad++
                    }
                }
                upper.startsWith("C:") -> {
                    val xy = tok.substring(2).trim().split(',')
                    val x = xy.getOrNull(0)?.trim()?.toIntOrNull()
                    val y = xy.getOrNull(1)?.trim()?.toIntOrNull()
                    if (xy.size == 2 && x != null && y != null && x >= 0 && y >= 0) {
                        val healed = if (!sawOpenApp && x in 1..120) {
                            FastAccessibilityActuator.resolveDomElement(x)?.takeIf { el ->
                                kotlin.math.abs(el.cy - y) <= 25 && kotlin.math.abs(el.cx - x) >= 60
                            }
                        } else null
                        if (healed != null) {
                            Log.i(TAG, "HEAL C:$x,$y -> T:$x(${healed.shortCode})@${healed.cx},${healed.cy}")
                            steps.add(FastAccessibilityActuator.domElementToStep(healed))
                        } else {
                            steps.add(MacroStep.ClickCoordinates(x, y))
                        }
                    } else bad++
                }
                upper.startsWith("I0:") -> {
                    val text = tok.substring(3).trim()
                    if (text.isNotEmpty()) steps.add(MacroStep.InputText(text, submit = false))
                }
                upper.startsWith("I:") -> {
                    val text = tok.substring(2).trim()
                    if (text.isNotEmpty()) steps.add(MacroStep.InputText(text, submit = true))
                }
                upper.startsWith("U:") -> {
                    val rawU = tok.substring(2).trim()
                    if (rawU.isNotEmpty()) {
                        val pipeIdx = rawU.indexOf('|')
                        val url = if (pipeIdx > 0) rawU.substring(0, pipeIdx).trim() else rawU
                        val explicitPkg = if (pipeIdx > 0) rawU.substring(pipeIdx + 1).trim() else ""
                        if (url.isNotEmpty()) {
                            steps.add(MacroStep.SystemAction(SystemOp.OPEN_URL, target = url, value = explicitPkg))
                            sawDirect = true
                        }
                    }
                }
                upper.startsWith("M:") -> {
                    val q = tok.substring(2).trim()
                    if (q.isNotEmpty()) {
                        steps.add(MacroStep.SystemAction(SystemOp.MAPS_ROUTE, target = q))
                        sawDirect = true
                    }
                }
                upper.startsWith("Q:") -> {
                    val parts = tok.substring(2).split('|', limit = 2)
                    if (parts.size == 2) {
                        val app = parts[0].trim()
                        val q = parts[1].trim()
                        if (q.isNotEmpty()) {
                            steps.add(MacroStep.SystemAction(SystemOp.APP_SEARCH, target = app, value = q))
                            sawDirect = true
                        }
                    }
                }
                upper.startsWith("S:") -> {
                    val dirRaw = tok.substring(2).trim().lowercase(Locale.US)
                    val dir = when {
                        dirRaw.startsWith("u") -> "up"
                        dirRaw.startsWith("d") -> "down"
                        dirRaw.startsWith("l") -> "left"
                        dirRaw.startsWith("r") -> "right"
                        else -> "up"
                    }
                    steps.add(MacroStep.Scroll(dir))
                }
                upper.startsWith("E:") -> {
                    var q = tok.substring(2).trim()
                    var fx = -1
                    var fy = -1
                    val atIdx = q.lastIndexOf('@')
                    if (atIdx > 0) {
                        val xy = q.substring(atIdx + 1).trim().split(',')
                        val px = xy.getOrNull(0)?.trim()?.toIntOrNull()
                        val py = xy.getOrNull(1)?.trim()?.toIntOrNull()
                        if (xy.size == 2 && px != null && py != null && px >= 0 && py >= 0) {
                            fx = px
                            fy = py
                            q = q.substring(0, atIdx).trim()
                        }
                    }
                    if (q.isNotEmpty()) {
                        when {
                            q.contains(":id/") ->
                                steps.add(MacroStep.ClickByTextOrId(viewId = q, fallbackX = fx, fallbackY = fy))
                            q.contains('_') && !q.contains(' ') ->
                                steps.add(MacroStep.ClickByTextOrId(text = q, viewId = q, fallbackX = fx, fallbackY = fy))
                            else ->
                                steps.add(MacroStep.ClickByTextOrId(text = q, fallbackX = fx, fallbackY = fy))
                        }
                    } else if (fx >= 0 && fy >= 0) {
                        steps.add(MacroStep.ClickCoordinates(fx, fy))
                    }
                }
                upper.startsWith("W:") -> {
                    val ms = tok.substring(2).trim().toLongOrNull()
                    if (ms != null && ms > 0L) steps.add(MacroStep.Delay(ms.coerceIn(10L, 1500L)))
                }
                upper.startsWith("K:") -> {
                    val parts = tok.substring(2).split('|')
                    val op = SystemOp.fromString(parts[0].trim())
                    if (op != null) {
                        val target = parts.getOrNull(1)?.trim().orEmpty()
                        val value = parts.getOrNull(2)?.trim().orEmpty()
                        steps.add(MacroStep.SystemAction(op, target, value))
                    } else bad++
                }
                else -> bad++
            }
        }

        return ParsedOpcodeProgram(
            steps = steps,
            sawOpenApp = sawOpenApp,
            stoppedForFreshDom = stoppedForFreshDom,
            isNoop = false,
            badTokens = bad
        )
    }

    /**
     * Option C: Compiles a single template phrase containing `$1` (and optional `$2`) into tokens.
     */
    fun compileTemplate(record: CommandRecord, rawPattern: String): CompiledTemplate? {
        val norm = normalizeTriggerPreservingSlots(rawPattern)
        if (!norm.contains("$1")) return null
        val toks = norm.split(' ').filter { it.isNotEmpty() }
        val literals = toks.count { it != "$1" && it != "$2" }
        if (literals < 1) return null
        return CompiledTemplate(record, norm, toks, literals)
    }

    /**
     * Option C: <0.2ms in-RAM template matcher supporting `$1` and `$2` multi-word wildcards.
     */
    fun matchTemplates(
        templates: List<CompiledTemplate>,
        words: List<String>,
        startIdx: Int
    ): TemplateMatch? {
        if (templates.isEmpty()) return null
        val avail = words.size - startIdx
        if (avail < 2) return null

        val seg = if (startIdx == 0) words else words.subList(startIdx, words.size)
        var bestTpl: CompiledTemplate? = null
        var bestSlots: Map<String, String>? = null
        var bestSpecificity = -1

        for (tpl in templates) {
            val captured = matchTokenPattern(tpl.tokens, seg) ?: continue
            val spec = tpl.literalCount * 10 + tpl.tokens.size
            if (spec > bestSpecificity) {
                bestSpecificity = spec
                bestTpl = tpl
                bestSlots = captured
            }
        }

        val hit = bestTpl ?: return null
        val slots = bestSlots ?: return null
        val rawSteps = (hit.record.preWarmedAction as? ActionSpec.RecordedMacroAction)?.steps ?: return null
        val materialized = materializeSteps(rawSteps, slots)
        Log.i(TAG, "HOT-TEMPLATE MATCH '${hit.pattern}' slots=$slots -> ${materialized.size} step(s)")
        return TemplateMatch(hit.record, hit.pattern, slots, materialized)
    }

    private fun matchTokenPattern(pattern: List<String>, input: List<String>): Map<String, String>? {
        val slots = HashMap<String, String>(2)
        fun backtrack(pi: Int, ii: Int): Boolean {
            if (pi == pattern.size && ii == input.size) return true
            if (pi == pattern.size || ii > input.size) return false
            val pTok = pattern[pi]
            if (pTok == "$1" || pTok == "$2") {
                val minTake = 1
                val maxEnd = input.size - (pattern.size - pi - 1)
                if (ii + minTake > maxEnd) return false
                // Prefer matching earliest next literal anchor cleanly
                for (endIdx in (ii + minTake)..maxEnd) {
                    if (pi + 1 < pattern.size) {
                        val nextPat = pattern[pi + 1]
                        if (nextPat != "$1" && nextPat != "$2" && (endIdx >= input.size || input[endIdx] != nextPat)) {
                            continue
                        }
                    }
                    val captured = input.subList(ii, endIdx).joinToString(" ").trim()
                    if (captured.isEmpty()) continue
                    slots[pTok] = captured
                    if (backtrack(pi + 1, endIdx)) return true
                    slots.remove(pTok)
                }
                return false
            } else {
                if (ii >= input.size || input[ii] != pTok) return false
                return backtrack(pi + 1, ii + 1)
            }
        }
        return if (backtrack(0, 0)) slots else null
    }

    fun materializeSteps(steps: List<MacroStep>, slots: Map<String, String>): List<MacroStep> {
        fun sub(s: String): String {
            var out = s
            for ((k, v) in slots) {
                if (out.contains(k)) out = out.replace(k, v)
            }
            return out
        }
        return steps.map { st ->
            when (st) {
                is MacroStep.InputText -> st.copy(text = sub(st.text))
                is MacroStep.SystemAction -> st.copy(target = sub(st.target), value = sub(st.value))
                is MacroStep.ClickByTextOrId -> st.copy(text = sub(st.text))
                is MacroStep.OpenApp -> st.copy(appLabel = sub(st.appLabel))
                else -> st
            }
        }
    }

    /**
     * Option C Auto-Generalizer:
     * When saving a learned multi-step macro, detects any dynamic input/search/URL/route string
     * that also appears in the spoken trigger phrase and builds a reusable `$1` Hot-Cache template.
     * Example: "open maps search ranchi to chaibasa" -> template "open maps search $1" with step InputText("$1").
     */
    fun autoGeneralizeOnSave(triggerName: String, steps: List<MacroStep>): Pair<String, List<MacroStep>>? {
        val normTrigger = TwoStepVoiceMatcher.normalizeSpoken(triggerName)
        if (normTrigger.isBlank() || normTrigger.contains("$1")) return null

        // Find the longest dynamic payload string present in both a step and the spoken trigger phrase
        val dynamicCandidates = ArrayList<String>(4)
        for (st in steps) {
            when (st) {
                is MacroStep.InputText -> if (st.text.trim().length >= 3) dynamicCandidates.add(st.text.trim())
                is MacroStep.SystemAction -> when (st.op) {
                    SystemOp.MAPS_ROUTE, SystemOp.MAPS_SEARCH, SystemOp.OPEN_URL ->
                        if (st.target.trim().length >= 3) dynamicCandidates.add(st.target.trim())
                    SystemOp.APP_SEARCH ->
                        if (st.value.trim().length >= 3) dynamicCandidates.add(st.value.trim())
                    else -> {}
                }
                else -> {}
            }
        }

        val sortedCands = dynamicCandidates.distinct().sortedByDescending { it.length }
        for (rawVal in sortedCands) {
            val normVal = TwoStepVoiceMatcher.normalizeSpoken(rawVal)
            if (normVal.length < 3 || normVal == normTrigger) continue
            val regex = Regex("(^|\\s)${Regex.escape(normVal)}(\\s|$)")
            if (!regex.containsMatchIn(normTrigger)) continue

            val templatePhrase = normalizeTriggerPreservingSlots(
                regex.replaceFirst(normTrigger, "$1\$1$2")
            )
            val literalWords = templatePhrase.split(' ').count { it.isNotEmpty() && it != "$1" }
            if (literalWords < 2) continue

            val paramSteps = steps.map { st ->
                when (st) {
                    is MacroStep.InputText ->
                        if (TwoStepVoiceMatcher.normalizeSpoken(st.text) == normVal) st.copy(text = "$1") else st
                    is MacroStep.SystemAction -> when (st.op) {
                        SystemOp.MAPS_ROUTE, SystemOp.MAPS_SEARCH, SystemOp.OPEN_URL ->
                            if (TwoStepVoiceMatcher.normalizeSpoken(st.target) == normVal) st.copy(target = "$1") else st
                        SystemOp.APP_SEARCH ->
                            if (TwoStepVoiceMatcher.normalizeSpoken(st.value) == normVal) st.copy(value = "$1") else st
                        else -> st
                    }
                    else -> st
                }
            }
            return templatePhrase to paramSteps
        }
        return null
    }
}
