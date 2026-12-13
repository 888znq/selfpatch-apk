package com.selfpatch.app.context.fb

import com.google.flatbuffers.FlatBufferBuilder
import com.google.flatbuffers.Struct
import com.google.flatbuffers.Table
import java.nio.ByteBuffer
import java.nio.ByteOrder

object UiFlags {
    const val CLICKABLE = 1 shl 0
    const val LONG_CLICKABLE = 1 shl 1
    const val EDITABLE = 1 shl 2
    const val SCROLLABLE = 1 shl 3
    const val CHECKABLE = 1 shl 4
    const val CHECKED = 1 shl 5
    const val SELECTED = 1 shl 6
    const val FOCUSED = 1 shl 7
    const val ENABLED = 1 shl 8
    const val PASSWORD = 1 shl 9
    const val HEADING = 1 shl 10
    const val DISMISSABLE = 1 shl 11
    const val OCR_VIRTUAL = 1 shl 12

    const val SCROLL_UP = 1 shl 0
    const val SCROLL_DOWN = 1 shl 1
    const val SCROLL_LEFT = 1 shl 2
    const val SCROLL_RIGHT = 1 shl 3
}

class RectI : Struct() {
    fun init(i: Int, buf: ByteBuffer): RectI {
        __reset(i, buf)
        return this
    }

    val left: Int get() = bb.getInt(bb_pos)
    val top: Int get() = bb.getInt(bb_pos + 4)
    val right: Int get() = bb.getInt(bb_pos + 8)
    val bottom: Int get() = bb.getInt(bb_pos + 12)

    companion object {
        fun createRectI(builder: FlatBufferBuilder, left: Int, top: Int, right: Int, bottom: Int): Int {
            builder.prep(4, 16)
            builder.putInt(bottom)
            builder.putInt(right)
            builder.putInt(top)
            builder.putInt(left)
            return builder.offset()
        }
    }
}

class UiElement : Table() {
    fun init(i: Int, buf: ByteBuffer): UiElement {
        __reset(i, buf)
        return this
    }

    val id: Int get() { val o = __offset(4); return if (o != 0) bb.getShort(o + bb_pos).toInt() and 0xFFFF else 0 }
    val parentId: Int get() { val o = __offset(6); return if (o != 0) bb.getShort(o + bb_pos).toInt() and 0xFFFF else 0 }
    val zLayer: Int get() { val o = __offset(8); return if (o != 0) bb.getShort(o + bb_pos).toInt() else 0 }
    val windowType: Int get() { val o = __offset(10); return if (o != 0) bb.get(o + bb_pos).toInt() and 0xFF else 0 }
    fun bounds(obj: RectI): RectI? { val o = __offset(12); return if (o != 0) obj.init(o + bb_pos, bb) else null }
    val cx: Int get() { val o = __offset(14); return if (o != 0) bb.getShort(o + bb_pos).toInt() else 0 }
    val cy: Int get() { val o = __offset(16); return if (o != 0) bb.getShort(o + bb_pos).toInt() else 0 }
    val nx: Int get() { val o = __offset(18); return if (o != 0) bb.getShort(o + bb_pos).toInt() and 0xFFFF else 0 }
    val ny: Int get() { val o = __offset(20); return if (o != 0) bb.getShort(o + bb_pos).toInt() and 0xFFFF else 0 }
    val flags: Int get() { val o = __offset(22); return if (o != 0) bb.getInt(o + bb_pos) else 0 }
    val scrollMask: Int get() { val o = __offset(24); return if (o != 0) bb.get(o + bb_pos).toInt() and 0xFF else 0 }
    val shortId: String get() { val o = __offset(26); return if (o != 0) __string(o + bb_pos) ?: "" else "" }
    val cls: String get() { val o = __offset(28); return if (o != 0) __string(o + bb_pos) ?: "" else "" }
    val text: String get() { val o = __offset(30); return if (o != 0) __string(o + bb_pos) ?: "" else "" }
    val desc: String get() { val o = __offset(32); return if (o != 0) __string(o + bb_pos) ?: "" else "" }
    val hint: String get() { val o = __offset(34); return if (o != 0) __string(o + bb_pos) ?: "" else "" }
    val stateDesc: String get() { val o = __offset(36); return if (o != 0) __string(o + bb_pos) ?: "" else "" }
    val targetUrl: String get() { val o = __offset(38); return if (o != 0) __string(o + bb_pos) ?: "" else "" }
    val paneTitle: String get() { val o = __offset(40); return if (o != 0) __string(o + bb_pos) ?: "" else "" }
    val colInfo: String get() { val o = __offset(42); return if (o != 0) __string(o + bb_pos) ?: "" else "" }
    val rangeInfo: String get() { val o = __offset(44); return if (o != 0) __string(o + bb_pos) ?: "" else "" }

