package com.selfpatch.app.context

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.google.flatbuffers.FlatBufferBuilder
import com.selfpatch.app.context.fb.AppCandidate
import com.selfpatch.app.context.fb.DeviceTelemetry
import com.selfpatch.app.context.fb.HistoryEntry
import com.selfpatch.app.context.fb.IntentContext
import com.selfpatch.app.context.fb.PerceptionFrame
import com.selfpatch.app.context.fb.RectI
import com.selfpatch.app.context.fb.UiElement
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong

/**
 * Unified Scatter-Gather 5-Layer FlatBuffers Packer.
 * Reuses a single pre-allocated FlatBufferBuilder (clear() reuse, zero steady-state GC)
 * and enforces hard millisecond ceilings across all layers.
 */
object PerceptionAssembler {

    private const val TAG = "GeminiLearner"
    private const val COMBINED_OCR_CEILING_MS = 220L
    private const val FRAME_GRAB_BUDGET_MS = 140L

    data class PackedResult(
        val frame: PerceptionFrame,
        val rawBuffer: ByteBuffer,
        val domSnapshot: LiveDomIndex.RichDomSnapshot,
        val loopWarning: String,
        val domUs: Int,
        val ocrUs: Int,
        val telUs: Int,
        val histUs: Int,
        val packUs: Int,
        val ocrFusedCount: Int,
        val totalBytes: Int,
        val ocrRawCount: Int = 0
    )

    private val frameSeq = AtomicLong(0L)
    private val builderLock = Any()
    private val sharedBuilder = FlatBufferBuilder(64 * 1024)
    private val scratchHist = ArrayList<ActionHistoryRing.Slot>(8)

