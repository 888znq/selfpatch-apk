package com.selfpatch.app.vani

import android.accessibilityservice.AccessibilityService
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.view.Display
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.Executors
import kotlin.coroutines.resume

/** Opens URLs and web searches straight through Intents, skipping the browser's address bar entirely. */
object IntentBypass {
    const val CHROME = "com.android.chrome"

    private fun normalize(url: String) = url.trim().let { if (it.startsWith("http://") || it.startsWith("https://")) it else "https://$it" }

    fun openUrl(ctx: Context, url: String, preferredPackage: String? = null): Boolean {
        val target = normalize(url)
        return try {
            val i = Intent(Intent.ACTION_VIEW, Uri.parse(target)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (!preferredPackage.isNullOrBlank()) i.setPackage(preferredPackage)
            ctx.startActivity(i)
            true
        } catch (e: ActivityNotFoundException) {
            // preferred browser missing: retry with the system default
            if (!preferredPackage.isNullOrBlank()) openUrl(ctx, target, null) else false
        } catch (e: Exception) {
            false
        }
    }

    /** Web search in Chrome (falls back to the default browser when Chrome is missing). */
    fun searchWeb(ctx: Context, query: String, preferredPackage: String? = null): Boolean =
        openUrl(ctx, "https://www.google.com/search?q=" + Uri.encode(query), preferredPackage ?: CHROME)
}

/** Clipboard helper used when ACTION_SET_TEXT is refused by a field. The text is never logged. */
object ClipboardPaste {
    fun copy(ctx: Context, text: String): Boolean = try {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("extos_input", text)) != null
    } catch (e: Exception) {
        false
    }
}

/** Screenshot capture (Android 11+) and JPEG encoding for the look_screen visual fallback. */
object ScreenShot {
    private val executor = Executors.newSingleThreadExecutor()

    suspend fun capture(service: AccessibilityService): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return suspendCancellableCoroutine { c ->
            try {
                service.takeScreenshot(Display.DEFAULT_DISPLAY, executor, object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        val bmp = try {
                            Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)?.copy(Bitmap.Config.ARGB_8888, false)
                        } catch (e: Exception) {
                            null
                        } finally {
                            runCatching { result.hardwareBuffer.close() }
                        }
                        if (c.isActive) c.resume(bmp)
                    }

                    override fun onFailure(errorCode: Int) {
                        if (c.isActive) c.resume(null)
                    }
                })
            } catch (e: Exception) {
                if (c.isActive) c.resume(null)
            }
        }
    }

    /** Downscaled JPEG (base64, no wrap) for sending the screen to a vision model. */
    fun jpegBase64(bmp: Bitmap, maxSide: Int = 768, quality: Int = 60): String {
        val k = maxSide.toFloat() / maxOf(bmp.width, bmp.height)
        val small = if (k < 1f) Bitmap.createScaledBitmap(bmp, (bmp.width * k).toInt(), (bmp.height * k).toInt(), true) else bmp
        val bo = java.io.ByteArrayOutputStream()
        small.compress(Bitmap.CompressFormat.JPEG, quality, bo)
        return android.util.Base64.encodeToString(bo.toByteArray(), android.util.Base64.NO_WRAP)
    }
}