    companion object {
        fun startUiElement(builder: FlatBufferBuilder) = builder.startTable(21)
        fun addId(builder: FlatBufferBuilder, v: Int) = builder.addShort(0, v.toShort(), 0)
        fun addParentId(builder: FlatBufferBuilder, v: Int) = builder.addShort(1, v.toShort(), 0)
        fun addZLayer(builder: FlatBufferBuilder, v: Int) = builder.addShort(2, v.toShort(), 0)
        fun addWindowType(builder: FlatBufferBuilder, v: Int) = builder.addByte(3, v.toByte(), 0)
        fun addBounds(builder: FlatBufferBuilder, structOff: Int) = builder.addStruct(4, structOff, 0)
        fun addCx(builder: FlatBufferBuilder, v: Int) = builder.addShort(5, v.toShort(), 0)
        fun addCy(builder: FlatBufferBuilder, v: Int) = builder.addShort(6, v.toShort(), 0)
        fun addNx(builder: FlatBufferBuilder, v: Int) = builder.addShort(7, v.toShort(), 0)
        fun addNy(builder: FlatBufferBuilder, v: Int) = builder.addShort(8, v.toShort(), 0)
        fun addFlags(builder: FlatBufferBuilder, v: Int) = builder.addInt(9, v, 0)
        fun addScrollMask(builder: FlatBufferBuilder, v: Int) = builder.addByte(10, v.toByte(), 0)
        fun addShortId(builder: FlatBufferBuilder, off: Int) = builder.addOffset(11, off, 0)
        fun addCls(builder: FlatBufferBuilder, off: Int) = builder.addOffset(12, off, 0)
        fun addText(builder: FlatBufferBuilder, off: Int) = builder.addOffset(13, off, 0)
        fun addDesc(builder: FlatBufferBuilder, off: Int) = builder.addOffset(14, off, 0)
        fun addHint(builder: FlatBufferBuilder, off: Int) = builder.addOffset(15, off, 0)
        fun addStateDesc(builder: FlatBufferBuilder, off: Int) = builder.addOffset(16, off, 0)
        fun addTargetUrl(builder: FlatBufferBuilder, off: Int) = builder.addOffset(17, off, 0)
        fun addPaneTitle(builder: FlatBufferBuilder, off: Int) = builder.addOffset(18, off, 0)
        fun addColInfo(builder: FlatBufferBuilder, off: Int) = builder.addOffset(19, off, 0)
        fun addRangeInfo(builder: FlatBufferBuilder, off: Int) = builder.addOffset(20, off, 0)
        fun endUiElement(builder: FlatBufferBuilder): Int = builder.endTable()
    }
}

class DeviceTelemetry : Table() {
    fun init(i: Int, buf: ByteBuffer): DeviceTelemetry {
        __reset(i, buf)
        return this
    }

