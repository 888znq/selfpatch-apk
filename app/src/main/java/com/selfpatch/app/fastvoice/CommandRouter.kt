package com.selfpatch.app.fastvoice

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import okhttp3.OkHttpClient
import okhttp3.Request
import com.selfpatch.app.MyAccessibilityService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Decoupled Instant Broadcast & Asynchronous Execution Queue.
 * Both 1-step DirectSystemActions and complex RecordedMacroActions dispatch immediately
 * at identical ~90-130ms latency without ever blocking the audio capture loop.
 */
object CommandRouter {

    private const val TAG = "CommandRouter"
    const val ACTION_COMMAND_DISPATCHED = "com.selfpatch.app.ACTION_COMMAND_DISPATCHED"

    private data class MacroJob(
        val triggerName: String,
        val steps: List<MacroStep>,
        val onDone: ((Boolean, String, Long) -> Unit)? = null
    )

    private val directExecutor = Executors.newSingleThreadExecutor { r ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            r.run()
        }, "DirectSystemExec").apply {
            priority = Thread.MAX_PRIORITY
            isDaemon = true
        }
    }

    private val macroScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val macroChannel = Channel<MacroJob>(Channel.BUFFERED)

    val totalDispatches = AtomicLong(0L)
    @Volatile var lastTrigger: String = "(none)"
        private set
    @Volatile var lastScore: Float = 0f
        private set
    @Volatile var lastDispatchMs: Long = 0L
        private set
    @Volatile var lastDirectExecMs: Long = 0L
        private set
    @Volatile var lastResultSummary: String = "idle"
        private set
    @Volatile var lastCompletedMacroSteps: List<MacroStep> = emptyList()
        private set

    init {
        macroScope.launch {
            for (job in macroChannel) {
                runMacroJob(job)
            }
        }
    }

    /**
     * Non-blocking instant dispatch called directly from the Hot Cache match path.
     * Returns immediately so the mic capture loop resets to listening with zero delay.
     */
    fun dispatch(
        context: Context,
        hit: CommandRegistry.MatchResult.Hit,
        embedding: FloatArray,
        utteranceEndNanos: Long
    ) {
        val appCtx = context.applicationContext
        val rec = hit.record
        val dispatchMs = ((SystemClock.elapsedRealtimeNanos() - utteranceEndNanos) / 1_000_000L).coerceAtLeast(1L)

        lastTrigger = rec.triggerName
        lastScore = hit.score
        lastDispatchMs = dispatchMs
        totalDispatches.incrementAndGet()

        // Fire internal high-priority dispatch broadcast immediately (zero UI/audio side-effects)
        runCatching {
            val bcast = Intent(ACTION_COMMAND_DISPATCHED).apply {
                setPackage(appCtx.packageName)
                putExtra("triggerName", rec.triggerName)
                putExtra("score", hit.score)
                putExtra("dispatchMs", dispatchMs)
            }
            appCtx.sendBroadcast(bcast)
        }

        CommandRegistry.recordHitAndMaybeAdapt(rec, embedding, hit.score, hit.inAdaptBand)
        Log.i(TAG, "DISPATCH '${rec.triggerName}' score=${"%.3f".format(hit.score)} latency=${dispatchMs}ms -> ${rec.preWarmedAction.compactLabel()}")

        dispatchActionAsync(appCtx, rec.triggerName, rec.preWarmedAction)
    }

    fun dispatchActionAsync(
        context: Context,
        triggerLabel: String,
        action: ActionSpec,
        onDone: ((Boolean, String, Long) -> Unit)? = null
    ) {
        val appCtx = context.applicationContext
        when (action) {
            is ActionSpec.DirectSystemAction -> {
                directExecutor.execute {
                    val t0 = SystemClock.elapsedRealtimeNanos()
                    val res = executeDirectSystem(appCtx, action)
                    val ms = ((SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000L).coerceAtLeast(1L)
                    lastDirectExecMs = ms
                    lastResultSummary = "$triggerLabel -> $res (${ms}ms)"
                    Log.i(TAG, "DIRECT [$ms ms] $triggerLabel -> $res")
                    onDone?.invoke(!res.startsWith("err:"), res, ms)
                }
            }
            is ActionSpec.RecordedMacroAction -> {
                val enqueued = macroChannel.trySend(MacroJob(triggerLabel, action.steps, onDone)).isSuccess
                lastResultSummary = if (enqueued) "$triggerLabel -> macro (${action.steps.size} steps)" else "macro queue full"
                if (!enqueued) onDone?.invoke(false, "macro queue full", 1L)
            }
        }
    }

    fun dispatchSavedCommandFast(
        context: Context,
        record: CommandRecord,
        matchedPhrase: String,
        onDone: ((Boolean, String, Long) -> Unit)? = null
    ) {
        lastTrigger = record.triggerName
        lastScore = 1.0f
        totalDispatches.incrementAndGet()
        CommandRegistry.recordHitFast(record.id)
        val stepCount = (record.preWarmedAction as? ActionSpec.RecordedMacroAction)?.steps?.size ?: 1
        TeachOverlayController.flashFastestTask(record.triggerName, "$stepCount step(s)")
        Log.i(TAG, "FAST-MULTI '${record.triggerName}' via '$matchedPhrase' -> ${record.preWarmedAction.compactLabel()}")
        dispatchActionAsync(context.applicationContext, record.triggerName, record.preWarmedAction, onDone)
    }

    fun dispatchTemplateFast(
        context: Context,
        match: OpcodeIrEngine.TemplateMatch,
        spokenPhrase: String,
        onDone: ((Boolean, String, Long) -> Unit)? = null
    ) {
        lastTrigger = spokenPhrase
        lastScore = 1.0f
        totalDispatches.incrementAndGet()
        CommandRegistry.recordHitFast(match.record.id)
        val slotInfo = match.slotValues.values.joinToString(", ").take(24)
        TeachOverlayController.flashFastestTask(match.pattern, "TEMPLATE · $slotInfo")
        Log.i(TAG, "FAST-TEMPLATE '${match.pattern}' slots=${match.slotValues} -> ${match.materializedSteps.size} steps")
        dispatchActionAsync(
            context.applicationContext,
            spokenPhrase,
            ActionSpec.RecordedMacroAction(match.materializedSteps),
            onDone
        )
    }

    private suspend fun runMacroJob(job: MacroJob) {
        val t0 = SystemClock.elapsedRealtimeNanos()
        Log.i(TAG, "MACRO START '${job.triggerName}' (${job.steps.size} steps)")
        val completed = ArrayList<MacroStep>(job.steps.size)
        lastCompletedMacroSteps = emptyList()
        var justOpenedTarget: String? = null
        var prevPkgBeforeOpen = ""
        var prevWasUiTransition = false
        FastAccessibilityActuator.isBatchRunning = true
        try {
            for ((idx, step) in job.steps.withIndex()) {
                if (justOpenedTarget != null &&
                    (step is MacroStep.ClickByTextOrId || step is MacroStep.ClickCoordinates ||
                        step is MacroStep.InputText || step is MacroStep.Scroll)
                ) {
                    FastAccessibilityActuator.waitForPackageRam(justOpenedTarget, prevPkgBeforeOpen, timeoutMs = 550L)
                    if (step is MacroStep.ClickCoordinates) kotlinx.coroutines.delay(120L)
                    prevWasUiTransition = true
                }
                val waitBudget = when {
                    prevWasUiTransition && step is MacroStep.ClickByTextOrId && step.fallbackX >= 0 && step.fallbackY >= 0 -> 450L
                    step is MacroStep.ClickByTextOrId && step.fallbackX >= 0 && step.fallbackY >= 0 -> 0L
                    prevWasUiTransition -> 1100L
                    else -> 160L
                }
                val pkgBefore = if (step is MacroStep.OpenApp) com.selfpatch.app.MyAccessibilityService.lastPackage else ""
                val ok = runCatching { FastAccessibilityActuator.executeStep(step, waitBudgetMs = waitBudget) }.getOrDefault(false)
                Log.i(TAG, "MACRO [${idx + 1}/${job.steps.size}] ${step.summary()} -> ok=$ok")
                if (!ok) {
                    lastCompletedMacroSteps = completed.toList()
                    val ms = ((SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000L).coerceAtLeast(1L)
                    val msg = "stopped at step ${idx + 1}: ${step.summary()}"
                    lastResultSummary = "${job.triggerName} $msg"
                    TeachOverlayController.flashFailed(job.triggerName, msg)
                    job.onDone?.invoke(false, msg, ms)
                    return
                }
                completed.add(step)
                if (step is MacroStep.OpenApp) {
                    justOpenedTarget = step.packageName.ifBlank { step.appLabel }
                    prevPkgBeforeOpen = pkgBefore
                    prevWasUiTransition = true
                } else {
                    justOpenedTarget = null
                    prevWasUiTransition = step is MacroStep.ClickByTextOrId ||
                        step is MacroStep.ClickCoordinates ||
                        step is MacroStep.Back ||
                        step is MacroStep.Home
                }
            }
            lastCompletedMacroSteps = completed.toList()
            val totalMs = ((SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000L).coerceAtLeast(1L)
            val detail = "done (${job.steps.size} steps)"
            lastResultSummary = "${job.triggerName} $detail [${totalMs}ms]"
            Log.i(TAG, "MACRO DONE '${job.triggerName}' [${totalMs}ms]")
            job.onDone?.invoke(true, detail, totalMs)
        } finally {
            FastAccessibilityActuator.isBatchRunning = false
        }
    }

    fun executeDirectSystem(ctx: Context, action: ActionSpec.DirectSystemAction): String {
        return runCatching {
            when (action.op) {
                SystemOp.TORCH_ON -> setTorch(ctx, true)
                SystemOp.TORCH_OFF -> setTorch(ctx, false)
                SystemOp.TORCH_TOGGLE -> setTorch(ctx, !CommandRegistry.torchState)
                SystemOp.WIFI_ON -> setRadioViaShizukuOrSettings(ctx, "svc wifi enable", Settings.ACTION_WIFI_SETTINGS, "wifi_on")
                SystemOp.WIFI_OFF -> setRadioViaShizukuOrSettings(ctx, "svc wifi disable", Settings.ACTION_WIFI_SETTINGS, "wifi_off")
                SystemOp.BT_ON -> setRadioViaShizukuOrSettings(ctx, "cmd bluetooth_manager enable", Settings.ACTION_BLUETOOTH_SETTINGS, "bt_on")
                SystemOp.BT_OFF -> setRadioViaShizukuOrSettings(ctx, "cmd bluetooth_manager disable", Settings.ACTION_BLUETOOTH_SETTINGS, "bt_off")
                SystemOp.BRIGHTNESS_UP -> adjustBrightness(ctx, +20, null)
                SystemOp.BRIGHTNESS_DOWN -> adjustBrightness(ctx, -20, null)
                SystemOp.BRIGHTNESS_SET -> adjustBrightness(ctx, 0, action.value.toIntOrNull() ?: 60)
                SystemOp.VOLUME_UP -> adjustVolume(ctx, AudioManager.ADJUST_RAISE)
                SystemOp.VOLUME_DOWN -> adjustVolume(ctx, AudioManager.ADJUST_LOWER)
                SystemOp.VOLUME_SET -> setVolumePercent(ctx, action.value.toIntOrNull() ?: action.target.toIntOrNull() ?: 50)
                SystemOp.VOLUME_MUTE -> adjustVolume(ctx, AudioManager.ADJUST_MUTE)
                SystemOp.VOLUME_UNMUTE -> adjustVolume(ctx, AudioManager.ADJUST_UNMUTE)
                SystemOp.MEDIA_PLAY -> dispatchMediaKey(ctx, KeyEvent.KEYCODE_MEDIA_PLAY, "media_play")
                SystemOp.MEDIA_PAUSE -> dispatchMediaKey(ctx, KeyEvent.KEYCODE_MEDIA_PAUSE, "media_pause")
                SystemOp.MEDIA_PLAY_PAUSE -> dispatchMediaKey(ctx, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, "media_toggle")
                SystemOp.MEDIA_NEXT -> dispatchMediaKey(ctx, KeyEvent.KEYCODE_MEDIA_NEXT, "media_next")
                SystemOp.MEDIA_PREVIOUS -> dispatchMediaKey(ctx, KeyEvent.KEYCODE_MEDIA_PREVIOUS, "media_prev")
                SystemOp.MEDIA_STOP -> dispatchMediaKey(ctx, KeyEvent.KEYCODE_MEDIA_STOP, "media_stop")
                SystemOp.CLIP_COPY -> FastAccessibilityActuator.executeClipboardReflex("copy").second
                SystemOp.CLIP_PASTE -> FastAccessibilityActuator.executeClipboardReflex("paste").second
                SystemOp.CLIP_CUT -> FastAccessibilityActuator.executeClipboardReflex("cut").second
                SystemOp.CLIP_SELECT_ALL -> FastAccessibilityActuator.executeClipboardReflex("select_all").second
                SystemOp.CLEAR_TEXT -> FastAccessibilityActuator.executeClearTextReflex().second
                SystemOp.KEY_ENTER -> FastAccessibilityActuator.executePressEnterReflex().second
                SystemOp.KEY_DELETE -> FastAccessibilityActuator.executeBackspaceReflex().second
                SystemOp.OPEN_URL -> openUrlDirect(
                    ctx,
                    action.target.ifBlank { action.value },
                    explicitPkg = if (action.target.isNotBlank()) action.value else ""
                )
                SystemOp.MAPS_SEARCH -> openMapsRouteOrSearch(ctx, action.target.ifBlank { action.value }, forceRoute = false)
                SystemOp.MAPS_ROUTE -> openMapsRouteOrSearch(ctx, action.target.ifBlank { action.value }, forceRoute = true)
                SystemOp.APP_SEARCH -> openAppSearchDirect(ctx, action.target, action.value)
                SystemOp.LAUNCH_APP -> {
                    val intent = CommandRegistry.resolvePreWarmedIntent(action.target)
                        ?: ctx.packageManager.getLaunchIntentForPackage(action.target)?.apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                        }
                        ?: return "app_not_found:${action.target}"
                    ctx.startActivity(intent)
                    "launched:${action.target}"
                }
                SystemOp.DIRECT_CALL -> {
                    val num = action.target.filter { it.isDigit() || it == '+' }
                    if (num.isEmpty()) return "empty_number"
                    val hasCallPerm = ctx.checkSelfPermission(android.Manifest.permission.CALL_PHONE) ==
                        android.content.pm.PackageManager.PERMISSION_GRANTED
                    val i = Intent(if (hasCallPerm) Intent.ACTION_CALL else Intent.ACTION_DIAL, Uri.parse("tel:$num"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    ctx.startActivity(i)
                    "dial:$num"
                }
                SystemOp.GLOBAL_HOME -> globalA11y(AccessibilityService.GLOBAL_ACTION_HOME, "home")
                SystemOp.GLOBAL_BACK -> globalA11y(AccessibilityService.GLOBAL_ACTION_BACK, "back")
                SystemOp.GLOBAL_RECENTS -> globalA11y(AccessibilityService.GLOBAL_ACTION_RECENTS, "recents")
                SystemOp.GLOBAL_NOTIFICATIONS -> globalA11y(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS, "notifications")
                SystemOp.GLOBAL_QUICK_SETTINGS -> globalA11y(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS, "quick_settings")
                SystemOp.GLOBAL_DISMISS_SHADE -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    globalA11y(AccessibilityService.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE, "dismiss_shade")
                } else {
                    globalA11y(AccessibilityService.GLOBAL_ACTION_BACK, "back")
                }
                SystemOp.GLOBAL_POWER_DIALOG -> globalA11y(AccessibilityService.GLOBAL_ACTION_POWER_DIALOG, "power_dialog")
                SystemOp.GLOBAL_SCREENSHOT -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    globalA11y(AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT, "screenshot")
                } else "api_too_low"
                SystemOp.GLOBAL_LOCK -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    globalA11y(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN, "lock")
                } else "api_too_low"
            }
        }.getOrElse { "err:${it.message}" }
    }

    private fun setTorch(ctx: Context, on: Boolean): String {
        val cm = CommandRegistry.cameraManager ?: (ctx.getSystemService(Context.CAMERA_SERVICE) as? android.hardware.camera2.CameraManager)
        val id = CommandRegistry.torchCameraId ?: cm?.cameraIdList?.firstOrNull()
        if (cm == null || id == null) return "no_torch"
        cm.setTorchMode(id, on)
        CommandRegistry.torchState = on
        return if (on) "torch_on" else "torch_off"
    }

    private fun adjustBrightness(ctx: Context, deltaPct: Int, absolutePct: Int?): String {
        if (!Settings.System.canWrite(ctx)) return "need_write_settings"
        val cr = ctx.contentResolver
        val cur = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, 128) * 100 / 255
        val pct = (absolutePct ?: (cur + deltaPct)).coerceIn(5, 100)
        Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
        Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, (pct * 255 / 100).coerceIn(4, 255))
        return "brightness_$pct"
    }

    private fun adjustVolume(ctx: Context, dir: Int): String {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return "no_audio_mgr"
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, 0)
        return "vol_adjusted"
    }

    private fun setVolumePercent(ctx: Context, pct: Int): String {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return "no_audio_mgr"
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val clamped = pct.coerceIn(0, 100)
        val target = ((clamped * max) + 50) / 100
        am.setStreamVolume(AudioManager.STREAM_MUSIC, target.coerceIn(0, max), 0)
        return "vol_${clamped}pct"
    }

    private fun dispatchMediaKey(ctx: Context, keyCode: Int, tag: String): String {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (am != null) {
            val now = SystemClock.uptimeMillis()
            am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
            am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
            return tag
        }
        return if (ShizukuShell.runFast("input keyevent $keyCode")) tag else "no_audio_mgr"
    }

    private fun openSettingDirect(ctx: Context, rawSpec: String): String {
        val spec = rawSpec.trim()
        val action = if (spec.startsWith("android.settings.", ignoreCase = true)) {
            spec
        } else {
            val slug = spec.removePrefix("settings://").trim().lowercase()
            when (slug) {
                "wifi", "wi-fi" -> Settings.ACTION_WIFI_SETTINGS
                "bluetooth", "bt" -> Settings.ACTION_BLUETOOTH_SETTINGS
                "display", "brightness", "screen" -> Settings.ACTION_DISPLAY_SETTINGS
                "sound", "volume", "audio" -> Settings.ACTION_SOUND_SETTINGS
                "battery", "power" -> Intent.ACTION_POWER_USAGE_SUMMARY
                "location", "gps" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
                "apps", "applications" -> Settings.ACTION_APPLICATION_SETTINGS
                "accessibility", "a11y" -> Settings.ACTION_ACCESSIBILITY_SETTINGS
                "storage" -> Settings.ACTION_INTERNAL_STORAGE_SETTINGS
                "security" -> Settings.ACTION_SECURITY_SETTINGS
                "network", "mobile", "data", "sim" -> Settings.ACTION_WIRELESS_SETTINGS
                "airplane", "flight" -> Settings.ACTION_AIRPLANE_MODE_SETTINGS
                "developer", "dev" -> Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS
                "date", "time" -> Settings.ACTION_DATE_SETTINGS
                "language", "locale" -> Settings.ACTION_LOCALE_SETTINGS
                "vpn" -> Settings.ACTION_VPN_SETTINGS
                "notification", "notifications" -> Settings.ACTION_APP_NOTIFICATION_SETTINGS
                else -> Settings.ACTION_SETTINGS
            }
        }
        val started = runCatching {
            ctx.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        }.getOrDefault(false)
        if (!started) {
            ctx.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return "setting:fallback"
        }
        return "setting:$action"
    }

    private fun openUrlDirect(ctx: Context, rawUrl: String, explicitPkg: String = ""): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return "err:empty_url"
        if (trimmed.startsWith("settings://", true) || trimmed.startsWith("android.settings.", true)) {
            return openSettingDirect(ctx, trimmed)
        }
        if (trimmed.startsWith("mailto:", true)) {
            val uri = Uri.parse(trimmed)
            val mailPkg = explicitPkg.trim().ifBlank {
                WorkflowPreferenceStore.preferredPackageFor("SEND_EMAIL").ifBlank { "com.google.android.gm" }
            }
            val targeted = Intent(Intent.ACTION_SENDTO, uri)
                .setPackage(mailPkg)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (runCatching { ctx.startActivity(targeted); true }.getOrDefault(false)) {
                Log.i(TAG, "MAILTO pkg=$mailPkg uri=$trimmed")
                return "mailto:$mailPkg"
            }
            val fallback = Intent(Intent.ACTION_SENDTO, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return if (runCatching { ctx.startActivity(fallback); true }.getOrDefault(false)) {
                "mailto:default"
            } else {
                "err:no_mail_app"
            }
        }
        val normalized = if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) {
            trimmed
        } else {
            "https://$trimmed"
        }
        val uri = Uri.parse(normalized)
        val targetPkg = explicitPkg.trim().ifBlank {
            WorkflowPreferenceStore.preferredPackageFor("OPEN_WEBSITE")
        }
        if (targetPkg.isNotEmpty()) {
            val targeted = Intent(Intent.ACTION_VIEW, uri)
                .setPackage(targetPkg)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (runCatching { ctx.startActivity(targeted); true }.getOrDefault(false)) {
                Log.i(TAG, "URL-PREF pkg=$targetPkg url=$normalized")
                return "url:$targetPkg:$normalized"
            }
            Log.w(TAG, "URL-PREF pkg=$targetPkg failed -> untargeted fallback")
        }
        val intent = Intent(Intent.ACTION_VIEW, uri)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(intent)
        return "url:$normalized"
    }

    private fun openMapsRouteOrSearch(ctx: Context, rawQuery: String, forceRoute: Boolean): String {
        val q = rawQuery.trim()
        if (q.isEmpty()) return "err:empty_maps_query"
        val toMatch = Regex("^(.+?)\\s+(?:to|se)\\s+(.+)$", RegexOption.IGNORE_CASE).matchEntire(q)
        val uri = when {
            toMatch != null -> {
                val origin = Uri.encode(toMatch.groupValues[1].trim())
                val dest = Uri.encode(toMatch.groupValues[2].trim())
                Uri.parse("https://www.google.com/maps/dir/?api=1&origin=$origin&destination=$dest&travelmode=driving")
            }
            forceRoute -> {
                Uri.parse("https://www.google.com/maps/dir/?api=1&destination=${Uri.encode(q)}&travelmode=driving")
            }
            else -> {
                Uri.parse("geo:0,0?q=${Uri.encode(q)}")
            }
        }
        val mapsPkg = WorkflowPreferenceStore.preferredPackageFor("NAVIGATE_MAPS")
            .ifBlank { "com.google.android.apps.maps" }
        val targeted = Intent(Intent.ACTION_VIEW, uri)
            .setPackage(mapsPkg)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val started = runCatching { ctx.startActivity(targeted); true }.getOrDefault(false)
        if (!started) {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        return if (toMatch != null || forceRoute) "maps_route:$q" else "maps_search:$q"
    }

    private fun openAppSearchDirect(ctx: Context, rawApp: String, rawQuery: String): String {
        val app = rawApp.trim().lowercase()
        val q = rawQuery.trim()
        if (q.isEmpty()) return "err:empty_search_query"
        val enc = Uri.encode(q)

        if (app == "song" || app == "music" || app == "play_song") {
            if (WorkflowPreferenceStore.isBraveYoutubeSongPref()) {
                return playYoutubeInBrave(ctx, q)
            }
            val songPkg = WorkflowPreferenceStore.preferredPackageFor("PLAY_SONG")
            if (songPkg.isNotEmpty()) {
                val mediaUri = when {
                    songPkg.contains("spotify", true) -> "https://open.spotify.com/search/$enc"
                    songPkg.contains("youtube.music", true) -> "https://music.youtube.com/search?q=$enc"
                    songPkg.contains("youtube", true) -> "https://www.youtube.com/results?search_query=$enc"
                    else -> ""
                }
                if (mediaUri.isNotEmpty()) {
                    val targeted = Intent(Intent.ACTION_VIEW, Uri.parse(mediaUri))
                        .setPackage(songPkg)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    if (runCatching { ctx.startActivity(targeted); true }.getOrDefault(false)) {
                        return "song_pref:$songPkg:$q"
                    }
                }
                val playIntent = Intent(android.provider.MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
                    .setPackage(songPkg)
                    .putExtra(android.app.SearchManager.QUERY, q)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (runCatching { ctx.startActivity(playIntent); true }.getOrDefault(false)) {
                    return "song_pref:$songPkg:$q"
                }
            }
            return playYoutubeInBrave(ctx, q)
        }

        val (uriStr, preferredPkg) = when {
            app.contains("maps") || app == "map" -> return openMapsRouteOrSearch(ctx, q, forceRoute = false)
            app.contains("brave") && app.contains("youtube") -> return playYoutubeInBrave(ctx, q)
            app.contains("youtube.music") || app.contains("yt music") || app.contains("youtube music") ->
                "https://music.youtube.com/search?q=$enc" to "com.google.android.apps.youtube.music"
            app.contains("youtube") || app == "yt" ->
                "https://www.youtube.com/results?search_query=$enc" to "com.google.android.youtube"
            app.contains("spotify") ->
                "https://open.spotify.com/search/$enc" to "com.spotify.music"
            app.contains("play") || app.contains("vending") ->
                "market://search?q=$enc" to "com.android.vending"
            app.contains("brave") ->
                "https://search.brave.com/search?q=$enc" to "com.brave.browser"
            app.contains("chrome") ->
                "https://www.google.com/search?q=$enc" to "com.android.chrome"
            app.isEmpty() || app == "web" || app == "browser" || app == "search" || app == "web_search" || app == "google" -> {
                val prefPkg = WorkflowPreferenceStore.preferredPackageFor("WEB_SEARCH")
                    .ifBlank { WorkflowPreferenceStore.preferredPackageFor("OPEN_WEBSITE") }
                val searchUrl = if (prefPkg.contains("brave", true)) {
                    "https://search.brave.com/search?q=$enc"
                } else {
                    "https://www.google.com/search?q=$enc"
                }
                searchUrl to prefPkg
            }
            app.contains('.') -> {
                val searchUrl = if (app.contains("brave", true)) {
                    "https://search.brave.com/search?q=$enc"
                } else {
                    "https://www.google.com/search?q=$enc"
                }
                searchUrl to app
            }
            else -> return "err:unsupported_search_target:$app"
        }

        val uri = Uri.parse(uriStr)
        if (preferredPkg.isNotEmpty()) {
            val targeted = Intent(Intent.ACTION_VIEW, uri)
                .setPackage(preferredPkg)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (runCatching { ctx.startActivity(targeted); true }.getOrDefault(false)) {
                return "search:$preferredPkg:$q"
            }
        }
        ctx.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return "search:$q"
    }

    private const val BRAVE_PKG = "com.brave.browser"

    /**
     * HARD RULE "play <song>": YouTube search results opened inside Brave, then first result is played.
     * One Brave-targeted VIEW intent: if Brave is already open it is simply brought forward (no relaunch step).
     */
    private fun playYoutubeInBrave(ctx: Context, rawQuery: String): String {
        val q = rawQuery.trim()
        if (q.isEmpty()) return "err:empty_play_query"
        // FAST PATH: resolve first video id over HTTP, open the watch page directly (no results page, no tap)
        val vid = lookupFirstVideoId(q)
        if (vid != null) {
            val direct = playDirectWatch(ctx, q, vid)
            if (direct != null) return direct
        }
        Log.i(TAG, "PLAY-RULE direct lookup unavailable -> results-page fallback q='$q'")
        val uri = Uri.parse("https://www.youtube.com/results?search_query=${Uri.encode(q)}")
        val braveFg = FastAccessibilityActuator.currentForegroundPackage().equals(BRAVE_PKG, ignoreCase = true)
        val intent = Intent(Intent.ACTION_VIEW, uri)
            .setPackage(BRAVE_PKG)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val started = runCatching { ctx.startActivity(intent); true }.getOrDefault(false)
        if (!started) return "err:brave_not_found"
        Log.i(TAG, "PLAY-RULE brave=${if (braveFg) "already-open(no relaunch)" else "opened"} q='$q'")
        val (ok, tag) = FastAccessibilityActuator.playFirstYoutubeResultInBrave(q)
        return if (ok) "yt_play_brave:$q" else "err:$tag"
    }

    private val ytHttp: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(1500, TimeUnit.MILLISECONDS)
            .readTimeout(2500, TimeUnit.MILLISECONDS)
            .callTimeout(3000, TimeUnit.MILLISECONDS)
            .build()
    }
    private val YT_VIDEO_ID_RE = Regex("\"videoRenderer\":\\{\"videoId\":\"([A-Za-z0-9_-]{11})\"")

    /** First real video id (shorts/ads use other renderers). Null on any failure so the caller falls back. */
    private fun lookupFirstVideoId(q: String): String? {
        val t0 = SystemClock.elapsedRealtime()
        val id = runCatching {
            val req = Request.Builder()
                .url("https://www.youtube.com/results?search_query=${Uri.encode(q)}&hl=en")
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36")
                .header("Accept-Language", "en-US,en;q=0.9")
                .header("Cookie", "CONSENT=YES+1; SOCS=CAI")
                .build()
            ytHttp.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body?.string().orEmpty()
                YT_VIDEO_ID_RE.find(body)?.groupValues?.get(1)
            }
        }.getOrNull()
        Log.i(TAG, "PLAY-RULE id lookup '$q' -> ${id ?: "none"} in ${SystemClock.elapsedRealtime() - t0}ms")
        return id
    }

    /** Opens https://www.youtube.com/watch?v=<id> in Brave. Returns null if Brave could not be started. */
    private fun playDirectWatch(ctx: Context, q: String, vid: String): String? {
        val braveFg = FastAccessibilityActuator.currentForegroundPackage().equals(BRAVE_PKG, ignoreCase = true)
        val audioTrusted = quiesceMusic(ctx)
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/watch?v=$vid"))
            .setPackage(BRAVE_PKG)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val started = runCatching { ctx.startActivity(intent); true }.getOrDefault(false)
        if (!started) return null
        Log.i(TAG, "PLAY-RULE DIRECT watch id=$vid brave=${if (braveFg) "already-open" else "opened"} q='$q'")
        ensureBravePlaying(ctx, audioTrusted)
        holdPlayback(ctx)
        return "yt_play_brave_direct:$q:$vid"
    }

    private fun quiesceMusic(ctx: Context): Boolean {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return true
        if (!am.isMusicActive) return true
        dispatchMediaKey(ctx, KeyEvent.KEYCODE_MEDIA_PAUSE, "media_pause")
        val deadline = SystemClock.elapsedRealtime() + 700L
        while (SystemClock.elapsedRealtime() < deadline) {
            if (!am.isMusicActive) {
                Log.i(TAG, "PLAY-RULE prior audio quiesced")
                return true
            }
            runCatching { Thread.sleep(40L) }
        }
        Log.w(TAG, "PLAY-RULE prior audio still active -> audio check untrusted")
        return false
    }

    private fun holdPlayback(ctx: Context) {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        for (attempt in 1..2) {
            runCatching { Thread.sleep(600L) }
            if (am.isMusicActive) return
            dispatchMediaKey(ctx, KeyEvent.KEYCODE_MEDIA_PLAY, "media_play")
            Log.i(TAG, "PLAY-RULE resume nudge #$attempt (playback not active)")
        }
    }

    private fun waitMusicActive(am: AudioManager?, timeoutMs: Long): Boolean {
        if (am == null) return false
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (am.isMusicActive) return true
            runCatching { Thread.sleep(120L) }
        }
        return am.isMusicActive
    }

    /**
     * Direct navigation has no user gesture, so Chromium autoplays the video MUTED.
     * Finds the player's "unmute" control and taps it with a real 45ms touch.
     * Returns true when handled (unmute tapped, or audio is already active); false lets the Play-button check run.
     */
    private fun unmuteBraveIfNeeded(am: AudioManager?, svc: MyAccessibilityService, audioTrusted: Boolean): Boolean {
        fun realTap(x: Float, y: Float): Boolean {
            val path = Path().apply { moveTo(x, y) }
            val gd = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0L, 45L))
                .build()
            return runCatching { svc.dispatchGesture(gd, null, null) }.getOrDefault(false)
        }

        val t0 = SystemClock.elapsedRealtime()
        var revealed = false
        var revealCount = 0
        var lastRevealAt = 0L
        var lastEls = emptyList<FastAccessibilityActuator.DomElement>()
        while (SystemClock.elapsedRealtime() - t0 < 12000L) {
            val elapsed = SystemClock.elapsedRealtime() - t0
            val snap = FastAccessibilityActuator.scrapeFullDom(maxElements = 140, publishToOverlay = false, buildDump = false)
            if (snap.activePkg.contains("brave", ignoreCase = true)) {
                lastEls = snap.elements
                val top = snap.elements.filter { it.cy < snap.screenH * 0.6f }
                val unmuteBtn = top.firstOrNull { "${it.text} ${it.contentDesc}".lowercase().contains("unmute") }
                if (unmuteBtn != null) {
                    val ok = realTap(unmuteBtn.cx.toFloat(), unmuteBtn.cy.toFloat())
                    Log.i(TAG, "PLAY-RULE UNMUTE tapped '${unmuteBtn.contentDesc.ifBlank { unmuteBtn.text }}' ok=$ok after ${elapsed}ms")
                    return true
                }
                if (revealed) {
                    // The reveal tap may have paused the video: resume it.
                    val playBtn = top.firstOrNull { "${it.text} ${it.contentDesc}".lowercase().contains("play video") }
                    if (playBtn != null) {
                        realTap(playBtn.cx.toFloat(), playBtn.cy.toFloat())
                        Log.i(TAG, "PLAY-RULE UNMUTE resumed paused player")
                    }
                }
            }
            if (audioTrusted && am?.isMusicActive == true && elapsed > 1500L) {
                Log.i(TAG, "PLAY-RULE audio already active (not muted)")
                return true
            }
            val webPresent = snap.elements.any { it.cy > snap.screenH * 0.15f && it.cy < snap.screenH * 0.88f }
            val showCtl = snap.elements.firstOrNull {
                it.cy < snap.screenH * 0.6f && "${it.text} ${it.contentDesc}".lowercase().contains("show player controls")
            }
            if (revealCount == 0 && webPresent && snap.screenW > 0 && elapsed > 1200L && (showCtl != null || elapsed > 3000L)) {
                revealed = true
                revealCount++
                lastRevealAt = elapsed
                val ok = if (showCtl != null) realTap(showCtl.cx.toFloat(), showCtl.cy.toFloat())
                else realTap(snap.screenW * 0.5f, snap.screenH * 0.30f)
                Log.i(TAG, "PLAY-RULE UNMUTE reveal-controls tap ok=$ok after ${elapsed}ms")
            }
            if (revealCount > 0 && elapsed - lastRevealAt > 3500L) {
                Log.i(TAG, "PLAY-RULE UNMUTE prompt not shown after reveal -> assuming audible")
                return false
            }
            runCatching { Thread.sleep(150L) }
        }
        Log.w(TAG, "PLAY-RULE UNMUTE no unmute control found; dumping Brave labels")
        for (el in lastEls.take(40)) {
            val label = "${el.text} | ${el.contentDesc}".trim()
            if (label.isNotBlank() && label != "|") {
                Log.w(TAG, "PLAY-RULE UNMUTE-DUMP #${el.index} ${el.className} c=${el.clickable} y=${el.cy} '${label.take(40)}'")
            }
        }
        return false
    }

    /** Safety net: unmute the autoplayed video, or if it is paused tap the player's Play button with a real 45ms touch. */
    private fun ensureBravePlaying(ctx: Context, audioTrusted: Boolean) {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val svc0 = MyAccessibilityService.instance
        if (svc0 != null && unmuteBraveIfNeeded(am, svc0, audioTrusted)) return
        val svc = MyAccessibilityService.instance ?: return
        val snap = FastAccessibilityActuator.scrapeFullDom(maxElements = 120, publishToOverlay = false, buildDump = false)
        val btn = snap.elements.firstOrNull {
            if (!it.packageName.contains("brave", ignoreCase = true) || it.cy > snap.screenH * 0.5f) return@firstOrNull false
            val blob = "${it.text} ${it.contentDesc}".trim().lowercase()
            blob.contains("play video") || blob == "play"
        }
        if (btn == null) {
            Log.i(TAG, "PLAY-RULE no Play button found (assuming autoplay)")
            return
        }
        val path = Path().apply { moveTo(btn.cx.toFloat(), btn.cy.toFloat()) }
        val gd = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 45L))
            .build()
        val ok = runCatching { svc.dispatchGesture(gd, null, null) }.getOrDefault(false)
        Log.i(TAG, "PLAY-RULE tapped Play button ok=$ok playing=${waitMusicActive(am, 1500L)}")
    }

    private fun globalA11y(actionId: Int, label: String): String {
        val ok = MyAccessibilityService.instance?.performGlobalAction(actionId) == true
        return if (ok) label else "a11y_offline"
    }

    private fun setRadioViaShizukuOrSettings(ctx: Context, shellCmd: String, settingsAction: String, okTag: String): String {
        if (ShizukuShell.runFast(shellCmd) || runShizukuShell(shellCmd)) return okTag
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && settingsAction == Settings.ACTION_WIFI_SETTINGS) {
            ctx.startActivity(Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return "opened_wifi_panel"
        }
        ctx.startActivity(Intent(settingsAction).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return "opened_settings"
    }

    private fun runShizukuShell(cmd: String): Boolean {
        return runCatching {
            if (!Shizuku.pingBinder()) return false
            if (Shizuku.checkSelfPermission() != android.content.pm.PackageManager.PERMISSION_GRANTED) return false
            val m = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            )
            m.isAccessible = true
            val proc = m.invoke(null, arrayOf("sh", "-c", cmd), null, null) as? java.lang.Process ?: return false
            val finished = proc.waitFor(1200L, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroy()
                false
            } else {
                proc.exitValue() == 0
            }
        }.getOrDefault(false)
    }
}