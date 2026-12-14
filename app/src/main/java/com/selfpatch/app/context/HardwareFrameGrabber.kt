package com.selfpatch.app.context

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Display
import com.selfpatch.app.MyAccessibilityService
import com.selfpatch.app.fastvoice.FastAccessibilityActuator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

/**
 * LAYER 2A: Zero-Prompt Always-Hot Hardware Screenshot Cache (API 30+ Accessibility takeScreenshot).
 * Keeps the latest compressed screen frame hot in RAM on background transitions (0ms turn hit)
 * without preempting local voice/execution threads.
 */
object HardwareFrameGrabber {

    private const val TAG = "HotCache"
    private const val OS_MIN_INTERVAL_MS = 1050L
    private const val BG_MIN_INTERVAL_MS = 1150L
    private const val BG_SAME_HASH_TTL_MS = 3500L
    private const val ERR_INTERVAL_SHORT = 3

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

    data class HotVisualFrame(
        val jpegBytes: ByteArray,
        val domHash64: Long,
        val activePkg: String,
        val capturedAtMs: Long
    )

    private val grabExec = Executors.newSingleThreadExecutor { r ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT)
            r.run()
        }, "HwFrameGrab").apply {
            priority = Thread.NORM_PRIORITY
            isDaemon = true
        }
    }

    private val jpegOutLock = Any()
    private val reusableJpegOut = ByteArrayOutputStream(48 * 1024)
    private val hotFrameRef = AtomicReference<HotVisualFrame?>(null)
    private val bgGrabInFlight = AtomicBoolean(false)
    private val bgGrabDeferredRef = AtomicReference<CompletableDeferred<ByteArray?>?>(null)
    @Volatile private var lastOsShotUptimeMs = 0L
    @Volatile private var lastBgCaptureMs = 0L
    @Volatile private var lastBgHash64 = 0L
    @Volatile var lastErrorCode: Int = 0
        private set

    fun errorCodeName(code: Int): String = when (code) {
        1 -> "INTERNAL_ERROR(1)"
        2 -> "NO_ACCESS(2)"
        3 -> "INTERVAL_SHORT(3)"
        4 -> "INVALID_DISPLAY(4)"
        5 -> "INVALID_WINDOW(5)"
        6 -> "SECURE_WINDOW(6)"
        else -> "CODE($code)"
    }

    fun getHotJpeg(expectedDomHash64: Long = 0L, maxAgeMs: Long = 4500L): ByteArray? {
        val hot = hotFrameRef.get() ?: return null
        val age = SystemClock.elapsedRealtime() - hot.capturedAtMs
        if (age !in 0L..maxAgeMs) return null
        if (expectedDomHash64 != 0L && hot.domHash64 != 0L && hot.domHash64 != expectedDomHash64) return null
        return hot.jpegBytes
    }

    fun getHotJpegFallback(expectedPkg: String = "", maxAgeMs: Long = 4500L): ByteArray? {
        val hot = hotFrameRef.get() ?: return null
        val age = SystemClock.elapsedRealtime() - hot.capturedAtMs
        if (age !in 0L..maxAgeMs) return null
        if (expectedPkg.isNotBlank() && hot.activePkg.isNotBlank() && hot.activePkg != expectedPkg && age > 1200L) {
            return null
        }
        return hot.jpegBytes
    }

    fun putHotJpeg(jpegBytes: ByteArray, domHash64: Long, activePkg: String) {
        if (jpegBytes.isEmpty()) return
        val now = SystemClock.elapsedRealtime()
        hotFrameRef.set(HotVisualFrame(jpegBytes, domHash64, activePkg, now))
        lastBgCaptureMs = now
        if (domHash64 != 0L) lastBgHash64 = domHash64
    }

    fun refreshHotFrameAsync(domHash64: Long, activePkg: String, force: Boolean = false) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        if (!DeviceTelemetryStore.screenInteractive || FastAccessibilityActuator.isBatchRunning) return
        val svc = MyAccessibilityService.instance ?: return
        val nowUp = SystemClock.uptimeMillis()
        val now = SystemClock.elapsedRealtime()
        if (lastOsShotUptimeMs != 0L && (nowUp - lastOsShotUptimeMs) in 0L until OS_MIN_INTERVAL_MS) return
        if (!force) {
            if (now - lastBgCaptureMs < BG_MIN_INTERVAL_MS) return
            if (domHash64 != 0L && domHash64 == lastBgHash64 && (now - lastBgCaptureMs) < BG_SAME_HASH_TTL_MS) return
        }
        if (!bgGrabInFlight.compareAndSet(false, true)) return
        val inflight = CompletableDeferred<ByteArray?>()
        bgGrabDeferredRef.set(inflight)
        lastBgCaptureMs = now
        lastOsShotUptimeMs = nowUp
        runCatching {
            svc.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                grabExec,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        var outBmp: Bitmap? = null
                        var capturedJpeg: ByteArray? = null
                        try {
                            val hw = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                            val sw = try {
                                hw?.copy(Bitmap.Config.ARGB_8888, false)
                            } finally {
                                hw?.let { if (!it.isRecycled) it.recycle() }
                            }
                            if (sw != null) {
                                val maxSide = 640
                                val origW = sw.width.coerceAtLeast(1)
                                val origH = sw.height.coerceAtLeast(1)
                                val scale = maxSide.toFloat() / maxOf(origW, origH)
                                val bmp = if (scale < 0.99f) {
                                    Bitmap.createScaledBitmap(
                                        sw,
                                        (origW * scale).toInt().coerceAtLeast(1),
                                        (origH * scale).toInt().coerceAtLeast(1),
                                        true
                                    ).also { sw.recycle() }
                                } else sw
                                outBmp = bmp
                                val jpeg = synchronized(jpegOutLock) {
                                    reusableJpegOut.reset()
                                    bmp.compress(Bitmap.CompressFormat.JPEG, 55, reusableJpegOut)
                                    reusableJpegOut.toByteArray()
                                }
                                if (jpeg.isNotEmpty()) {
                                    lastErrorCode = 0
                                    capturedJpeg = jpeg
                                    putHotJpeg(jpeg, domHash64, activePkg)
                                }
                            } else {
                                Log.w(TAG, "HOT-VIS bg wrapHardwareBuffer null pkg=$activePkg")
                            }
                        } catch (err: Throwable) {
                            Log.w(TAG, "HOT-VIS bg capture err: ${err.message}")
                        } finally {
                            outBmp?.let { if (!it.isRecycled) it.recycle() }
                            runCatching { result.hardwareBuffer.close() }
                            inflight.complete(capturedJpeg)
                            bgGrabDeferredRef.compareAndSet(inflight, null)
                            bgGrabInFlight.set(false)
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        lastErrorCode = errorCode
                        Log.w(TAG, "HOT-VIS bg takeScreenshot failed: ${errorCodeName(errorCode)} pkg=$activePkg")
                        inflight.complete(null)
                        bgGrabDeferredRef.compareAndSet(inflight, null)
                        bgGrabInFlight.set(false)
                    }
                }
            )
        }.onFailure { err ->
            Log.w(TAG, "HOT-VIS bg takeScreenshot threw: ${err.message}")
            inflight.complete(null)
            bgGrabDeferredRef.compareAndSet(inflight, null)
            bgGrabInFlight.set(false)
        }
    }

    suspend fun grabJpegBounded(
        maxSide: Int = 640,
        quality: Int = 55,
        timeoutMs: Long = 140L,
        domHash64: Long = 0L,
        activePkg: String = "",
        allowCachedFallback: Boolean = true
    ): ByteArray? {
        val inflight = bgGrabDeferredRef.get()
        if (inflight != null) {
            val joined = withTimeoutOrNull(minOf(timeoutMs, 110L)) { inflight.await() }
            if (joined != null && joined.isNotEmpty()) {
                if (domHash64 != 0L || activePkg.isNotEmpty()) {
                    putHotJpeg(joined, domHash64, activePkg)
                }
                return joined
            }
        }

        val nowUp = SystemClock.uptimeMillis()
        val lastUp = lastOsShotUptimeMs
        if (lastUp != 0L) {
            val sinceLast = nowUp - lastUp
            if (sinceLast in 0L until OS_MIN_INTERVAL_MS) {
                val remainMs = OS_MIN_INTERVAL_MS - sinceLast
                if (allowCachedFallback) {
                    getHotJpegFallback(expectedPkg = activePkg, maxAgeMs = 4500L)?.let { return it }
                }
                if (remainMs <= (timeoutMs - 45L).coerceAtLeast(0L)) {
                    delay(remainMs)
                } else {
                    lastErrorCode = ERR_INTERVAL_SHORT
                    Log.w(TAG, "HOT-VIS fg cooldown (${remainMs}ms left) skip OS takeScreenshot")
                    return null
                }
            }
        }

        val frame = grabBounded(maxSide = maxSide, timeoutMs = timeoutMs)
        if (frame == null) {
            return if (allowCachedFallback) {
                getHotJpegFallback(expectedPkg = activePkg, maxAgeMs = 4500L)
            } else null
        }
        return try {
            val bytes = compressJpeg(frame, maxSide = maxSide, quality = quality)
            if (bytes.isNotEmpty()) putHotJpeg(bytes, domHash64, activePkg)
            bytes
        } finally {
            frame.recycle()
        }
    }

    suspend fun grabBounded(maxSide: Int = 720, timeoutMs: Long = 60L): CapturedFrame? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val svc = MyAccessibilityService.instance ?: return null
        val t0 = SystemClock.elapsedRealtimeNanos()
        lastOsShotUptimeMs = SystemClock.uptimeMillis()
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
                                    val hw = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                                    val sw = try {
                                        hw?.copy(Bitmap.Config.ARGB_8888, false)
                                    } finally {
                                        hw?.let { if (!it.isRecycled) it.recycle() }
                                    }
                                    if (sw != null) {
                                        lastErrorCode = 0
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
                                    } else {
                                        Log.w(TAG, "HOT-VIS fg wrapHardwareBuffer null")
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
                                lastErrorCode = errorCode
                                Log.w(TAG, "HOT-VIS fg takeScreenshot failed: ${errorCodeName(errorCode)}")
                                if (cont.isActive) cont.resume(null)
                            }
                        }
                    )
                }.onFailure { err ->
                    Log.w(TAG, "HOT-VIS fg takeScreenshot threw: ${err.message}")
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