    val fgPkg: String get() { val o = __offset(4); return if (o != 0) __string(o + bb_pos) ?: "" else "" }
    val fgActivity: String get() { val o = __offset(6); return if (o != 0) __string(o + bb_pos) ?: "" else "" }
    val screenW: Int get() { val o = __offset(8); return if (o != 0) bb.getShort(o + bb_pos).toInt() and 0xFFFF else 0 }
    val screenH: Int get() { val o = __offset(10); return if (o != 0) bb.getShort(o + bb_pos).toInt() and 0xFFFF else 0 }
    val densityDpi: Int get() { val o = __offset(12); return if (o != 0) bb.getShort(o + bb_pos).toInt() and 0xFFFF else 0 }
    val rotationDeg: Int get() { val o = __offset(14); return if (o != 0) bb.getShort(o + bb_pos).toInt() and 0xFFFF else 0 }
    val imeVisible: Boolean get() { val o = __offset(16); return o != 0 && bb.get(o + bb_pos) != 0.toByte() }
    val imeTopY: Int get() { val o = __offset(18); return if (o != 0) bb.getShort(o + bb_pos).toInt() and 0xFFFF else 0 }
    val hasFocusedEditable: Boolean get() { val o = __offset(20); return o != 0 && bb.get(o + bb_pos) != 0.toByte() }
    val focusedTextPreview: String get() { val o = __offset(22); return if (o != 0) __string(o + bb_pos) ?: "" else "" }
    val selStart: Int get() { val o = __offset(24); return if (o != 0) bb.getInt(o + bb_pos) else -1 }
    val selEnd: Int get() { val o = __offset(26); return if (o != 0) bb.getInt(o + bb_pos) else -1 }
    val shadeOpen: Boolean get() { val o = __offset(28); return o != 0 && bb.get(o + bb_pos) != 0.toByte() }
    val qsOpen: Boolean get() { val o = __offset(30); return o != 0 && bb.get(o + bb_pos) != 0.toByte() }
    val wifiOn: Boolean get() { val o = __offset(32); return o != 0 && bb.get(o + bb_pos) != 0.toByte() }
    val btOn: Boolean get() { val o = __offset(34); return o != 0 && bb.get(o + bb_pos) != 0.toByte() }
    val torchOn: Boolean get() { val o = __offset(36); return o != 0 && bb.get(o + bb_pos) != 0.toByte() }
    val musicActive: Boolean get() { val o = __offset(38); return o != 0 && bb.get(o + bb_pos) != 0.toByte() }
    val brightnessPct: Int get() { val o = __offset(40); return if (o != 0) bb.get(o + bb_pos).toInt() and 0xFF else 0 }
    val volumePct: Int get() { val o = __offset(42); return if (o != 0) bb.get(o + bb_pos).toInt() and 0xFF else 0 }
    val batteryPct: Int get() { val o = __offset(44); return if (o != 0) bb.get(o + bb_pos).toInt() and 0xFF else 0 }
    val shizukuReady: Boolean get() { val o = __offset(46); return o != 0 && bb.get(o + bb_pos) != 0.toByte() }
    val a11yReady: Boolean get() { val o = __offset(48); return o != 0 && bb.get(o + bb_pos) != 0.toByte() }
    val clipboardPreview: String get() { val o = __offset(50); return if (o != 0) __string(o + bb_pos) ?: "" else "" }
    val isCharging: Boolean get() { val o = __offset(52); return o != 0 && bb.get(o + bb_pos) != 0.toByte() }
    val ringerMode: Int get() { val o = __offset(54); return if (o != 0) bb.get(o + bb_pos).toInt() and 0xFF else 2 }
    val netType: Int get() { val o = __offset(56); return if (o != 0) bb.get(o + bb_pos).toInt() and 0xFF else 0 }
    val screenInteractive: Boolean get() { val o = __offset(58); return o != 0 && bb.get(o + bb_pos) != 0.toByte() }
    val writeSecureGranted: Boolean get() { val o = __offset(60); return o != 0 && bb.get(o + bb_pos) != 0.toByte() }
    val writeSettingsGranted: Boolean get() { val o = __offset(62); return o != 0 && bb.get(o + bb_pos) != 0.toByte() }

