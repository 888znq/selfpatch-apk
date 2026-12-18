package com.selfpatch.app
// smoke-1797404073278

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.selfpatch.app.fastvoice.ActionSpec
import com.selfpatch.app.fastvoice.CommandRecord
import com.selfpatch.app.fastvoice.CommandRegistry
import com.selfpatch.app.fastvoice.CommandRouter
import com.selfpatch.app.fastvoice.FastVoiceService
import com.selfpatch.app.fastvoice.GeminiLearnerService
import com.selfpatch.app.fastvoice.GeminiLiveVoiceSession
import com.selfpatch.app.fastvoice.GeminiMultiTaskBench
import com.selfpatch.app.fastvoice.TeachOverlayController
import com.selfpatch.app.fastvoice.TwoStepCommands
import com.selfpatch.app.fastvoice.TwoStepItem
import com.selfpatch.app.fastvoice.TwoStepKind
import com.selfpatch.app.ui.ArmedOrbView
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors

/**
 * 2-Step Commands control surface with live zero-training voice triggering.
 */
class MainActivity : Activity() {

    companion object {
        private val BG = Color.parseColor("#000432")
        private val SURFACE = Color.parseColor("#0B1045")
        private val ROW_ALT = Color.parseColor("#060A3A")
        private val ACCENT = Color.parseColor("#00F5D4")
        private val GREEN = Color.parseColor("#00FF85")
        private val OFF_BG = Color.parseColor("#181E52")
        private val WARN = Color.parseColor("#FFD166")
        private val DANGER = Color.parseColor("#FF3D5A")
        private val TEXT_PRI = Color.parseColor("#EEF4FF")
        private val TEXT_SEC = Color.parseColor("#93A6C8")
    }

