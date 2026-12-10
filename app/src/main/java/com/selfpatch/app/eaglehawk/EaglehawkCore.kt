package com.selfpatch.app.eaglehawk

import android.accessibilityservice.AccessibilityService
import com.selfpatch.app.cerberus.PrivacySafeZone
import com.selfpatch.app.condylostylus.CondylostylusOpCodes
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Task 4 (EAGLEHAWK): Sensory Core owning the lock-free ring buffer and
 * pre-compiled Tier-0 binary spell table for sub-40 ms direct execution.
 */
object EaglehawkCore {

    val ring = EaglehawkRingBuffer(capacityPow2 = 256)

    private val spellTable = ConcurrentHashMap<String, CondylostylusOpCodes.Frame>()

    init {
        preloadDefaultSpells()
    }

    private fun tier0Flags(boolTrue: Boolean): Byte {
        var f = CondylostylusOpCodes.FLAG_TIER0.toInt()
        if (boolTrue) f = f or CondylostylusOpCodes.FLAG_BOOL_TRUE.toInt()
        return f.toByte()
    }

    private fun preloadDefaultSpells() {
        val flashOn = CondylostylusOpCodes.Frame(CondylostylusOpCodes.OP_FLASH_SET, tier0Flags(true))
        val flashOff = CondylostylusOpCodes.Frame(CondylostylusOpCodes.OP_FLASH_SET, tier0Flags(false))

        listOf("on", "flash_on", "flash on", "torch on", "light on", "lumos").forEach { spellTable[it] = flashOn }
        listOf("off", "flash_off", "flash off", "torch off", "light off", "nox").forEach { spellTable[it] = flashOff }

        spellTable["wifi on"] = CondylostylusOpCodes.Frame(CondylostylusOpCodes.OP_WIFI_SET, tier0Flags(true))
        spellTable["wifi off"] = CondylostylusOpCodes.Frame(CondylostylusOpCodes.OP_WIFI_SET, tier0Flags(false))
        spellTable["bluetooth on"] = CondylostylusOpCodes.Frame(CondylostylusOpCodes.OP_BT_SET, tier0Flags(true))
        spellTable["bluetooth off"] = CondylostylusOpCodes.Frame(CondylostylusOpCodes.OP_BT_SET, tier0Flags(false))
        spellTable["airplane on"] = CondylostylusOpCodes.Frame(CondylostylusOpCodes.OP_AIRPLANE_SET, tier0Flags(true))
        spellTable["airplane off"] = CondylostylusOpCodes.Frame(CondylostylusOpCodes.OP_AIRPLANE_SET, tier0Flags(false))
        spellTable["data on"] = CondylostylusOpCodes.Frame(CondylostylusOpCodes.OP_DATA_SET, tier0Flags(true))
        spellTable["data off"] = CondylostylusOpCodes.Frame(CondylostylusOpCodes.OP_DATA_SET, tier0Flags(false))
        spellTable["dark mode on"] = CondylostylusOpCodes.Frame(CondylostylusOpCodes.OP_DARK_MODE_SET, tier0Flags(true))
        spellTable["dark mode off"] = CondylostylusOpCodes.Frame(CondylostylusOpCodes.OP_DARK_MODE_SET, tier0Flags(false))

        spellTable["home"] = CondylostylusOpCodes.Frame(
            CondylostylusOpCodes.OP_GLOBAL_ACTION,
            tier0Flags(false),
            arg1 = AccessibilityService.GLOBAL_ACTION_HOME,
        )
        spellTable["back"] = CondylostylusOpCodes.Frame(
            CondylostylusOpCodes.OP_GLOBAL_ACTION,
            tier0Flags(false),
            arg1 = AccessibilityService.GLOBAL_ACTION_BACK,
        )
        spellTable["recents"] = CondylostylusOpCodes.Frame(
            CondylostylusOpCodes.OP_GLOBAL_ACTION,
            tier0Flags(false),
            arg1 = AccessibilityService.GLOBAL_ACTION_RECENTS,
        )
        spellTable["screenshot"] = CondylostylusOpCodes.Frame(
            CondylostylusOpCodes.OP_GLOBAL_ACTION,
            tier0Flags(false),
            arg1 = AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT,
        )
    }

    fun registerSpell(phrase: String, frame: CondylostylusOpCodes.Frame) {
        spellTable[phrase.trim().lowercase(Locale.US)] = frame
    }

    fun matchTier0Spell(utterance: String): CondylostylusOpCodes.Frame? {
        val norm = utterance.trim().lowercase(Locale.US)
        val hit = spellTable[norm]
        if (hit != null) {
            ring.publish(EaglehawkRingBuffer.EV_TIER0_SPELL, 0, "spell=$norm op=${hit.opcode}")
        }
        return hit
    }

    fun ingestUiEvent(pkg: String, rawText: String) {
        if (PrivacySafeZone.isBlockedPackage(pkg)) {
            ring.publish(EaglehawkRingBuffer.EV_CERBERUS_ALERT, 0, "safezone_drop:$pkg")
            return
        }
        val clean = PrivacySafeZone.redactSensitiveText(rawText).take(180)
        ring.publish(EaglehawkRingBuffer.EV_UI_FOCUS, 1, "$pkg|$clean")
    }

    fun ingestVoiceTranscript(text: String) {
        val clean = PrivacySafeZone.redactSensitiveText(text).take(180)
        ring.publish(EaglehawkRingBuffer.EV_VOICE_TEXT, 1, clean)
    }

    fun recordActuation(ok: Boolean, latencyUs: Long, summary: String) {
        ring.publish(
            EaglehawkRingBuffer.EV_ACTUATION_RESULT,
            0,
            "ok=$ok us=$latencyUs res=${summary.take(140)}",
        )
    }

    fun buildBoundedSensoryContext(limit: Int = 12): String {
        val events = ring.snapshotRecent(limit)
        if (events.isEmpty()) return "SENSORY_BUFFER: EMPTY"
        val sb = StringBuilder(512)
        sb.append("SENSORY_BUFFER(latest=").append(events.size).append("):\n")
        for (ev in events) {
            sb.append('#').append(ev.seq)
                .append(" t=").append(ev.type.toInt())
                .append(" | ").append(ev.payload).append('\n')
        }
        return sb.toString()
    }

    fun spellCount(): Int = spellTable.size
}