    companion object {
        fun startDeviceTelemetry(builder: FlatBufferBuilder) = builder.startTable(30)
        fun addFgPkg(builder: FlatBufferBuilder, off: Int) = builder.addOffset(0, off, 0)
        fun addFgActivity(builder: FlatBufferBuilder, off: Int) = builder.addOffset(1, off, 0)
        fun addScreenW(builder: FlatBufferBuilder, v: Int) = builder.addShort(2, v.toShort(), 0)
        fun addScreenH(builder: FlatBufferBuilder, v: Int) = builder.addShort(3, v.toShort(), 0)
        fun addDensityDpi(builder: FlatBufferBuilder, v: Int) = builder.addShort(4, v.toShort(), 0)
        fun addRotationDeg(builder: FlatBufferBuilder, v: Int) = builder.addShort(5, v.toShort(), 0)
        fun addImeVisible(builder: FlatBufferBuilder, v: Boolean) = builder.addBoolean(6, v, false)
        fun addImeTopY(builder: FlatBufferBuilder, v: Int) = builder.addShort(7, v.toShort(), 0)
        fun addHasFocusedEditable(builder: FlatBufferBuilder, v: Boolean) = builder.addBoolean(8, v, false)
        fun addFocusedTextPreview(builder: FlatBufferBuilder, off: Int) = builder.addOffset(9, off, 0)
        fun addSelStart(builder: FlatBufferBuilder, v: Int) = builder.addInt(10, v, -1)
        fun addSelEnd(builder: FlatBufferBuilder, v: Int) = builder.addInt(11, v, -1)
        fun addShadeOpen(builder: FlatBufferBuilder, v: Boolean) = builder.addBoolean(12, v, false)
        fun addQsOpen(builder: FlatBufferBuilder, v: Boolean) = builder.addBoolean(13, v, false)
        fun addWifiOn(builder: FlatBufferBuilder, v: Boolean) = builder.addBoolean(14, v, false)
        fun addBtOn(builder: FlatBufferBuilder, v: Boolean) = builder.addBoolean(15, v, false)
        fun addTorchOn(builder: FlatBufferBuilder, v: Boolean) = builder.addBoolean(16, v, false)
        fun addMusicActive(builder: FlatBufferBuilder, v: Boolean) = builder.addBoolean(17, v, false)
        fun addBrightnessPct(builder: FlatBufferBuilder, v: Int) = builder.addByte(18, v.toByte(), 0)
        fun addVolumePct(builder: FlatBufferBuilder, v: Int) = builder.addByte(19, v.toByte(), 0)
        fun addBatteryPct(builder: FlatBufferBuilder, v: Int) = builder.addByte(20, v.toByte(), 0)
        fun addShizukuReady(builder: FlatBufferBuilder, v: Boolean) = builder.addBoolean(21, v, false)
        fun addA11yReady(builder: FlatBufferBuilder, v: Boolean) = builder.addBoolean(22, v, false)
        fun addClipboardPreview(builder: FlatBufferBuilder, off: Int) = builder.addOffset(23, off, 0)
        fun addIsCharging(builder: FlatBufferBuilder, v: Boolean) = builder.addBoolean(24, v, false)
        fun addRingerMode(builder: FlatBufferBuilder, v: Int) = builder.addByte(25, v.toByte(), 2)
        fun addNetType(builder: FlatBufferBuilder, v: Int) = builder.addByte(26, v.toByte(), 0)
        fun addScreenInteractive(builder: FlatBufferBuilder, v: Boolean) = builder.addBoolean(27, v, false)
        fun addWriteSecureGranted(builder: FlatBufferBuilder, v: Boolean) = builder.addBoolean(28, v, false)
        fun addWriteSettingsGranted(builder: FlatBufferBuilder, v: Boolean) = builder.addBoolean(29, v, false)
        fun endDeviceTelemetry(builder: FlatBufferBuilder): Int = builder.endTable()
    }
}

