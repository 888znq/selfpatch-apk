package com.selfpatch.app.context

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.view.Display
import com.selfpatch.app.MyAccessibilityService
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import kotlin.coroutines.resume

/**
 * LAYER 2A: Zero-Prompt Hardware Screenshot Engine (API 30+ Accessibility takeScreenshot).
 * Captures HardwareBuffer on a pinned URGENT_DISPLAY executor under strict millisecond budget.
 */
object HardwareFrameGrabber {

    data class CapturedFrame(
        val bitmap: Bitmap,
        val origW: Int,
        val origH: Int,
        val scaleX: Float,
        val scaleY: Float,
        val captureUs: Long
    ) {
        fun recycle() {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    private val grabExec = Executors.newSingleThreadExecutor { r ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
            r.run()
        }, "HwFrameGrab").apply {
            priority = Thread.MAX_PRIORITY
            isDaemon = true
        }
    }

    private val jpegOutLock = Any()
    private val reusableJpegOut = ByteArrayOutputStream(32 * 1024)

    suspend fun grabBounded(maxSide: Int = 720, timeoutMs: Long = 60L): CapturedFrame? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val svc = MyAccessibilityService.instance ?: return null
        val t0 = SystemClock.elapsedRealtimeNanos()
        return withTimeoutOrNull(timeoutMs.coerceIn(15L, 250L)) {
            suspendCancellableCoroutine { cont ->
                runCatching {
                    svc.takeScreenshot(
                        Display.DEFAULT_DISPLAY,
                        grabExec,
                        object : AccessibilityService.TakeScreenshotCallback {
                            override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                                var frame: CapturedFrame? = null
                                try {
                                    val sw = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                                        ?.copy(Bitmap.Config.ARGB_8888, false)
                                    if (sw != null) {
                                        val origW = sw.width.coerceAtLeast(1)
                                        val origH = sw.height.coerceAtLeast(1)
                                        val scale = maxSide.toFloat() / maxOf(origW, origH)
                                        val outBmp = if (scale < 0.99f) {
                                            val nw = (origW * scale).toInt().coerceAtLeast(1)
                                            val nh = (origH * scale).toInt().coerceAtLeast(1)
                                            Bitmap.createScaledBitmap(sw, nw, nh, false).also { sw.recycle() }
                                        } else {
                                            sw
                                        }
                                        val us = ((SystemClock.elapsedRealtimeNanos() - t0) / 1000L).coerceAtLeast(1L)
                                        frame = CapturedFrame(
                                            bitmap = outBmp,
                                            origW = origW,
                                            origH = origH,
                                            scaleX = origW.toFloat() / outBmp.width.coerceAtLeast(1),
                                            scaleY = origH.toFloat() / outBmp.height.coerceAtLeast(1),
                                            captureUs = us
                                        )
                                    }
                                } finally {
                                    runCatching { result.hardwareBuffer.close() }
                                }
                                if (cont.isActive) {
                                    cont.resume(frame)
                                } else {
                                    frame?.recycle()
                                }
                            }

                            override fun onFailure(errorCode: Int) {
                                if (cont.isActive) cont.resume(null)
                            }
                        }
                    )
                }.onFailure {
                    if (cont.isActive) cont.resume(null)
                }
            }
        }
    }

    fun compressJpeg(frame: CapturedFrame, maxSide: Int = 512, quality: Int = 45): ByteArray {
        val bmp = frame.bitmap
        val scale = maxSide.toFloat() / maxOf(bmp.width, bmp.height).coerceAtLeast(1)
        val target = if (scale < 0.98f) {
            Bitmap.createScaledBitmap(
                bmp,
                (bmp.width * scale).toInt().coerceAtLeast(1),
                (bmp.height * scale).toInt().coerceAtLeast(1),
                true
            )
        } else bmp
        return try {
            synchronized(jpegOutLock) {
                reusableJpegOut.reset()
                target.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(25, 85), reusableJpegOut)
                reusableJpegOut.toByteArray()
            }
        } finally {
            if (target !== bmp && !target.isRecycled) target.recycle()
        }
    }
}