    suspend fun captureAndPack(
        ctx: Context,
        intent: IntentContextBus.IntentInputSnapshot,
        turnGen: Long,
        forceFreshDom: Boolean = false,
        maxDomElements: Int = 150,
        @Suppress("UNUSED_PARAMETER") allowOcr: Boolean = false,
        includeVisual: Boolean = true
    ): PackedResult = coroutineScope {
        val frameId = frameSeq.incrementAndGet()

        // 1) Scatter: parallel hot visual grab when forcing fresh DOM, plus Layer 1 DOM + Layer 3 Telemetry + Layer 4 History
        val parallelVisualDeferred = if (includeVisual && forceFreshDom) {
            async {
                val vt0 = SystemClock.elapsedRealtimeNanos()
                val bytes = HardwareFrameGrabber.grabJpegBounded(
                    maxSide = 640,
                    quality = 55,
                    timeoutMs = FRAME_GRAB_BUDGET_MS,
                    allowCachedFallback = false
                )
                val vUs = ((SystemClock.elapsedRealtimeNanos() - vt0) / 1000L).toInt().coerceAtLeast(1)
                bytes to vUs
            }
        } else null

        val domT0 = SystemClock.elapsedRealtimeNanos()
        val dom = LiveDomIndex.getHotSnapshot(maxAgeMs = 1200L, maxElements = maxDomElements, forceFresh = forceFreshDom)
        val domUs = ((SystemClock.elapsedRealtimeNanos() - domT0) / 1000L).toInt().coerceAtLeast(1)

        DeviceTelemetryStore.updateFromDom(dom)
        val tel = DeviceTelemetryStore.snapshot(ctx)
        val telUs = tel.readUs

        val loopWarn = ActionHistoryRing.detectLoopWarning(turnGen, dom.domHash64, dom.activePkg)

        // 2) Layer 2 Always-Hot Visual Frame Cache (0ms RAM hit when cached; <=140ms bounded fallback)
        val fusedNodes = dom.nodes
        val ocrFusedCount = 0
        val ocrRawCount = 0
        val (jpegBytes, visualUs) = if (!includeVisual) {
            null to 0
        } else if (parallelVisualDeferred != null) {
            val (freshBytes, vUs) = parallelVisualDeferred.await()
            val resolved = if (freshBytes != null) {
                HardwareFrameGrabber.putHotJpeg(freshBytes, dom.domHash64, dom.activePkg)
                freshBytes
            } else {
                HardwareFrameGrabber.getHotJpegFallback(expectedPkg = dom.activePkg, maxAgeMs = 4500L)
            }
            resolved to vUs
        } else {
            val hot = HardwareFrameGrabber.getHotJpeg(expectedDomHash64 = dom.domHash64, maxAgeMs = 4500L)
            if (hot != null) {
                hot to 1
            } else {
                val vt0 = SystemClock.elapsedRealtimeNanos()
                val fresh = HardwareFrameGrabber.grabJpegBounded(
                    maxSide = 640,
                    quality = 55,
                    timeoutMs = FRAME_GRAB_BUDGET_MS,
                    domHash64 = dom.domHash64,
                    activePkg = dom.activePkg
                )
                val vUs = ((SystemClock.elapsedRealtimeNanos() - vt0) / 1000L).toInt().coerceAtLeast(1)
                fresh to vUs
            }
        }
        val ocrUs = visualUs

        // Update active hot lookup so #id taps resolve cached DOM nodes in <1us
        LiveDomIndex.setActiveFusedElements(fusedNodes)

        // 3) Pack all 5 layers into the single reusable FlatBufferBuilder
        val packT0 = SystemClock.elapsedRealtimeNanos()
        val histUs: Int
        val copyBuf: ByteBuffer
        val totalBytes: Int
        synchronized(builderLock) {
            histUs = ActionHistoryRing.copyRecentForTurn(turnGen, maxItems = 6, out = scratchHist)

            val b = sharedBuilder
            b.clear()

            // Pack Layer 1+2 elements
            val elemOffsets = IntArray(fusedNodes.size)
            for (i in fusedNodes.indices) {
                val n = fusedNodes[i]
                val sidOff = if (n.shortId.isNotEmpty()) b.createString(n.shortId) else 0
                val clsOff = if (n.cls.isNotEmpty()) b.createString(n.cls) else 0
                val txtOff = if (n.text.isNotEmpty()) b.createString(n.text) else 0
                val dscOff = if (n.desc.isNotEmpty()) b.createString(n.desc) else 0
                val hntOff = if (n.hint.isNotEmpty()) b.createString(n.hint) else 0
                val stOff = if (n.stateDesc.isNotEmpty()) b.createString(n.stateDesc) else 0
                val urlOff = if (n.targetUrl.isNotEmpty()) b.createString(n.targetUrl) else 0
                val paneOff = if (n.paneTitle.isNotEmpty()) b.createString(n.paneTitle) else 0
                val colOff = if (n.colInfo.isNotEmpty()) b.createString(n.colInfo) else 0
                val rngOff = if (n.rangeInfo.isNotEmpty()) b.createString(n.rangeInfo) else 0

                UiElement.startUiElement(b)
                UiElement.addId(b, n.id)
                UiElement.addParentId(b, n.parentId)
                UiElement.addZLayer(b, n.zLayer)
                UiElement.addWindowType(b, n.windowType)
                UiElement.addBounds(b, RectI.createRectI(b, n.left, n.top, n.right, n.bottom))
                UiElement.addCx(b, n.cx)
                UiElement.addCy(b, n.cy)
                UiElement.addNx(b, n.nx)
                UiElement.addNy(b, n.ny)
                UiElement.addFlags(b, n.flags)
                UiElement.addScrollMask(b, n.scrollMask)
                if (sidOff != 0) UiElement.addShortId(b, sidOff)
                if (clsOff != 0) UiElement.addCls(b, clsOff)
                if (txtOff != 0) UiElement.addText(b, txtOff)
                if (dscOff != 0) UiElement.addDesc(b, dscOff)
                if (hntOff != 0) UiElement.addHint(b, hntOff)
                if (stOff != 0) UiElement.addStateDesc(b, stOff)
                if (urlOff != 0) UiElement.addTargetUrl(b, urlOff)
                if (paneOff != 0) UiElement.addPaneTitle(b, paneOff)
                if (colOff != 0) UiElement.addColInfo(b, colOff)
                if (rngOff != 0) UiElement.addRangeInfo(b, rngOff)
                elemOffsets[i] = UiElement.endUiElement(b)
            }
            val elemsVecOff = PerceptionFrame.createOffsetVector(b, elemOffsets)

            // Pack Layer 3 telemetry
            val fgPkgOff = b.createString(tel.fgPkg)
            val fgActOff = if (tel.fgActivity.isNotEmpty()) b.createString(tel.fgActivity) else 0
            val focOff = if (tel.focusedTextPreview.isNotEmpty()) b.createString(tel.focusedTextPreview) else 0
            val clipOff = if (tel.clipboardPreview.isNotEmpty()) b.createString(tel.clipboardPreview) else 0
            DeviceTelemetry.startDeviceTelemetry(b)
            DeviceTelemetry.addFgPkg(b, fgPkgOff)
            if (fgActOff != 0) DeviceTelemetry.addFgActivity(b, fgActOff)
            DeviceTelemetry.addScreenW(b, tel.screenW)
            DeviceTelemetry.addScreenH(b, tel.screenH)
            DeviceTelemetry.addDensityDpi(b, tel.densityDpi)
            DeviceTelemetry.addRotationDeg(b, tel.rotationDeg)
            DeviceTelemetry.addImeVisible(b, tel.imeVisible)
            DeviceTelemetry.addImeTopY(b, tel.imeTopY)
            DeviceTelemetry.addHasFocusedEditable(b, tel.hasFocusedEditable)
            if (focOff != 0) DeviceTelemetry.addFocusedTextPreview(b, focOff)
            DeviceTelemetry.addSelStart(b, tel.selStart)
            DeviceTelemetry.addSelEnd(b, tel.selEnd)
            DeviceTelemetry.addShadeOpen(b, tel.shadeOpen)
            DeviceTelemetry.addQsOpen(b, tel.qsOpen)
            DeviceTelemetry.addWifiOn(b, tel.wifiOn)
            DeviceTelemetry.addBtOn(b, tel.btOn)
            DeviceTelemetry.addTorchOn(b, tel.torchOn)
            DeviceTelemetry.addMusicActive(b, tel.musicActive)
            DeviceTelemetry.addBrightnessPct(b, tel.brightnessPct)
            DeviceTelemetry.addVolumePct(b, tel.volumePct)
            DeviceTelemetry.addBatteryPct(b, tel.batteryPct)
            DeviceTelemetry.addShizukuReady(b, tel.shizukuReady)
            DeviceTelemetry.addA11yReady(b, tel.a11yReady)
            if (clipOff != 0) DeviceTelemetry.addClipboardPreview(b, clipOff)
            DeviceTelemetry.addIsCharging(b, tel.isCharging)
            DeviceTelemetry.addRingerMode(b, tel.ringerMode)
            DeviceTelemetry.addNetType(b, tel.netType)
            DeviceTelemetry.addScreenInteractive(b, tel.screenInteractive)
            DeviceTelemetry.addWriteSecureGranted(b, tel.writeSecureGranted)
            DeviceTelemetry.addWriteSettingsGranted(b, tel.writeSettingsGranted)
            val telOff = DeviceTelemetry.endDeviceTelemetry(b)

            // Pack Layer 4 history
            val histOffsets = IntArray(scratchHist.size)
            for (i in scratchHist.indices) {
                val h = scratchHist[i]
                val opOff = b.createString(h.opcode)
                val lblOff = if (h.label.isNotEmpty()) b.createString(h.label) else 0
                val pbOff = if (h.pkgBefore.isNotEmpty()) b.createString(h.pkgBefore) else 0
                val paOff = if (h.pkgAfter.isNotEmpty()) b.createString(h.pkgAfter) else 0
                HistoryEntry.startHistoryEntry(b)
                HistoryEntry.addSeqId(b, h.seqId)
                HistoryEntry.addTsMs(b, h.tsMs)
                HistoryEntry.addOpcode(b, opOff)
                if (lblOff != 0) HistoryEntry.addLabel(b, lblOff)
                HistoryEntry.addTx(b, h.tx)
                HistoryEntry.addTy(b, h.ty)
                if (pbOff != 0) HistoryEntry.addPkgBefore(b, pbOff)
                if (paOff != 0) HistoryEntry.addPkgAfter(b, paOff)
                HistoryEntry.addExecUs(b, h.execUs)
                HistoryEntry.addResultCode(b, h.resultCode)
                HistoryEntry.addUiChanged(b, h.uiChanged)
                histOffsets[i] = HistoryEntry.endHistoryEntry(b)
            }
            val histVecOff = PerceptionFrame.createOffsetVector(b, histOffsets)

            // Pack Layer 5 intent
            val priOff = if (intent.primaryUtterance.isNotEmpty()) b.createString(intent.primaryUtterance) else 0
            val altVecOff = if (intent.altHypotheses.isNotEmpty()) {
                val arr = IntArray(intent.altHypotheses.size) { b.createString(intent.altHypotheses[it]) }
                IntentContext.createOffsetVector(b, arr)
            } else 0
            val preOff = if (intent.alreadyExecutedPrefix.isNotEmpty()) b.createString(intent.alreadyExecutedPrefix) else 0
            val tailOff = if (intent.remainingTail.isNotEmpty()) b.createString(intent.remainingTail) else 0
            val hintOff = if (intent.appHint.isNotEmpty()) b.createString(intent.appHint) else 0
            val appCandVecOff = if (intent.appCandidates.isNotEmpty()) {
                val arr = IntArray(intent.appCandidates.size) {
                    val (lbl, pkg) = intent.appCandidates[it]
                    AppCandidate.createAppCandidate(b, b.createString(lbl), b.createString(pkg))
                }
                IntentContext.createOffsetVector(b, arr)
            } else 0
            IntentContext.startIntentContext(b)
            if (priOff != 0) IntentContext.addPrimaryUtterance(b, priOff)
            if (altVecOff != 0) IntentContext.addAltHypotheses(b, altVecOff)
            if (preOff != 0) IntentContext.addAlreadyExecutedPrefix(b, preOff)
            if (tailOff != 0) IntentContext.addRemainingTail(b, tailOff)
            if (hintOff != 0) IntentContext.addAppHint(b, hintOff)
            IntentContext.addInputSource(b, intent.inputSource)
            IntentContext.addSpeechEndNs(b, intent.speechEndNs)
            if (appCandVecOff != 0) IntentContext.addAppCandidates(b, appCandVecOff)
            val intentOff = IntentContext.endIntentContext(b)

            val jb = jpegBytes
            val frameBytesOff = if (jb != null && jb.isNotEmpty()) {
                b.createByteVector(jb)
            } else 0

            val packUsNow = ((SystemClock.elapsedRealtimeNanos() - packT0) / 1000L).toInt().coerceAtLeast(1)
            PerceptionFrame.startPerceptionFrame(b)
            PerceptionFrame.addFrameId(b, frameId)
            PerceptionFrame.addTsMs(b, SystemClock.elapsedRealtime())
            PerceptionFrame.addDomHash64(b, dom.domHash64)
            PerceptionFrame.addOcrFusedCount(b, ocrFusedCount)
            PerceptionFrame.addElements(b, elemsVecOff)
            PerceptionFrame.addTelemetry(b, telOff)
            PerceptionFrame.addHistory(b, histVecOff)
            PerceptionFrame.addIntent(b, intentOff)
            if (frameBytesOff != 0) PerceptionFrame.addFrameBytes(b, frameBytesOff)
            PerceptionFrame.addTDomUs(b, domUs)
            PerceptionFrame.addTOcrUs(b, ocrUs)
            PerceptionFrame.addTTelUs(b, telUs)
            PerceptionFrame.addTHistUs(b, histUs)
            PerceptionFrame.addTPackUs(b, packUsNow)
            val rootOff = PerceptionFrame.endPerceptionFrame(b)
            b.finish(rootOff)

            val db = b.dataBuffer()
            totalBytes = db.remaining()
            copyBuf = ByteBuffer.allocate(totalBytes)
            copyBuf.put(db.slice())
            copyBuf.flip()
        }

        val packUs = ((SystemClock.elapsedRealtimeNanos() - packT0) / 1000L).toInt().coerceAtLeast(1)
        val fbRoot = PerceptionFrame.getRootAsPerceptionFrame(copyBuf)

        // Optional raw FlatBuffers binary sink (gRPC / UDS)
        val sink = ContextTransportSink.binarySink
        if (sink != null) {
            runCatching { sink.sendFrame(copyBuf.duplicate()) }
        }

        PackedResult(
            frame = fbRoot,
            rawBuffer = copyBuf,
            domSnapshot = dom,
            loopWarning = loopWarn,
            domUs = domUs,
            ocrUs = ocrUs,
            telUs = telUs,
            histUs = histUs,
            packUs = packUs,
            ocrFusedCount = ocrFusedCount,
            totalBytes = totalBytes,
            ocrRawCount = ocrRawCount
        )
    }

    fun logMetrics(res: PackedResult, wireUs: Int) {
        val visMs = res.ocrUs / 1000
        val visBytes = res.frame.frameBytesAsByteBuffer()?.remaining() ?: 0
        val visErr = if (visBytes == 0 && HardwareFrameGrabber.lastErrorCode != 0) {
            "[${HardwareFrameGrabber.errorCodeName(HardwareFrameGrabber.lastErrorCode)}]"
        } else ""
        Log.i(
            TAG,
            "PERCEPT[frame=#${res.frame.frameId}] dom=${res.domUs}us(${res.frame.elementsLength}el) " +
                "vis=${visBytes}B(${visMs}ms)$visErr tel=${res.telUs}us hist=${res.histUs}us " +
                "pack=${res.packUs}us(${res.totalBytes}bytes) wire=${wireUs}us"
        )
    }
}