class HistoryEntry : Table() {
    fun init(i: Int, buf: ByteBuffer): HistoryEntry {
        __reset(i, buf)
        return this
    }

    val seqId: Int get() { val o = __offset(4); return if (o != 0) bb.getInt(o + bb_pos) else 0 }
    val tsMs: Long get() { val o = __offset(6); return if (o != 0) bb.getLong(o + bb_pos) else 0L }
    val opcode: String get() { val o = __offset(8); return if (o != 0) __string(o + bb_pos) ?: "" else "" }
    val label: String get() { val o = __offset(10); return if (o != 0) __string(o + bb_pos) ?: "" else "" }
    val tx: Int get() { val o = __offset(12); return if (o != 0) bb.getShort(o + bb_pos).toInt() else -1 }
    val ty: Int get() { val o = __offset(14); return if (o != 0) bb.getShort(o + bb_pos).toInt() else -1 }
    val pkgBefore: String get() { val o = __offset(16); return if (o != 0) __string(o + bb_pos) ?: "" else "" }
    val pkgAfter: String get() { val o = __offset(18); return if (o != 0) __string(o + bb_pos) ?: "" else "" }
    val execUs: Int get() { val o = __offset(20); return if (o != 0) bb.getInt(o + bb_pos) else 0 }
    val resultCode: Int get() { val o = __offset(22); return if (o != 0) bb.get(o + bb_pos).toInt() and 0xFF else 0 }
    val uiChanged: Boolean get() { val o = __offset(24); return o != 0 && bb.get(o + bb_pos) != 0.toByte() }

    companion object {
        fun startHistoryEntry(builder: FlatBufferBuilder) = builder.startTable(11)
        fun addSeqId(builder: FlatBufferBuilder, v: Int) = builder.addInt(0, v, 0)
        fun addTsMs(builder: FlatBufferBuilder, v: Long) = builder.addLong(1, v, 0L)
        fun addOpcode(builder: FlatBufferBuilder, off: Int) = builder.addOffset(2, off, 0)
        fun addLabel(builder: FlatBufferBuilder, off: Int) = builder.addOffset(3, off, 0)
        fun addTx(builder: FlatBufferBuilder, v: Int) = builder.addShort(4, v.toShort(), -1)
        fun addTy(builder: FlatBufferBuilder, v: Int) = builder.addShort(5, v.toShort(), -1)
        fun addPkgBefore(builder: FlatBufferBuilder, off: Int) = builder.addOffset(6, off, 0)
        fun addPkgAfter(builder: FlatBufferBuilder, off: Int) = builder.addOffset(7, off, 0)
        fun addExecUs(builder: FlatBufferBuilder, v: Int) = builder.addInt(8, v, 0)
        fun addResultCode(builder: FlatBufferBuilder, v: Int) = builder.addByte(9, v.toByte(), 0)
        fun addUiChanged(builder: FlatBufferBuilder, v: Boolean) = builder.addBoolean(10, v, false)
        fun endHistoryEntry(builder: FlatBufferBuilder): Int = builder.endTable()
    }
}

class AppCandidate : Table() {
    fun init(i: Int, buf: ByteBuffer): AppCandidate {
        __reset(i, buf)
        return this
    }

    val label: String get() { val o = __offset(4); return if (o != 0) __string(o + bb_pos) ?: "" else "" }
    val pkg: String get() { val o = __offset(6); return if (o != 0) __string(o + bb_pos) ?: "" else "" }

    companion object {
        fun createAppCandidate(builder: FlatBufferBuilder, labelOff: Int, pkgOff: Int): Int {
            builder.startTable(2)
            builder.addOffset(0, labelOff, 0)
            builder.addOffset(1, pkgOff, 0)
            return builder.endTable()
        }
    }
}

class IntentContext : Table() {
    fun init(i: Int, buf: ByteBuffer): IntentContext {
        __reset(i, buf)
        return this
    }

