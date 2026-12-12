package com.selfpatch.app.fastvoice

import android.content.Context
import java.util.HashMap
import java.util.HashSet

enum class TwoStepKind { ON_OFF, OPEN_CLOSE }
enum class TwoStepCategory { SETTING, PANEL, APP }

data class TwoStepItem(
    val id: String,
    val name: String,
    val subtitle: String,
    val kind: TwoStepKind,
    val category: TwoStepCategory,
    val pkgName: String = "",
    val aliases: List<String> = emptyList(),
    val readState: (Context) -> Boolean? = { null }
)

data class TwoStepResult(
    val ok: Boolean,
    val detail: String,
    val method: String,
    val latencyMs: Long
)

data class TwoStepVoiceMatch(
    val item: TwoStepItem,
    val turnOnOrOpen: Boolean,
    val matchedPhrase: String
)

data class MultiStepVoiceMatch(
    val record: CommandRecord,
    val matchedPhrase: String
)

data class TwoStepVoiceIndex(
    val items: List<TwoStepItem>,
    val exactMap: HashMap<String, TwoStepVoiceMatch>,
    val multiStepMap: HashMap<String, CommandRecord> = HashMap(),
    val multiStepPrefixes: HashSet<String> = HashSet(),
    val templates: List<OpcodeIrEngine.CompiledTemplate> = emptyList()
)