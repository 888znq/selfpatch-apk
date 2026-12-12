package com.selfpatch.app.fastvoice

import android.content.Context

object TwoStepCommands {

    fun fetchAll(ctx: Context): List<TwoStepItem> =
        TwoStepCatalog.fetchAll(ctx)

    fun buildVoiceIndex(ctx: Context): TwoStepVoiceIndex =
        TwoStepVoiceMatcher.buildVoiceIndex(ctx)

    fun matchTemplateO1(index: TwoStepVoiceIndex, words: List<String>, startIdx: Int): OpcodeIrEngine.TemplateMatch? =
        TwoStepVoiceMatcher.matchTemplateO1(index, words, startIdx)

    fun matchMultiStepTailO1(index: TwoStepVoiceIndex, words: List<String>, startIdx: Int): MultiStepVoiceMatch? =
        TwoStepVoiceMatcher.matchMultiStepTailO1(index, words, startIdx)

    fun isMultiStepPrefix(index: TwoStepVoiceIndex, phrase: String): Boolean =
        TwoStepVoiceMatcher.isMultiStepPrefix(index, phrase)

    fun matchTailO1(index: TwoStepVoiceIndex, words: List<String>, startIdx: Int, isPartial: Boolean): TwoStepVoiceMatch? =
        TwoStepVoiceMatcher.matchTailO1(index, words, startIdx, isPartial)

    fun tokenizeSpoken(raw: String): List<String> =
        TwoStepVoiceMatcher.tokenizeSpoken(raw)

    fun normalizeSpoken(raw: String): String =
        TwoStepVoiceMatcher.normalizeSpoken(raw)

    fun execute(ctx: Context, item: TwoStepItem, turnOnOrOpen: Boolean): TwoStepResult =
        TwoStepExecutors.execute(ctx, item, turnOnOrOpen)

    fun isShizukuReady(): Boolean =
        ShizukuShell.isReady()

    fun warmShizuku(): Boolean =
        ShizukuShell.warm()
}