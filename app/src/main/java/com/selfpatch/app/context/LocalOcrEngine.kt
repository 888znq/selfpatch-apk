package com.selfpatch.app.context

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * LAYER 2B: 100% On-Device Bundled ML Kit OCR Engine (zero network round-trip).
 * Runs under a strict timeout ceiling so slow frames never stall the critical path.
 */
object LocalOcrEngine {

    data class OcrBox(
        val text: String,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val cx: Int,
        val cy: Int
    )

    private val warmed = AtomicBoolean(false)

    private val recognizer: TextRecognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    fun warmUpAsync() {
        if (!warmed.compareAndSet(false, true)) return
        Thread({
            runCatching {
                val bmp = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
                recognizer.process(InputImage.fromBitmap(bmp, 0))
                    .addOnCompleteListener { if (!bmp.isRecycled) bmp.recycle() }
            }
        }, "LocalOcrWarm").apply {
            isDaemon = true
            start()
        }
    }

    suspend fun recognizeBounded(
        frame: HardwareFrameGrabber.CapturedFrame,
        timeoutMs: Long = 90L
    ): List<OcrBox> {
        if (frame.bitmap.isRecycled) return emptyList()
        val img = InputImage.fromBitmap(frame.bitmap, 0)
        val sx = frame.scaleX
        val sy = frame.scaleY
        val w = frame.origW
        val h = frame.origH

        return withTimeoutOrNull(timeoutMs.coerceIn(20L, 300L)) {
            suspendCancellableCoroutine { cont ->
                recognizer.process(img)
                    .addOnSuccessListener { visionText ->
                        val out = ArrayList<OcrBox>(32)
                        for (block in visionText.textBlocks) {
                            for (line in block.lines) {
                                val txt = line.text.replace('\n', ' ').trim()
                                if (txt.isEmpty()) continue
                                val box = line.boundingBox ?: continue
                                val l = (box.left * sx).toInt().coerceIn(0, w - 1)
                                val t = (box.top * sy).toInt().coerceIn(0, h - 1)
                                val r = (box.right * sx).toInt().coerceIn(l + 1, w)
                                val b = (box.bottom * sy).toInt().coerceIn(t + 1, h)
                                out.add(
                                    OcrBox(
                                        text = txt.take(48),
                                        left = l,
                                        top = t,
                                        right = r,
                                        bottom = b,
                                        cx = (l + r) ushr 1,
                                        cy = (t + b) ushr 1
                                    )
                                )
                            }
                        }
                        if (cont.isActive) cont.resume(out)
                    }
                    .addOnFailureListener {
                        if (cont.isActive) cont.resume(emptyList())
                    }
                    .addOnCanceledListener {
                        if (cont.isActive) cont.resume(emptyList())
                    }
            }
        } ?: emptyList()
    }
}