    val primaryUtterance: String get() { val o = __offset(4); return if (o != 0) __string(o + bb_pos) ?: "" else "" }
    val altHypothesesLength: Int get() { val o = __offset(6); return if (o != 0) __vector_len(o) else 0 }
    fun altHypotheses(j: Int): String { val o = __offset(6); return if (o != 0) __string(__vector(o) + j * 4) ?: "" else "" }
    val alreadyExecutedPrefix: String get() { val o = __offset(8); return if (o != 0) __string(o + bb_pos) ?: "" else "" }
    val remainingTail: String get() { val o = __offset(10); return if (o != 0) __string(o + bb_pos) ?: "" else "" }
    val appHint: String get() { val o = __offset(12); return if (o != 0) __string(o + bb_pos) ?: "" else "" }
    val inputSource: Int get() { val o = __offset(14); return if (o != 0) bb.get(o + bb_pos).toInt() and 0xFF else 0 }
    val speechEndNs: Long get() { val o = __offset(16); return if (o != 0) bb.getLong(o + bb_pos) else 0L }
    val appCandidatesLength: Int get() { val o = __offset(18); return if (o != 0) __vector_len(o) else 0 }
    fun appCandidates(obj: AppCandidate, j: Int): AppCandidate? {
        val o = __offset(18)
        return if (o != 0) obj.init(__indirect(__vector(o) + j * 4), bb) else null
    }

    companion object {
        fun createOffsetVector(builder: FlatBufferBuilder, offsets: IntArray, count: Int = offsets.size): Int {
            builder.startVector(4, count, 4)
            for (i in count - 1 downTo 0) builder.addOffset(offsets[i])
            return builder.endVector()
        }

        fun startIntentContext(builder: FlatBufferBuilder) = builder.startTable(8)
        fun addPrimaryUtterance(builder: FlatBufferBuilder, off: Int) = builder.addOffset(0, off, 0)
        fun addAltHypotheses(builder: FlatBufferBuilder, vecOff: Int) = builder.addOffset(1, vecOff, 0)
        fun addAlreadyExecutedPrefix(builder: FlatBufferBuilder, off: Int) = builder.addOffset(2, off, 0)
        fun addRemainingTail(builder: FlatBufferBuilder, off: Int) = builder.addOffset(3, off, 0)
        fun addAppHint(builder: FlatBufferBuilder, off: Int) = builder.addOffset(4, off, 0)
        fun addInputSource(builder: FlatBufferBuilder, v: Int) = builder.addByte(5, v.toByte(), 0)
        fun addSpeechEndNs(builder: FlatBufferBuilder, v: Long) = builder.addLong(6, v, 0L)
        fun addAppCandidates(builder: FlatBufferBuilder, vecOff: Int) = builder.addOffset(7, vecOff, 0)
        fun endIntentContext(builder: FlatBufferBuilder): Int = builder.endTable()
    }
}

class PerceptionFrame : Table() {
    fun init(i: Int, buf: ByteBuffer): PerceptionFrame {
        __reset(i, buf)
        return this
    }

