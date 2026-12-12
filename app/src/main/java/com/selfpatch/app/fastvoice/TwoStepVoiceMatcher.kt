package com.selfpatch.app.fastvoice

import android.content.Context
import android.util.Log
import java.util.HashMap
import java.util.HashSet

internal object TwoStepVoiceMatcher {

    private const val TAG = "CommandRouter"

    fun buildVoiceIndex(ctx: Context): TwoStepVoiceIndex {
        val items = TwoStepCatalog.fetchAll(ctx)
        val map = HashMap<String, TwoStepVoiceMatch>(items.size * 12)

        fun putIfAbsent(phrase: String, item: TwoStepItem, onOrOpen: Boolean) {
            val key = phrase.trim()
            if (key.isNotEmpty() && !map.containsKey(key)) {
                map[key] = TwoStepVoiceMatch(item, onOrOpen, key)
            }
        }

        for (item in items) {
            val names = (listOf(normalizeSpoken(item.name)) + item.aliases).distinct().filter { it.length >= 2 }
            if (item.kind == TwoStepKind.ON_OFF) {
                for (n in names) {
                    putIfAbsent("$n on", item, true)
                    putIfAbsent("$n chalu", item, true)
                    putIfAbsent("turn on $n", item, true)
                    putIfAbsent("switch on $n", item, true)
                    putIfAbsent("enable $n", item, true)
                    putIfAbsent("$n off", item, false)
                    putIfAbsent("$n of", item, false)
                    putIfAbsent("$n band", item, false)
                    putIfAbsent("turn off $n", item, false)
                    putIfAbsent("switch off $n", item, false)
                    putIfAbsent("disable $n", item, false)
                }
            } else {
                for (n in names) {
                    putIfAbsent("open $n", item, true)
                    putIfAbsent("launch $n", item, true)
                    putIfAbsent("start $n", item, true)
                    putIfAbsent("$n open", item, true)
                    putIfAbsent("$n kholo", item, true)
                    putIfAbsent("close $n", item, false)
                    putIfAbsent("exit $n", item, false)
                    putIfAbsent("kill $n", item, false)
                    putIfAbsent("stop $n", item, false)
                    putIfAbsent("$n close", item, false)
                    putIfAbsent("$n exit", item, false)
                }
            }
        }

        // Natural fallback: "open flash" / "close wifi" maps to ON/OFF when no app claims it
        for (item in items) {
            if (item.kind != TwoStepKind.ON_OFF) continue
            val names = (listOf(normalizeSpoken(item.name)) + item.aliases).distinct().filter { it.length >= 2 }
            for (n in names) {
                putIfAbsent("open $n", item, true)
                putIfAbsent("start $n", item, true)
                putIfAbsent("close $n", item, false)
                putIfAbsent("stop $n", item, false)
            }
        }

        items.firstOrNull { it.id == "mute_media" }?.let { muteItem ->
            putIfAbsent("mute", muteItem, true)
            putIfAbsent("unmute", muteItem, false)
        }

        // Index ALL saved multi-step tasks, aliases, and parameterized `$1` Hot-Cache templates
        val savedCmds = CommandRegistry.snapshot().commands
        val multiMap = HashMap<String, CommandRecord>(savedCmds.size * 6)
        val prefixes = HashSet<String>(savedCmds.size * 8)
        val templates = ArrayList<OpcodeIrEngine.CompiledTemplate>()

        fun registerPrefixes(tokens: List<String>) {
            if (tokens.size < 2) return
            val sb = StringBuilder(32)
            for (i in 0 until tokens.size - 1) {
                if (i > 0) sb.append(' ')
                sb.append(tokens[i])
                prefixes.add(sb.toString())
            }
        }

        for (rec in savedCmds) {
            if (!rec.enabled) continue
            val isMacro = rec.preWarmedAction is ActionSpec.RecordedMacroAction
            for (rawPhrase in rec.allPhrases()) {
                if (rawPhrase.contains("$1")) {
                    val compiled = OpcodeIrEngine.compileTemplate(rec, rawPhrase)
                    if (compiled != null) {
                        templates.add(compiled)
                        val beforeSlot = compiled.tokens.takeWhile { it != "$1" && it != "$2" }
                        if (beforeSlot.size >= 2) {
                            registerPrefixes(beforeSlot)
                            prefixes.add(beforeSlot.joinToString(" "))
                        }
                    }
                    continue
                }
                val key = normalizeSpoken(rawPhrase)
                if (key.isEmpty()) continue
                if (isMacro || !map.containsKey(key)) {
                    multiMap.putIfAbsent(key, rec)
                    registerPrefixes(key.split(' ').filter { it.isNotEmpty() })
                }
            }
        }

        Log.i(TAG, "Compiled O(1) voice table: ${map.size} 2-step + ${multiMap.size} multi-step + ${templates.size} templates (${items.size} items, ${savedCmds.size} saved)")
        return TwoStepVoiceIndex(items, map, multiMap, prefixes, templates)
    }

    fun matchTemplateO1(
        index: TwoStepVoiceIndex,
        words: List<String>,
        startIdx: Int
    ): OpcodeIrEngine.TemplateMatch? =
        OpcodeIrEngine.matchTemplates(index.templates, words, startIdx)

    fun matchMultiStepTailO1(index: TwoStepVoiceIndex, words: List<String>, startIdx: Int): MultiStepVoiceMatch? {
        if (index.multiStepMap.isEmpty()) return null
        val end = words.size
        val avail = end - startIdx
        if (avail <= 0) return null

        val maxLen = minOf(10, avail)
        for (len in maxLen downTo 1) {
            val phrase = joinRange(words, end - len, end)
            index.multiStepMap[phrase]?.let { return MultiStepVoiceMatch(it, phrase) }
        }
        return null
    }

    fun isMultiStepPrefix(index: TwoStepVoiceIndex, phrase: String): Boolean =
        index.multiStepPrefixes.contains(phrase)

    fun matchTailO1(index: TwoStepVoiceIndex, words: List<String>, startIdx: Int, isPartial: Boolean): TwoStepVoiceMatch? {
        val end = words.size
        val avail = end - startIdx
        if (avail <= 0) return null

        val maxLen = minOf(4, avail)
        val minLen = if (isPartial) 2 else 1
        for (len in maxLen downTo minLen) {
            val phrase = joinRange(words, end - len, end)
            index.exactMap[phrase]?.let { return it }
        }
        return null
    }

    private fun joinRange(words: List<String>, from: Int, to: Int): String {
        if (to - from == 1) return words[from]
        val sb = StringBuilder(32)
        for (i in from until to) {
            if (i > from) sb.append(' ')
            sb.append(words[i])
        }
        return sb.toString()
    }

    fun tokenizeSpoken(raw: String): List<String> {
        val norm = normalizeSpoken(raw)
        if (norm.isEmpty()) return emptyList()
        return norm.split(' ').filter { it.isNotEmpty() }
    }

    fun normalizeSpoken(raw: String): String {
        val sb = StringBuilder(raw.length)
        var lastSpace = true
        for (ch in raw) {
            val c = ch.lowercaseChar()
            if ((c in 'a'..'z') || (c in '0'..'9')) {
                sb.append(c)
                lastSpace = false
            } else if (!lastSpace) {
                sb.append(' ')
                lastSpace = true
            }
        }
        return sb.toString().trim()
    }
}