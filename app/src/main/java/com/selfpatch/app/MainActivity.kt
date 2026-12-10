package com.selfpatch.app

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import com.selfpatch.app.cerberus.CerberusVault
import com.selfpatch.app.cerberus.PrivacySafeZone
import com.selfpatch.app.cerberus.PrivilegeGateway
import com.selfpatch.app.core.AutonomousCoreRuntime
import com.selfpatch.app.vani.OrbView
import com.selfpatch.app.vani.OverlayManager
import com.selfpatch.app.vani.Tier0Shell
import com.selfpatch.app.vani.VaniLiveSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

/**
 * Pure minimal always-on Vani Orb canvas.
 * Zero buttons, zero popups, zero manual permission prompts — all permissions & diagnostics are managed via ADB + logcat.
 */
class MainActivity : Activity() {

    companion object {
        private const val TAG = "VaniUI"
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var dp = 1f
    private var autoStartAttempt = 0
    private var autoStartRunnable: Runnable? = null

    private lateinit var heroOrb: OrbView

    private val uiMirror = object : OverlayManager.UiMirror {
        override fun onMode(mode: Int) {
            mainHandler.post {
                if (::heroOrb.isInitialized) heroOrb.mode = mode
            }
        }

        override fun onCaption(text: String, isError: Boolean) {
            if (isError) Log.e(TAG, "Overlay error: $text")
        }

        override fun onLevel(level: Float) {
            if (::heroOrb.isInitialized) heroOrb.push(level)
        }

        override fun onOverlayActive(shown: Boolean) {
            mainHandler.post { syncOrbMode() }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        dp = resources.displayMetrics.density

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }

        heroOrb = OrbView(this).apply {
            mode = OverlayManager.ORB_IDLE
        }

        val orbPx = (248 * dp).toInt()
        root.addView(heroOrb, FrameLayout.LayoutParams(orbPx, orbPx, Gravity.CENTER))

        setContentView(root)
        configureEdgeToEdgeWindow()

        PrivacySafeZone.init(this)
        CerberusVault.get(this)
        AutonomousCoreRuntime.init(this)
        if (Tier0Shell.isGranted() && !Tier0Shell.hasSecureSettings(this)) {
            Thread { runBlocking(Dispatchers.IO) { Tier0Shell.selfGrantSecureSettings(this@MainActivity) } }.start()
        }
        Thread { PrivilegeGateway.probeRootSync() }.start()
    }

    override fun onResume() {
        super.onResume()
        val overlay = OverlayManager.get(this)
        overlay.setInAppForeground(true)
        overlay.setUiMirror(uiMirror)

        VaniLiveSession.get(this).setListener {
            mainHandler.post { syncOrbMode() }
        }

        syncOrbMode()
        scheduleAlwaysOnStart(resetAttempts = true)
    }

    override fun onPause() {
        super.onPause()
        cancelAutoStartRetry()
        OverlayManager.get(this).setInAppForeground(false)
    }

    override fun onDestroy() {
        super.onDestroy()
        cancelAutoStartRetry()
        OverlayManager.get(this).setUiMirror(null)
        OverlayManager.get(this).setInAppForeground(false)
        VaniLiveSession.get(this).setListener(null)
    }

    private fun cancelAutoStartRetry() {
        autoStartRunnable?.let { mainHandler.removeCallbacks(it) }
        autoStartRunnable = null
    }

    private fun scheduleAlwaysOnStart(resetAttempts: Boolean) {
        if (resetAttempts) {
            autoStartAttempt = 0
            cancelAutoStartRetry()
        }
        val r = Runnable { tryAutoStartVoice() }
        autoStartRunnable = r
        mainHandler.postDelayed(r, if (resetAttempts) 120L else 300L)
    }

    private fun tryAutoStartVoice() {
        val session = VaniLiveSession.get(this)
        val alreadyActive = runCatching { JSONObject(session.stateJson()).optBoolean("active", false) }.getOrDefault(false)
        if (alreadyActive) {
            syncOrbMode()
            return
        }

        val hasMic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            Log.e(TAG, "AUTO-START BLOCKED: RECORD_AUDIO missing. Run: vani-grant")
            heroOrb.mode = OverlayManager.ORB_ERROR
            return
        }

        heroOrb.mode = OverlayManager.ORB_ERROR
        if (MyAccessibilityService.instance == null) {
            autoStartAttempt++
            if (autoStartAttempt <= 22) {
                if (autoStartAttempt == 1 || autoStartAttempt == 5 || autoStartAttempt == 12) {
                    Log.w(TAG, "Waiting for MyAccessibilityService bind (attempt $autoStartAttempt/22)...")
                }
                scheduleAlwaysOnStart(resetAttempts = false)
            } else {
                Log.e(TAG, "AUTO-START BLOCKED: MyAccessibilityService not bound. Run: vani-grant")
                heroOrb.mode = OverlayManager.ORB_ERROR
            }
            return
        }

        Log.i(TAG, "Auto-started Vani always-on voice session")
        session.setEnabled(true)
        heroOrb.mode = OverlayManager.ORB_LISTENING
        playStartTone()
        syncOrbMode()
    }

    private fun playStartTone() {
        runCatching {
            val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 75)
            tg.startTone(ToneGenerator.TONE_PROP_ACK, 120)
            mainHandler.postDelayed({ runCatching { tg.release() } }, 180L)
        }
    }

    private fun syncOrbMode() {
        val st = runCatching { JSONObject(VaniLiveSession.get(this).stateJson()) }.getOrElse { JSONObject() }
        val active = st.optBoolean("active", false)
        val state = st.optString("state", "IDLE")
        val err = st.optString("error", "")

        if (err.isNotBlank()) {
            Log.e(TAG, "Session error: $err")
        }

        heroOrb.mode = when {
            !active && err.isNotBlank() -> OverlayManager.ORB_ERROR
            !active -> OverlayManager.ORB_IDLE
            state == "LISTENING" -> OverlayManager.ORB_LISTENING
            state == "SPEAKING" -> OverlayManager.ORB_SPEAKING
            state == "WORKING" -> OverlayManager.ORB_WORKING
            state == "ERROR" -> OverlayManager.ORB_ERROR
            else -> OverlayManager.ORB_IDLE
        }
    }

    @Suppress("DEPRECATION")
    private fun configureEdgeToEdgeWindow() {
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.decorView.post {
                runCatching {
                    window.insetsController?.setSystemBarsAppearance(
                        0,
                        WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                    )
                }
            }
        } else {
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                )
        }
    }
}