    val frameId: Long get() { val o = __offset(4); return if (o != 0) bb.getLong(o + bb_pos) else 0L }
    val tsMs: Long get() { val o = __offset(6); return if (o != 0) bb.getLong(o + bb_pos) else 0L }
    val domHash64: Long get() { val o = __offset(8); return if (o != 0) bb.getLong(o + bb_pos) else 0L }
    val ocrFusedCount: Int get() { val o = __offset(10); return if (o != 0) bb.getShort(o + bb_pos).toInt() and 0xFFFF else 0 }
    val elementsLength: Int get() { val o = __offset(12); return if (o != 0) __vector_len(o) else 0 }
    fun elements(obj: UiElement, j: Int): UiElement? {
        val o = __offset(12)
        return if (o != 0) obj.init(__indirect(__vector(o) + j * 4), bb) else null
    }
    fun telemetry(obj: DeviceTelemetry): DeviceTelemetry? {
        val o = __offset(14)
        return if (o != 0) obj.init(__indirect(o + bb_pos), bb) else null
    }
    val historyLength: Int get() { val o = __offset(16); return if (o != 0) __vector_len(o) else 0 }
    fun history(obj: HistoryEntry, j: Int): HistoryEntry? {
        val o = __offset(16)
        return if (o != 0) obj.init(__indirect(__vector(o) + j * 4), bb) else null
    }
    fun intent(obj: IntentContext): IntentContext? {
        val o = __offset(18)
        return if (o != 0) obj.init(__indirect(o + bb_pos), bb) else null
    }
    val frameBytesLength: Int get() { val o = __offset(20); return if (o != 0) __vector_len(o) else 0 }
    fun frameBytesAsByteBuffer(): ByteBuffer? = __vector_as_bytebuffer(20, 1)
    val tDomUs: Int get() { val o = __offset(22); return if (o != 0) bb.getInt(o + bb_pos) else 0 }
    val tOcrUs: Int get() { val o = __offset(24); return if (o != 0) bb.getInt(o + bb_pos) else 0 }
    val tTelUs: Int get() { val o = __offset(26); return if (o != 0) bb.getInt(o + bb_pos) else 0 }
    val tHistUs: Int get() { val o = __offset(28); return if (o != 0) bb.getInt(o + bb_pos) else 0 }
    val tPackUs: Int get() { val o = __offset(30); return if (o != 0) bb.getInt(o + bb_pos) else 0 }

    companion object {
        fun getRootAsPerceptionFrame(buf: ByteBuffer, obj: PerceptionFrame = PerceptionFrame()): PerceptionFrame {
            buf.order(ByteOrder.LITTLE_ENDIAN)
            val rootPos = buf.getInt(buf.position()) + buf.position()
            return obj.init(rootPos, buf)
        }

        fun createOffsetVector(builder: FlatBufferBuilder, offsets: IntArray, count: Int = offsets.size): Int {
            builder.startVector(4, count, 4)
            for (i in count - 1 downTo 0) builder.addOffset(offsets[i])
            return builder.endVector()
        }

        fun startPerceptionFrame(builder: FlatBufferBuilder) = builder.startTable(14)
        fun addFrameId(builder: FlatBufferBuilder, v: Long) = builder.addLong(0, v, 0L)
        fun addTsMs(builder: FlatBufferBuilder, v: Long) = builder.addLong(1, v, 0L)
        fun addDomHash64(builder: FlatBufferBuilder, v: Long) = builder.addLong(2, v, 0L)
        fun addOcrFusedCount(builder: FlatBufferBuilder, v: Int) = builder.addShort(3, v.toShort(), 0)
        fun addElements(builder: FlatBufferBuilder, vecOff: Int) = builder.addOffset(4, vecOff, 0)
        fun addTelemetry(builder: FlatBufferBuilder, off: Int) = builder.addOffset(5, off, 0)
        fun addHistory(builder: FlatBufferBuilder, vecOff: Int) = builder.addOffset(6, vecOff, 0)
        fun addIntent(builder: FlatBufferBuilder, off: Int) = builder.addOffset(7, off, 0)
        fun addFrameBytes(builder: FlatBufferBuilder, vecOff: Int) = builder.addOffset(8, vecOff, 0)
        fun addTDomUs(builder: FlatBufferBuilder, v: Int) = builder.addInt(9, v, 0)
        fun addTOcrUs(builder: FlatBufferBuilder, v: Int) = builder.addInt(10, v, 0)
        fun addTTelUs(builder: FlatBufferBuilder, v: Int) = builder.addInt(11, v, 0)
        fun addTHistUs(builder: FlatBufferBuilder, v: Int) = builder.addInt(12, v, 0)
        fun addTPackUs(builder: FlatBufferBuilder, v: Int) = builder.addInt(13, v, 0)
        fun endPerceptionFrame(builder: FlatBufferBuilder): Int = builder.endTable()
    }
}