    private var dp = 1f
    private val execPool = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AllTasksExec").apply { isDaemon = true }
    }

    private data class RoutineEntry(val key: String, val label: String)

    private val routineItems = listOf(
        RoutineEntry("hydrate", "Hydrate"),
        RoutineEntry("face_wash", "Face wash"),
        RoutineEntry("face_wipe", "Face wipe"),
        RoutineEntry("cook", "Cooking"),
        RoutineEntry("trade", "Trading"),
        RoutineEntry("sleep", "Sleep")
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val istZone = TimeZone.getTimeZone("Asia/Kolkata")
    private val timeFmt = SimpleDateFormat("HHmmss", Locale.US)
    private val dayFmt = SimpleDateFormat("EEEE", Locale.ENGLISH)
    private val dateFmt = SimpleDateFormat("dd - MMMM - yyyy", Locale.ENGLISH)
    private val dayKeyFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)

    private var twoStepItems: List<TwoStepItem> = emptyList()
    private var multiStepTasks: List<CommandRecord> = emptyList()
    private var searchQuery = ""
    private var lastSeenExecSeq = -1L
    private var showingSettings = false
    private var routineLocked = false
    private val routineDone = LinkedHashMap<String, Boolean>()
    @Volatile private var cachedShizukuReady = false
    private var orb: ArmedOrbView? = null

    private val registryListener: () -> Unit = {
        runOnUiThread {
            refreshSavedMultiStepList()
            updateSummary()
            if (showingSettings) renderList()
        }
    }

    private val clockTicker = object : Runnable {
        override fun run() {
            updateClockAndTelemetry()
            val delayMs = (1000L - (System.currentTimeMillis() % 1000L)).coerceIn(80L, 1000L)
            mainHandler.postDelayed(this, delayMs)
        }
    }

    private lateinit var homeView: LinearLayout
    private lateinit var settingsView: LinearLayout
    private lateinit var dashTimeView: TextView
    private lateinit var dashDayView: TextView
    private lateinit var dashDateView: TextView
    private lateinit var dashBatValue: TextView
    private lateinit var dashBatSub: TextView
    private lateinit var dashBatFillGreen: View
    private lateinit var dashBatFillRed: View
    private lateinit var dashNetValue: TextView
    private lateinit var dashNetSub: TextView
    private lateinit var dashEngineBadge: TextView
    private lateinit var dashTasksCount: TextView
    private lateinit var dashRamValue: TextView
    private lateinit var dashRamSub: TextView
    private lateinit var dashRamFillGreen: View
    private lateinit var dashRamFillRed: View
    private lateinit var dashCpuValue: TextView
    private lateinit var dashCpuSub: TextView
    private lateinit var dashCpuFillGreen: View
    private lateinit var dashCpuFillRed: View
    private lateinit var dashTradeState: TextView
    private lateinit var dashTradeCountdown: TextView
    private lateinit var dashTradeSub: TextView
    private lateinit var dashTradeFillGreen: View
    private lateinit var dashTradeFillRed: View
    private lateinit var dashRoutineCount: TextView
    private lateinit var dashRoutineLockBtn: Button
    private lateinit var dashRoutineFillGreen: View
    private lateinit var dashRoutineFillRed: View
    private lateinit var dashRoutineGrid: LinearLayout
    private lateinit var dashHeardLine: TextView
    private lateinit var dashResultLine: TextView

    private lateinit var btnVoiceToggle: Button
    private lateinit var summaryLine: TextView
    private lateinit var heardLine: TextView
    private lateinit var resultLine: TextView
    private lateinit var listContainer: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        dp = resources.displayMetrics.density
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION

        buildLayout()
        com.selfpatch.app.fastvoice.AiPatchActivity.attach(this)
        ensureMicAndStartVoice()
        com.selfpatch.app.fastvoice.CloudApkAutoUpdater.start(applicationContext)
        com.selfpatch.app.fastvoice.HotPushManager.init(applicationContext)
        HotCacheStore.init(applicationContext)
        HotCacheStore.startWatch(HotCacheStore.DEFAULT_APK_REPO)
        HotCacheStore.startWatch("888znq/EXTOS")

        execPool.execute {
            CommandRegistry.init(this)
            GeminiLearnerService.init(this)
            val loaded = TwoStepCommands.fetchAll(this)
            val shiz = TwoStepCommands.isShizukuReady()
            runOnUiThread {
                twoStepItems = loaded
                refreshSavedMultiStepList()
                cachedShizukuReady = shiz
                CommandRegistry.addListener(registryListener)
                TeachOverlayController.attach(this)
                updateSummary()
                if (showingSettings) renderList()
            }
        }

        GeminiLearnerService.onSessionUpdated = { _, status ->
            runOnUiThread {
                updateLiveStatus()
                if (showingSettings) {
                    resultLine.text = status
                    refreshSavedMultiStepList()
                    renderList()
                }
            }
        }

        lastSeenExecSeq = FastVoiceService.execSeq.get()
        FastVoiceService.onUiUpdate = {
            runOnUiThread {
                updateLiveStatus()
                val curSeq = FastVoiceService.execSeq.get()
                if (curSeq != lastSeenExecSeq) {
                    lastSeenExecSeq = curSeq
                    orb?.fire()
                    if (showingSettings) {
                        window.decorView.postDelayed({ renderList() }, 200L)
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        com.selfpatch.app.fastvoice.HotPushManager.syncFromDaemon(applicationContext, showToast = false)
        refreshSystemBadgesAsync()
        refreshSavedMultiStepList()
        TeachOverlayController.attach(this)
        updateLiveStatus()
        if (showingSettings) renderList()
    }

    override fun onPause() {
        super.onPause()
        mainHandler.removeCallbacks(clockTicker)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (showingSettings) {
            setSettingsVisible(false)
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(clockTicker)
        CommandRegistry.removeListener(registryListener)
        GeminiLearnerService.onSessionUpdated = null
        FastVoiceService.onUiUpdate = null
        GeminiMultiTaskBench.onReportReady = null
        super.onDestroy()
    }

    private fun px(v: Int): Int = (v * dp).toInt().coerceAtLeast(1)

    private fun refreshSavedMultiStepList() {
        multiStepTasks = CommandRegistry.snapshot().commands.filter {
            it.preWarmedAction is ActionSpec.RecordedMacroAction
        }
    }

    private fun setSettingsVisible(show: Boolean) {
        showingSettings = show
        homeView.visibility = if (show) View.GONE else View.VISIBLE
        settingsView.visibility = if (show) View.VISIBLE else View.GONE
        if (show) {
            refreshSavedMultiStepList()
            renderList()
        }
        updateSummary()
    }

    private fun toggleVoiceEngine() {
        if (FastVoiceService.isRunning) {
            FastVoiceService.stop(this)
        } else {
            ensureMicAndStartVoice()
        }
        window.decorView.postDelayed({ updateSummary() }, 250L)
    }

    private fun cardBackground(fill: Int = SURFACE, stroke: Int = Color.parseColor("#182266")): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            setStroke(px(1).coerceAtLeast(2), stroke)
            cornerRadius = 4f * dp
        }

    private fun buildLayout() {
        val gap = px(2).coerceAtLeast(2)
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#01020A"))
        }

        // ---- 1. Home Screen: Full Edge-to-Edge Immersive Milky Way + Floating LLF-HS ----
        homeView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#01020A"))
            setPadding(0, 0, 0, 0)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        // Top thin utility header
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(4), px(2), px(4), px(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = gap }
        }
        dashEngineBadge = TextView(this).apply {
            text = "AUTO · FASTEST O(1)"
            setTextColor(GREEN)
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            letterSpacing = 0.08f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        lateinit var btnBench: Button
        btnBench = makeBtn("COMPLEX", BG, ACCENT) {
            if (GeminiMultiTaskBench.isRunning()) {
                GeminiMultiTaskBench.stop()
                btnBench.text = "COMPLEX"
            } else if (!MyAccessibilityService.isRunning) {
                resultLine.text = "A11Y OFF: click 1-Click Sync & Ready in Vani Studio first"
            } else {
                btnBench.text = "STOP"
                resultLine.text = "Complex bench running: do not touch the phone..."
                GeminiMultiTaskBench.runReasonSuite(this)
            }
        }.apply {
            setOnLongClickListener {
                val items = arrayOf(
                    "R01 tip split (reasoning)",
                    "R02 battery if/else (reasoning)",
                    "R03 mega chain (reasoning)",
                    "All 3 reasoning tasks",
                    "All 8 long chains",
                    "Old 20 short tasks",
                    "Show last report"
                )
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("Complex Bench")
                    .setItems(items) { _, which ->
                        val ctx = this@MainActivity
                        if (which == 6) {
                            showBenchReport(GeminiMultiTaskBench.lastReport)
                        } else if (!MyAccessibilityService.isRunning) {
                            resultLine.text = "A11Y OFF: click 1-Click Sync & Ready in Vani Studio first"
                        } else if (!GeminiMultiTaskBench.isRunning()) {
                            btnBench.text = "STOP"
                            when (which) {
                                0, 1, 2 -> GeminiMultiTaskBench.REASON_SUITE.getOrNull(which)
                                    ?.let { GeminiMultiTaskBench.runCases(ctx, listOf(it)) }
                                3 -> GeminiMultiTaskBench.runReasonSuite(ctx)
                                4 -> GeminiMultiTaskBench.runLongSuite(ctx)
                                else -> GeminiMultiTaskBench.runFullSuite(ctx)
                            }
                        }
                    }
                    .setNegativeButton("Close", null)
                    .show()
                true
            }
        }
        GeminiMultiTaskBench.onReportReady = { rep ->
            runOnUiThread {
                btnBench.text = "COMPLEX"
                showBenchReport(rep)
            }
        }
        val btnAllTasks = makeBtn("ALL TASKS", TEXT_PRI, SURFACE) { setSettingsVisible(true) }
        topBar.addView(dashEngineBadge)
        topBar.addView(btnBench)
        topBar.addView(btnAllTasks)

        val dashCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val dashScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(dashCol)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        // Home screen = armed orb only (tap: fire animation, no settings entry)
        homeView.addView(buildOrb())

        // 1) Hero Clock & Date Card (HHMMSS + Full Day + DD - Month - YYYY)
        val heroCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = cardBackground(SURFACE, ACCENT)
            setPadding(px(10), px(16), px(10), px(16))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = gap }
        }
        dashTimeView = TextView(this).apply {
            text = "000000"
            setTextColor(TEXT_PRI)
            textSize = 54f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            letterSpacing = 0.12f
            gravity = Gravity.CENTER
        }
        dashDayView = TextView(this).apply {
            text = "Saturday"
            setTextColor(GREEN)
            textSize = 21f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            letterSpacing = 0.06f
            gravity = Gravity.CENTER
            setPadding(0, px(6), 0, px(3))
        }
        dashDateView = TextView(this).apply {
            text = "12 - December - 2026"
            setTextColor(ACCENT)
            textSize = 17f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        heroCard.addView(dashTimeView)
        heroCard.addView(dashDayView)
        heroCard.addView(dashDateView)
        dashCol.addView(heroCard)

        // 2) Telemetry Row 1: Battery + Network & Core
        val teleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = gap }
        }

        val batCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground()
            setPadding(px(9), px(8), px(9), px(7))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = gap
            }
        }
        batCard.addView(TextView(this).apply {
            text = "BATTERY"
            setTextColor(TEXT_SEC)
            textSize = 9f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
        })
        dashBatValue = TextView(this).apply {
            text = "--%"
            setTextColor(GREEN)
            textSize = 19f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, px(1), 0, px(1))
        }
        dashBatSub = TextView(this).apply {
            text = "READING..."
            setTextColor(TEXT_SEC)
            textSize = 9f
            typeface = Typeface.MONOSPACE
            setPadding(0, 0, 0, px(5))
        }
        val batBarRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(5))
        }
        dashBatFillGreen = View(this).apply {
            setBackgroundColor(GREEN)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 50f)
        }
        dashBatFillRed = View(this).apply {
            setBackgroundColor(DANGER)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 50f)
        }
        batBarRow.addView(dashBatFillGreen)
        batBarRow.addView(dashBatFillRed)
        batCard.addView(dashBatValue)
        batCard.addView(dashBatSub)
        batCard.addView(batBarRow)

        val netCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground()
            setPadding(px(9), px(8), px(9), px(7))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }
        netCard.addView(TextView(this).apply {
            text = "SYSTEM & NET"
            setTextColor(TEXT_SEC)
            textSize = 9f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
        })
        dashNetValue = TextView(this).apply {
            text = "ONLINE"
            setTextColor(GREEN)
            textSize = 18f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, px(1), 0, px(1))
        }
        dashNetSub = TextView(this).apply {
            text = "A11Y:-- SHIZ:--"
            setTextColor(TEXT_SEC)
            textSize = 9f
            typeface = Typeface.MONOSPACE
        }
        dashTasksCount = TextView(this).apply {
            text = "TASKS: --"
            setTextColor(ACCENT)
            textSize = 9f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, px(3), 0, 0)
        }
        netCard.addView(dashNetValue)
        netCard.addView(dashNetSub)
        netCard.addView(dashTasksCount)

        teleRow.addView(batCard)
        teleRow.addView(netCard)
        dashCol.addView(teleRow)

        // 3) Telemetry Row 2: Live RAM + CPU / Storage
        val hwRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = gap }
        }

        val ramCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground()
            setPadding(px(9), px(8), px(9), px(7))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = gap
            }
        }
        ramCard.addView(TextView(this).apply {
            text = "RAM"
            setTextColor(TEXT_SEC)
            textSize = 9f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
        })
        dashRamValue = TextView(this).apply {
            text = "--%"
            setTextColor(GREEN)
            textSize = 19f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, px(1), 0, px(1))
        }
        dashRamSub = TextView(this).apply {
            text = "-- / -- GB"
            setTextColor(TEXT_SEC)
            textSize = 9f
            typeface = Typeface.MONOSPACE
            setPadding(0, 0, 0, px(5))
        }
        val ramBarRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(5))
        }
        dashRamFillGreen = View(this).apply {
            setBackgroundColor(GREEN)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 50f)
        }
        dashRamFillRed = View(this).apply {
            setBackgroundColor(DANGER)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 50f)
        }
        ramBarRow.addView(dashRamFillGreen)
        ramBarRow.addView(dashRamFillRed)
        ramCard.addView(dashRamValue)
        ramCard.addView(dashRamSub)
        ramCard.addView(ramBarRow)

        val cpuCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground()
            setPadding(px(9), px(8), px(9), px(7))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        cpuCard.addView(TextView(this).apply {
            text = "CPU & DISK"
            setTextColor(TEXT_SEC)
            textSize = 9f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
        })
        dashCpuValue = TextView(this).apply {
            text = "--%"
            setTextColor(ACCENT)
            textSize = 19f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, px(1), 0, px(1))
        }
        dashCpuSub = TextView(this).apply {
            text = "DISK -- GB FREE"
            setTextColor(TEXT_SEC)
            textSize = 9f
            typeface = Typeface.MONOSPACE
            setPadding(0, 0, 0, px(5))
        }
        val cpuBarRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(5))
        }
        dashCpuFillGreen = View(this).apply {
            setBackgroundColor(GREEN)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 50f)
        }
        dashCpuFillRed = View(this).apply {
            setBackgroundColor(DANGER)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 50f)
        }
        cpuBarRow.addView(dashCpuFillGreen)
        cpuBarRow.addView(dashCpuFillRed)
        cpuCard.addView(dashCpuValue)
        cpuCard.addView(dashCpuSub)
        cpuCard.addView(cpuBarRow)

        hwRow.addView(ramCard)
        hwRow.addView(cpuCard)
        dashCol.addView(hwRow)

        // 4) Trading Session Timer Card (Mon 05:30 IST -> Sat 05:30 IST active; Sat/Sun OFF)
        val tradeCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground()
            setPadding(px(9), px(8), px(9), px(7))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = gap }
        }
        val tradeHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        dashTradeState = TextView(this).apply {
            text = "TRADING · READING"
            setTextColor(GREEN)
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        dashTradeCountdown = TextView(this).apply {
            text = "00:00:00"
            setTextColor(TEXT_PRI)
            textSize = 14f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
        }
        tradeHead.addView(dashTradeState)
        tradeHead.addView(dashTradeCountdown)

        dashTradeSub = TextView(this).apply {
            text = "MON 05:30 → SAT 05:30 IST"
            setTextColor(TEXT_SEC)
            textSize = 9f
            typeface = Typeface.MONOSPACE
            setPadding(0, px(2), 0, px(5))
        }
        val tradeBarRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(5))
        }
        dashTradeFillGreen = View(this).apply {
            setBackgroundColor(GREEN)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 50f)
        }
        dashTradeFillRed = View(this).apply {
            setBackgroundColor(DANGER)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 50f)
        }
        tradeBarRow.addView(dashTradeFillGreen)
        tradeBarRow.addView(dashTradeFillRed)
        tradeCard.addView(tradeHead)
        tradeCard.addView(dashTradeSub)
        tradeCard.addView(tradeBarRow)
        dashCol.addView(tradeCard)

        // 5) Lockable Daily Routine Tracker Card (with joint green/red completion bar)
        val routineCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground()
            setPadding(px(9), px(8), px(9), px(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = gap }
        }
        val routineHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = px(4) }
        }
        dashRoutineCount = TextView(this).apply {
            text = "DAILY ROUTINE · 0/${routineItems.size}"
            setTextColor(ACCENT)
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        dashRoutineLockBtn = makeBtn("UNLOCKED", BG, GREEN) {
            routineLocked = !routineLocked
            persistRoutineState()
            renderRoutineGrid()
        }
        routineHead.addView(dashRoutineCount)
        routineHead.addView(dashRoutineLockBtn)

        val routineBarRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(5)).apply {
                bottomMargin = px(6)
            }
        }
        dashRoutineFillGreen = View(this).apply {
            setBackgroundColor(GREEN)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }
        dashRoutineFillRed = View(this).apply {
            setBackgroundColor(DANGER)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 99f)
        }
        routineBarRow.addView(dashRoutineFillGreen)
        routineBarRow.addView(dashRoutineFillRed)

        dashRoutineGrid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        routineCard.addView(routineHead)
        routineCard.addView(routineBarRow)
        routineCard.addView(dashRoutineGrid)
        dashCol.addView(routineCard)

        loadRoutineState()
        renderRoutineGrid()

        // 6) Bottom Live Voice Telemetry Strip (glanceable last heard + last action)
        val voiceCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground()
            setPadding(px(9), px(7), px(9), px(7))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        dashHeardLine = TextView(this).apply {
            text = "HEARD: (listening)"
            setTextColor(ACCENT)
            textSize = 10f
            typeface = Typeface.MONOSPACE
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        dashResultLine = TextView(this).apply {
            text = "AUTO · FASTEST O(1) READY"
            setTextColor(TEXT_SEC)
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, px(2), 0, 0)
        }
        voiceCard.addView(dashHeardLine)
        voiceCard.addView(dashResultLine)
        dashCol.addView(voiceCard)

        // ---- 2. Unified All-in-One Tasks Screen (single flat list, zero category filters, zero mode toggles) ----
        settingsView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG)
            setPadding(px(8), px(34), px(8), px(8))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val btnBack = makeBtn("← DASH", TEXT_PRI, SURFACE) {
            setSettingsVisible(false)
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).apply {
                marginStart = 0
                marginEnd = px(4)
            }
        }
        val title = TextView(this).apply {
            text = "ALL TASKS"
            setTextColor(ACCENT)
            textSize = 13.5f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        btnVoiceToggle = makeBtn("MIC:ON", BG, ACCENT) { toggleVoiceEngine() }
        val btnRefresh = makeBtn("SYNC", TEXT_PRI, SURFACE) {
            CommandRegistry.refreshPreWarmedApps(this)
            reloadCommands()
            FastVoiceService.refreshCommands()
            resultLine.text = "Synced all multi-step tasks, settings & apps"
        }
        head.addView(btnBack)
        head.addView(title)
        head.addView(btnVoiceToggle)
        head.addView(btnRefresh)
        settingsView.addView(head)

        val statusBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = px(4)
                bottomMargin = px(3)
            }
        }
        summaryLine = TextView(this).apply {
            setTextColor(TEXT_SEC)
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        statusBar.addView(summaryLine)

        heardLine = TextView(this).apply {
            setTextColor(ACCENT)
            setBackgroundColor(ROW_ALT)
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setPadding(px(8), px(4), px(8), px(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = px(3) }
        }
        resultLine = TextView(this).apply {
            text = "Say any command or new multi-step phrase to teach Gemini live"
            setTextColor(TEXT_PRI)
            setBackgroundColor(SURFACE)
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setPadding(px(8), px(4), px(8), px(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = px(5) }
        }
        settingsView.addView(statusBar)
        settingsView.addView(heardLine)
        settingsView.addView(resultLine)

        val searchBox = EditText(this).apply {
            hint = "Search all tasks, phrases, apps, toggles..."
            setHintTextColor(TEXT_SEC)
            setTextColor(TEXT_PRI)
            setBackgroundColor(SURFACE)
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setSingleLine(true)
            setPadding(px(9), px(7), px(9), px(7))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                px(36)
            ).apply { bottomMargin = px(4) }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    searchQuery = s?.toString()?.trim()?.lowercase(Locale.US).orEmpty()
                    renderList()
                }
                override fun afterTextChanged(s: Editable?) {}
            })
        }
        settingsView.addView(searchBox)

        listContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply {
            addView(listContainer)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        settingsView.addView(scroll)

        root.addView(homeView)
        root.addView(settingsView)
        setContentView(root)
    }

    private fun buildOrb(): ArmedOrbView = ArmedOrbView(this).apply {
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        setOnClickListener {
            if (!FastVoiceService.isRunning) ensureMicAndStartVoice()
        }
        orb = this
    }

    private fun ensureMicAndStartVoice() {
        val missing = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), 301)
            return
        }
        FastVoiceService.startSafely(this)
        window.decorView.postDelayed({ updateSummary() }, 250L)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 301) {
            FastVoiceService.startSafely(this)
            updateSummary()
        }
    }

    private fun refreshSystemBadgesAsync() {
        execPool.execute {
            cachedShizukuReady = TwoStepCommands.isShizukuReady()
            runOnUiThread { updateSummary() }
        }
    }

    private fun reloadCommands() {
        execPool.execute {
            val loaded = TwoStepCommands.fetchAll(this)
            cachedShizukuReady = TwoStepCommands.isShizukuReady()
            runOnUiThread {
                twoStepItems = loaded
                refreshSavedMultiStepList()
                updateSummary()
                if (showingSettings) renderList()
            }
        }
    }

    private fun updateClockAndTelemetry() {
        val now = Date()
        val hhmmss = timeFmt.format(now)
        val dayStr = dayFmt.format(now)
        val dateStr = dateFmt.format(now)
        if (dashTimeView.text != hhmmss) dashTimeView.text = hhmmss
        if (dashDayView.text != dayStr) dashDayView.text = dayStr
        if (dashDateView.text != dateStr) dashDateView.text = dateStr

        val batIntent = runCatching { registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }.getOrNull()
        if (batIntent != null) {
            val lvl = batIntent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = batIntent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
            val pct = if (lvl >= 0) (lvl * 100 / scale).coerceIn(0, 100) else 0
            val status = batIntent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
            val tempC = batIntent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10f
            dashBatValue.text = "$pct%"
            dashBatValue.setTextColor(if (pct >= 25 || charging) GREEN else DANGER)
            val chgTag = if (charging) "CHARGING" else "BATTERY"
            dashBatSub.text = "$chgTag · ${"%.1f".format(Locale.US, tempC)}°C"
            (dashBatFillGreen.layoutParams as LinearLayout.LayoutParams).weight = pct.toFloat().coerceAtLeast(0.5f)
            (dashBatFillRed.layoutParams as LinearLayout.LayoutParams).weight = (100 - pct).toFloat().coerceAtLeast(0.5f)
            dashBatFillGreen.requestLayout()
        }

        val netLabel = readNetworkLabel()
        dashNetValue.text = netLabel
        dashNetValue.setTextColor(if (netLabel == "OFFLINE") DANGER else GREEN)

        updateHardwareCards()
        updateTradingTimerCard()
    }

    private fun updateHardwareCards() {
        // RAM telemetry
        runCatching {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return@runCatching
            val mi = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            val totalGb = mi.totalMem / 1_073_741_824.0
            val availGb = mi.availMem / 1_073_741_824.0
            val usedGb = (totalGb - availGb).coerceAtLeast(0.0)
            val freePct = ((availGb / totalGb.coerceAtLeast(0.1)) * 100.0).toInt().coerceIn(0, 100)
            val usedPct = (100 - freePct).coerceIn(0, 100)
            dashRamValue.text = "$usedPct% USED"
            dashRamValue.setTextColor(if (usedPct <= 80) GREEN else DANGER)
            dashRamSub.text = "${"%.1f".format(Locale.US, usedGb)} / ${"%.1f".format(Locale.US, totalGb)} GB"
            (dashRamFillGreen.layoutParams as LinearLayout.LayoutParams).weight = freePct.toFloat().coerceAtLeast(0.5f)
            (dashRamFillRed.layoutParams as LinearLayout.LayoutParams).weight = usedPct.toFloat().coerceAtLeast(0.5f)
            dashRamFillGreen.requestLayout()
        }

        // CPU frequency scale + Storage free
        val cpuPct = readCpuFreqLoadPct()
        val freeDiskGb = runCatching {
            val st = StatFs(Environment.getDataDirectory().path)
            st.availableBytes / 1_073_741_824.0
        }.getOrDefault(0.0)
        val idlePct = (100 - cpuPct).coerceIn(0, 100)
        dashCpuValue.text = "$cpuPct% CPU"
        dashCpuValue.setTextColor(if (cpuPct <= 75) ACCENT else DANGER)
        dashCpuSub.text = "DISK ${"%.1f".format(Locale.US, freeDiskGb)} GB FREE"
        (dashCpuFillGreen.layoutParams as LinearLayout.LayoutParams).weight = idlePct.toFloat().coerceAtLeast(0.5f)
        (dashCpuFillRed.layoutParams as LinearLayout.LayoutParams).weight = cpuPct.toFloat().coerceAtLeast(0.5f)
        dashCpuFillGreen.requestLayout()
    }

    private fun readCpuFreqLoadPct(): Int {
        return runCatching {
            val cores = Runtime.getRuntime().availableProcessors().coerceIn(1, 16)
            var sumRatio = 0.0
            var counted = 0
            for (i in 0 until cores) {
                val curFile = File("/sys/devices/system/cpu/cpu$i/cpufreq/scaling_cur_freq")
                val maxFile = File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq")
                if (!curFile.canRead() || !maxFile.canRead()) continue
                val cur = curFile.readText().trim().toLongOrNull() ?: continue
                val max = maxFile.readText().trim().toLongOrNull() ?: continue
                if (max > 0L) {
                    sumRatio += (cur.toDouble() / max.toDouble()).coerceIn(0.0, 1.0)
                    counted++
                }
            }
            if (counted > 0) ((sumRatio / counted) * 100.0).toInt().coerceIn(1, 100) else 25
        }.getOrDefault(25)
    }

    private fun updateTradingTimerCard() {
        val cal = Calendar.getInstance(istZone)
        val dow = cal.get(Calendar.DAY_OF_WEEK) // Sun=1, Mon=2 .. Sat=7
        val dayFromMon = (dow - Calendar.MONDAY + 7) % 7 // Mon=0 .. Fri=4, Sat=5, Sun=6
        val secInDay = cal.get(Calendar.HOUR_OF_DAY) * 3600L + cal.get(Calendar.MINUTE) * 60L + cal.get(Calendar.SECOND)
        val weekSec = dayFromMon * 86400L + secInDay

        val openSec = 5L * 3600L + 30L * 60L                // Mon 05:30 IST
        val closeSec = 5L * 86400L + 5L * 3600L + 30L * 60L // Sat 05:30 IST
        val totalWeekSec = 7L * 86400L

        val isActive = weekSec in openSec until closeSec
        val remainingSec: Long
        val progressPct: Int

        if (isActive) {
            remainingSec = closeSec - weekSec
            val activeTotal = closeSec - openSec // 120h
            progressPct = (((weekSec - openSec) * 100L) / activeTotal).toInt().coerceIn(1, 99)
            val hrMin = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
            val fxDesk = when {
                hrMin in 330 until 750 -> "TOKYO / ASIA"
                hrMin in 750 until 1050 -> "LONDON OPEN"
                hrMin in 1050 until 1320 -> "LONDON + NY PEAK"
                else -> "NEW YORK"
            }
            dashTradeState.text = "ACTIVE · $fxDesk"
            dashTradeState.setTextColor(GREEN)
            dashTradeSub.text = "ENDS SAT 05:30 IST · $progressPct% WEEK DONE"
        } else {
            remainingSec = if (weekSec >= closeSec) (totalWeekSec - weekSec) + openSec else (openSec - weekSec)
            val offTotal = totalWeekSec - (closeSec - openSec) // 48h weekend
            val offElapsed = (offTotal - remainingSec).coerceAtLeast(0L)
            progressPct = ((offElapsed * 100L) / offTotal.coerceAtLeast(1L)).toInt().coerceIn(1, 99)
            dashTradeState.text = "WEEKEND OFF · REST"
            dashTradeState.setTextColor(DANGER)
            dashTradeSub.text = "RESUMES MON 05:30 IST · NO TRADE/CODE"
        }

        val d = remainingSec / 86400L
        val h = (remainingSec % 86400L) / 3600L
        val m = (remainingSec % 3600L) / 60L
        val s = remainingSec % 60L
        dashTradeCountdown.text = if (d > 0L) {
            "${d}d %02d:%02d:%02d".format(Locale.US, h, m, s)
        } else {
            "%02d:%02d:%02d".format(Locale.US, h, m, s)
        }

        val greenW = if (isActive) (100 - progressPct).toFloat() else progressPct.toFloat()
        val redW = (100f - greenW)
        (dashTradeFillGreen.layoutParams as LinearLayout.LayoutParams).weight = greenW.coerceAtLeast(0.5f)
        (dashTradeFillRed.layoutParams as LinearLayout.LayoutParams).weight = redW.coerceAtLeast(0.5f)
        dashTradeFillGreen.requestLayout()
    }

    private fun loadRoutineState() {
        val prefs = getSharedPreferences("vani_routine_v1", Context.MODE_PRIVATE)
        val todayKey = dayKeyFmt.format(Date())
        val savedDay = prefs.getString("day_key", "")
        routineDone.clear()
        if (savedDay != todayKey) {
            routineLocked = false
            routineItems.forEach { routineDone[it.key] = false }
            persistRoutineState()
        } else {
            routineLocked = prefs.getBoolean("locked", false)
            routineItems.forEach { routineDone[it.key] = prefs.getBoolean("item_${it.key}", false) }
        }
    }

    private fun persistRoutineState() {
        val prefs = getSharedPreferences("vani_routine_v1", Context.MODE_PRIVATE)
        prefs.edit().apply {
            putString("day_key", dayKeyFmt.format(Date()))
            putBoolean("locked", routineLocked)
            routineItems.forEach { putBoolean("item_${it.key}", routineDone[it.key] == true) }
        }.apply()
    }

    private fun renderRoutineGrid() {
        dashRoutineGrid.removeAllViews()
        val gap = px(2).coerceAtLeast(2)
        val doneCount = routineItems.count { routineDone[it.key] == true }
        val total = routineItems.size.coerceAtLeast(1)
        val pct = (doneCount * 100) / total

        dashRoutineCount.text = "DAILY ROUTINE · $doneCount/$total ($pct%)"
        dashRoutineLockBtn.text = if (routineLocked) "LOCKED" else "UNLOCKED"
        dashRoutineLockBtn.setBackgroundColor(if (routineLocked) DANGER else GREEN)
        dashRoutineLockBtn.setTextColor(if (routineLocked) TEXT_PRI else BG)

        (dashRoutineFillGreen.layoutParams as LinearLayout.LayoutParams).weight = pct.toFloat().coerceAtLeast(0.5f)
        (dashRoutineFillRed.layoutParams as LinearLayout.LayoutParams).weight = (100 - pct).toFloat().coerceAtLeast(0.5f)
        dashRoutineFillGreen.requestLayout()

        // Render compact 3-column x 2-row grid with 2px uniform spacing
        var idx = 0
        while (idx < routineItems.size) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = gap }
            }
            for (c in 0 until 3) {
                val entry = routineItems.getOrNull(idx + c) ?: continue
                val isDone = routineDone[entry.key] == true
                val chip = Button(this).apply {
                    text = if (isDone) "✓ ${entry.label}" else entry.label
                    setTextColor(if (isDone) BG else TEXT_PRI)
                    setBackgroundColor(if (isDone) GREEN else ROW_ALT)
                    textSize = 9.5f
                    typeface = Typeface.MONOSPACE
                    setTypeface(typeface, Typeface.BOLD)
                    minHeight = 0
                    minimumHeight = 0
                    minWidth = 0
                    minimumWidth = 0
                    setPadding(px(4), px(6), px(4), px(6))
                    layoutParams = LinearLayout.LayoutParams(0, px(30), 1f).apply {
                        if (c < 2) marginEnd = gap
                    }
                    setOnClickListener {
                        if (routineLocked) return@setOnClickListener
                        routineDone[entry.key] = !isDone
                        persistRoutineState()
                        renderRoutineGrid()
                    }
                }
                row.addView(chip)
            }
            dashRoutineGrid.addView(row)
            idx += 3
        }
    }

    private fun readNetworkLabel(): String {
        return runCatching {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return "OFFLINE"
            val net = cm.activeNetwork ?: return "OFFLINE"
            val caps = cm.getNetworkCapabilities(net) ?: return "OFFLINE"
            when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WI-FI"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "MOBILE DATA"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ETHERNET"
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) -> "ONLINE"
                else -> "OFFLINE"
            }
        }.getOrDefault("OFFLINE")
    }

    private fun updateLiveStatus() {
        val voiceOn = FastVoiceService.isRunning
        val hasErr = FastVoiceService.lastError.isNotBlank()
        val geminiOn = GeminiLearnerService.isSessionActive() || GeminiLiveVoiceSession.isActive
        val activeTask = GeminiLearnerService.activeSession?.triggerName.orEmpty()
        orb?.mode = when {
            hasErr || !voiceOn -> ArmedOrbView.Mode.OFF
            geminiOn -> ArmedOrbView.Mode.LIVE
            else -> ArmedOrbView.Mode.ARMED
        }

        val badgeTxt = when {
            hasErr -> "ERR · ${FastVoiceService.lastError}"
            !voiceOn -> "VOICE OFF"
            geminiOn -> if (activeTask.isNotEmpty()) "AUTO · GEMINI ($activeTask)" else "AUTO · GEMINI LIVE"
            else -> "GEMINI READY"
        }
        if (dashEngineBadge.text != badgeTxt) {
            dashEngineBadge.text = badgeTxt
            dashEngineBadge.setTextColor(
                when {
                    hasErr || !voiceOn -> DANGER
                    geminiOn -> ACCENT
                    else -> GREEN
                }
            )
        }

        val hTxt = "HEARD: ${FastVoiceService.lastHeard}"
        if (dashHeardLine.text != hTxt) dashHeardLine.text = hTxt
        val execTxt = if (geminiOn) GeminiLearnerService.lastStatus else FastVoiceService.lastExecution
        if (dashResultLine.text != execTxt) dashResultLine.text = execTxt

        if (showingSettings) {
            val errPart = if (hasErr) " [${FastVoiceService.lastError}]" else ""
            val hLine = "HEARD (${FastVoiceService.engineLabel}): \"${FastVoiceService.lastHeard}\"$errPart"
            if (heardLine.text != hLine) heardLine.text = hLine
            if (resultLine.text != execTxt) resultLine.text = execTxt
        }
    }

    private fun updateSummary() {
        updateLiveStatus()
        val voiceOn = FastVoiceService.isRunning
        val a11y = if (MyAccessibilityService.isRunning) "OK" else "OFF"
        val shizuku = if (cachedShizukuReady) "OK" else "OFF"
        val total = multiStepTasks.size + twoStepItems.size

        dashNetSub.text = "A11Y:$a11y · SHIZ:$shizuku"
        dashTasksCount.text = "TASKS:$total (${multiStepTasks.size} MULTI · ${twoStepItems.size} FAST)"

        btnVoiceToggle.text = if (voiceOn) "MIC:ON" else "MIC:OFF"
        btnVoiceToggle.setBackgroundColor(if (voiceOn) GREEN else DANGER)
        btnVoiceToggle.setTextColor(if (voiceOn) BG else TEXT_PRI)

        summaryLine.text = "ALL:$total (${multiStepTasks.size} MULTI · ${twoStepItems.size} 2-STEP) | A11Y:$a11y SHIZ:$shizuku"
    }

    private fun renderList() {
        listContainer.removeAllViews()
        var rowIndex = 0

        val filteredMulti = multiStepTasks.filter { rec ->
            if (searchQuery.isEmpty()) true
            else rec.allPhrases().any { it.contains(searchQuery) } ||
                rec.preWarmedAction.compactLabel().lowercase(Locale.US).contains(searchQuery)
        }
        for (rec in filteredMulti) {
            listContainer.addView(buildMultiStepRow(rec, rowIndex++))
        }

        val filteredTwoStep = twoStepItems.filter { item ->
            searchQuery.isEmpty() ||
                item.name.lowercase(Locale.US).contains(searchQuery) ||
                item.subtitle.lowercase(Locale.US).contains(searchQuery) ||
                item.aliases.any { it.lowercase(Locale.US).contains(searchQuery) }
        }
        for (item in filteredTwoStep) {
            listContainer.addView(buildTwoStepRow(item, rowIndex++))
        }

        if (rowIndex == 0) {
            listContainer.addView(TextView(this).apply {
                text = "No matching tasks — speak any new command to teach Gemini"
                setTextColor(TEXT_SEC)
                typeface = Typeface.MONOSPACE
                textSize = 11f
                setPadding(px(8), px(16), px(8), px(16))
            })
        }
    }

    private fun buildMultiStepRow(rec: CommandRecord, idx: Int): View {
        val steps = (rec.preWarmedAction as? ActionSpec.RecordedMacroAction)?.steps.orEmpty()
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(if (idx % 2 == 0) BG else ROW_ALT)
            setPadding(px(8), px(7), px(4), px(7))
        }

        val infoCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        infoCol.addView(TextView(this).apply {
            text = "⚡ ${rec.triggerName}  [${steps.size} steps]"
            setTextColor(GREEN)
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
        })
        infoCol.addView(TextView(this).apply {
            text = steps.joinToString(" → ") { it.summary() }.ifBlank { rec.preWarmedAction.compactLabel() }
            setTextColor(TEXT_PRI)
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
        })
        val phrases = rec.allPhrases()
        infoCol.addView(TextView(this).apply {
            text = "VOICES(${phrases.size}): ${phrases.joinToString(" · ")}"
            setTextColor(TEXT_SEC)
            textSize = 9f
            typeface = Typeface.MONOSPACE
        })
        row.addView(infoCol)

        row.addView(makeBtn("RUN", BG, GREEN) {
            resultLine.text = "Running multi-step: ${rec.triggerName} ..."
            CommandRouter.dispatchSavedCommandFast(this, rec, rec.triggerName) { ok, detail, ms ->
                runOnUiThread {
                    resultLine.text = "${if (ok) "OK" else "FAIL"} [MULTI ${ms}ms] ${rec.triggerName} -> $detail"
                }
            }
        })
        row.addView(makeBtn("+VOX", ACCENT, SURFACE) { showManageVoicesDialog(rec) })
        row.addView(makeBtn("✕", DANGER, SURFACE) {
            CommandRegistry.deleteCommand(rec.id)
            FastVoiceService.refreshCommands()
        })
        return row
    }

    private fun buildTwoStepRow(item: TwoStepItem, idx: Int): View {
        val state = runCatching { item.readState(this) }.getOrNull()
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(if (idx % 2 == 0) BG else ROW_ALT)
            setPadding(px(8), px(7), px(4), px(7))
        }

        val infoCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val stateSuffix = when (state) {
            true -> " [ON]"
            false -> " [OFF]"
            null -> ""
        }
        infoCol.addView(TextView(this).apply {
            text = "${item.name}$stateSuffix"
            setTextColor(if (state == true) ACCENT else TEXT_PRI)
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
        })
        infoCol.addView(TextView(this).apply {
            text = item.subtitle
            setTextColor(TEXT_SEC)
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
        })
        row.addView(infoCol)

        val posLabel = if (item.kind == TwoStepKind.ON_OFF) "ON" else "OPEN"
        val negLabel = if (item.kind == TwoStepKind.ON_OFF) "OFF" else "CLOSE"

        val posBg = if (state == true) GREEN else SURFACE
        val posFg = if (state == true) BG else GREEN
        val negBg = if (state == false) OFF_BG else SURFACE
        val negFg = if (state == false) DANGER else TEXT_PRI

        row.addView(makeBtn(posLabel, posFg, posBg) { runItem(item, true) })
        row.addView(makeBtn(negLabel, negFg, negBg) { runItem(item, false) })
        return row
    }

    private fun showBenchReport(report: String) {
        val body = report.ifBlank { "No bench report yet. Tap COMPLEX first." }
        val tv = TextView(this).apply {
            text = body
            setTextColor(TEXT_PRI)
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(px(10), px(8), px(10), px(8))
        }
        val sv = ScrollView(this).apply {
            setBackgroundColor(BG)
            addView(tv)
        }
        AlertDialog.Builder(this)
            .setTitle("Bench Report")
            .setView(sv)
            .setPositiveButton("Copy") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("bench_report", body))
                resultLine.text = "Bench report copied (${body.length} chars)"
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showTeachPromptDialog() {
        val input = EditText(this).apply {
            hint = "Voice phrase (e.g. open camera click picture)"
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle("Teach New Multi-Step Task")
            .setMessage("Start Gemini Voice Live guide. Gemini executes only what you guide, then saves it to bare-metal O(1) list.")
            .setView(input)
            .setPositiveButton("Start Teach") { _, _ ->
                val phrase = input.text?.toString()?.trim().orEmpty()
                if (phrase.isNotEmpty()) {
                    GeminiLearnerService.startManualTeachSession(this, phrase)
                    moveTaskToBack(true)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showManageVoicesDialog(rec: CommandRecord) {
        val input = EditText(this).apply {
            hint = "Add voice phrases (comma separated)"
            setSingleLine(true)
        }
        val existing = rec.allPhrases().joinToString("\n• ", prefix = "• ")
        AlertDialog.Builder(this)
            .setTitle("Voice Commands: ${rec.triggerName}")
            .setMessage("Bound voice phrases (all trigger at O(1) speed):\n$existing\n\nAdd more phrases separated by commas:")
            .setView(input)
            .setPositiveButton("Bind Phrases") { _, _ ->
                val raw = input.text?.toString().orEmpty()
                val extras = raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                if (extras.isNotEmpty()) {
                    CommandRegistry.addVoiceAliases(rec.id, extras)
                    FastVoiceService.refreshCommands()
                    resultLine.text = "Bound ${extras.size} new voice phrase(s) to '${rec.triggerName}'"
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun runItem(item: TwoStepItem, turnOnOrOpen: Boolean) {
        val verb = if (item.kind == TwoStepKind.ON_OFF) {
            if (turnOnOrOpen) "ON" else "OFF"
        } else {
            if (turnOnOrOpen) "OPEN" else "CLOSE"
        }
        resultLine.text = "Running: ${item.name} $verb ..."
        execPool.execute {
            val res = TwoStepCommands.execute(this, item, turnOnOrOpen)
            runOnUiThread {
                val status = if (res.ok) "OK" else "FAIL"
                resultLine.text = "$status [${res.method}, ${res.latencyMs}ms] ${item.name} $verb -> ${res.detail}"
                window.decorView.postDelayed({ renderList() }, 250L)
            }
        }
    }

    private fun makeBtn(
        label: String,
        fg: Int,
        bg: Int,
        weight: Float = 0f,
        onClick: () -> Unit
    ): Button = Button(this).apply {
        text = label
        setTextColor(fg)
        setBackgroundColor(bg)
        textSize = 10f
        typeface = Typeface.MONOSPACE
        setTypeface(typeface, Typeface.BOLD)
        minHeight = 0
        minimumHeight = 0
        minWidth = 0
        minimumWidth = 0
        setPadding(px(8), px(6), px(8), px(6))
        layoutParams = if (weight > 0f) {
            LinearLayout.LayoutParams(0, px(34), weight).apply { marginEnd = px(4) }
        } else {
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, px(30)).apply { marginStart = px(4) }
        }
        setOnClickListener { onClick() }
    }
}