package com.selfpatch.app

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.Editable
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
import com.selfpatch.app.fastvoice.CommandRegistry
import com.selfpatch.app.fastvoice.FastVoiceService
import com.selfpatch.app.fastvoice.TwoStepCategory
import com.selfpatch.app.fastvoice.TwoStepCommands
import com.selfpatch.app.fastvoice.TwoStepItem
import com.selfpatch.app.fastvoice.TwoStepKind
import com.selfpatch.app.ui.VoiceOrbView
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 2-Step Commands control surface with live zero-training voice triggering.
 */
class MainActivity : Activity() {

    private enum class FilterTab { ALL, ON_OFF, OPEN_CLOSE }

    companion object {
        private val BG = Color.parseColor("#0B0E14")
        private val SURFACE = Color.parseColor("#131822")
        private val ROW_ALT = Color.parseColor("#10151F")
        private val ACCENT = Color.parseColor("#00F5D4")
        private val OFF_BG = Color.parseColor("#1F2633")
        private val WARN = Color.parseColor("#FFD166")
        private val DANGER = Color.parseColor("#FF4D6D")
        private val TEXT_PRI = Color.parseColor("#EEF2F6")
        private val TEXT_SEC = Color.parseColor("#8B949E")
    }

    private var dp = 1f
    private val execPool = Executors.newSingleThreadExecutor { r ->
        Thread(r, "TwoStepExec").apply { isDaemon = true }
    }

    private var allItems: List<TwoStepItem> = emptyList()
    private var activeTab = FilterTab.ALL
    private var searchQuery = ""
    private var lastSeenExecSeq = -1L
    private var showingSettings = false
    @Volatile private var cachedShizukuReady = false
    private var cachedOnOffCount = 0
    private var cachedOpenCloseCount = 0

    private lateinit var homeView: LinearLayout
    private lateinit var settingsView: LinearLayout
    private lateinit var voiceOrb: VoiceOrbView
    private lateinit var orbStatusLine: TextView
    private lateinit var orbHeardLine: TextView
    private lateinit var orbResultLine: TextView

    private lateinit var btnVoiceToggle: Button
    private lateinit var summaryLine: TextView
    private lateinit var heardLine: TextView
    private lateinit var resultLine: TextView
    private lateinit var tabAll: Button
    private lateinit var tabOnOff: Button
    private lateinit var tabOpenClose: Button
    private lateinit var listContainer: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        dp = resources.displayMetrics.density

        buildLayout()
        ensureMicAndStartVoice()

        execPool.execute {
            CommandRegistry.init(this)
            val loaded = TwoStepCommands.fetchAll(this)
            val shiz = TwoStepCommands.isShizukuReady()
            runOnUiThread {
                allItems = loaded
                cachedOnOffCount = loaded.count { it.kind == TwoStepKind.ON_OFF }
                cachedOpenCloseCount = loaded.count { it.kind == TwoStepKind.OPEN_CLOSE }
                cachedShizukuReady = shiz
                updateSummary()
                if (showingSettings) renderList()
            }
        }

        FastVoiceService.onUiUpdate = {
            runOnUiThread {
                updateLiveStatus()
                val curSeq = FastVoiceService.execSeq.get()
                if (curSeq != lastSeenExecSeq) {
                    lastSeenExecSeq = curSeq
                    voiceOrb.triggerPulse()
                    if (showingSettings) {
                        window.decorView.postDelayed({ renderList() }, 200L)
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshSystemBadgesAsync()
        updateLiveStatus()
        if (showingSettings) renderList()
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
        FastVoiceService.onUiUpdate = null
        super.onDestroy()
    }

    private fun px(v: Int): Int = (v * dp).toInt()

    private fun setSettingsVisible(show: Boolean) {
        showingSettings = show
        homeView.visibility = if (show) View.GONE else View.VISIBLE
        settingsView.visibility = if (show) View.VISIBLE else View.GONE
        if (show) renderList()
        updateSummary()
    }

    private fun toggleVoiceEngine() {
        if (FastVoiceService.isRunning) {
            FastVoiceService.stop(this)
        } else {
            ensureMicAndStartVoice()
        }
        voiceOrb.triggerPulse()
        window.decorView.postDelayed({ updateSummary() }, 250L)
    }

    private fun pillBackground(fill: Int, stroke: Int, radiusDp: Float = 18f): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            setStroke(px(1).coerceAtLeast(2), stroke)
            cornerRadius = radiusDp * dp
        }

    private fun buildLayout() {
        val root = FrameLayout(this).apply {
            setBackgroundColor(BG)
        }

        // ---- 1. Home Screen: Centered Voice Orb + Settings Button ----
        homeView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG)
            setPadding(px(16), px(38), px(16), px(22))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        val homeTop = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val brandTitle = TextView(this).apply {
            text = "VANI"
            setTextColor(ACCENT)
            textSize = 15f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            letterSpacing = 0.14f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnSettings = Button(this).apply {
            text = "⚙ SETTINGS"
            setTextColor(TEXT_PRI)
            background = pillBackground(SURFACE, Color.parseColor("#263244"), 18f)
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            minHeight = 0
            minimumHeight = 0
            minWidth = 0
            minimumWidth = 0
            setPadding(px(14), px(8), px(14), px(8))
            setOnClickListener { setSettingsVisible(true) }
        }
        homeTop.addView(brandTitle)
        homeTop.addView(btnSettings)
        homeView.addView(homeTop)

        val orbStage = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        voiceOrb = VoiceOrbView(this).apply {
            layoutParams = LinearLayout.LayoutParams(px(230), px(230))
            setOnClickListener { toggleVoiceEngine() }
        }
        orbStatusLine = TextView(this).apply {
            text = "LISTENING"
            setTextColor(ACCENT)
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            letterSpacing = 0.1f
            gravity = Gravity.CENTER
            setPadding(0, px(14), 0, px(4))
        }
        orbHeardLine = TextView(this).apply {
            text = "\"(listening...)\""
            setTextColor(TEXT_PRI)
            textSize = 13f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            setPadding(px(12), px(4), px(12), px(4))
        }
        orbStage.addView(voiceOrb)
        orbStage.addView(orbStatusLine)
        orbStage.addView(orbHeardLine)
        homeView.addView(orbStage)

        orbResultLine = TextView(this).apply {
            text = "Tap the orb to pause/resume · Tap Settings for all commands"
            setTextColor(TEXT_SEC)
            background = pillBackground(SURFACE, Color.parseColor("#1D2635"), 12f)
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            setPadding(px(12), px(10), px(12), px(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        homeView.addView(orbResultLine)

        // ---- 2. Settings & 2-Step Commands Screen (hidden until Settings tapped) ----
        settingsView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG)
            setPadding(px(10), px(34), px(10), px(10))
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
        val btnBack = makeBtn("← ORB", TEXT_PRI, SURFACE) {
            setSettingsVisible(false)
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).apply {
                marginStart = 0
                marginEnd = px(6)
            }
        }
        val title = TextView(this).apply {
            text = "SETTINGS"
            setTextColor(ACCENT)
            textSize = 14f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        btnVoiceToggle = makeBtn("MIC:ON", BG, ACCENT) { toggleVoiceEngine() }
        val btnRefresh = makeBtn("SYNC", TEXT_PRI, SURFACE) {
            CommandRegistry.refreshPreWarmedApps(this)
            reloadCommands()
            FastVoiceService.refreshCommands()
            resultLine.text = "Refreshed settings & installed apps"
        }
        head.addView(btnBack)
        head.addView(title)
        head.addView(btnVoiceToggle)
        head.addView(btnRefresh)
        settingsView.addView(head)

        summaryLine = TextView(this).apply {
            setTextColor(TEXT_SEC)
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setPadding(0, px(4), 0, px(2))
        }
        heardLine = TextView(this).apply {
            setTextColor(ACCENT)
            setBackgroundColor(Color.parseColor("#0F1722"))
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setPadding(px(8), px(5), px(8), px(5))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = px(4) }
        }
        resultLine = TextView(this).apply {
            text = "Say 'flash on', 'wifi off', 'open camera', 'close maps' or tap any row"
            setTextColor(TEXT_PRI)
            setBackgroundColor(SURFACE)
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setPadding(px(8), px(5), px(8), px(5))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = px(6) }
        }
        settingsView.addView(summaryLine)
        settingsView.addView(heardLine)
        settingsView.addView(resultLine)

        val tabs = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = px(6) }
        }
        tabAll = makeBtn("ALL", BG, ACCENT, weight = 1f) { setTab(FilterTab.ALL) }
        tabOnOff = makeBtn("ON / OFF", TEXT_PRI, SURFACE, weight = 1f) { setTab(FilterTab.ON_OFF) }
        tabOpenClose = makeBtn("OPEN / CLOSE", TEXT_PRI, SURFACE, weight = 1.15f) { setTab(FilterTab.OPEN_CLOSE) }
        tabs.addView(tabAll)
        tabs.addView(tabOnOff)
        tabs.addView(tabOpenClose)
        settingsView.addView(tabs)

        val searchBox = EditText(this).apply {
            hint = "Filter (e.g. wifi, flash, camera, maps)..."
            setHintTextColor(TEXT_SEC)
            setTextColor(TEXT_PRI)
            setBackgroundColor(SURFACE)
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setSingleLine(true)
            setPadding(px(10), px(8), px(10), px(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                px(36)
            ).apply { bottomMargin = px(6) }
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
                allItems = loaded
                cachedOnOffCount = loaded.count { it.kind == TwoStepKind.ON_OFF }
                cachedOpenCloseCount = loaded.count { it.kind == TwoStepKind.OPEN_CLOSE }
                updateSummary()
                if (showingSettings) renderList()
            }
        }
    }

    private fun setTab(tab: FilterTab) {
        activeTab = tab
        styleTab(tabAll, tab == FilterTab.ALL)
        styleTab(tabOnOff, tab == FilterTab.ON_OFF)
        styleTab(tabOpenClose, tab == FilterTab.OPEN_CLOSE)
        renderList()
    }

    private fun styleTab(btn: Button, selected: Boolean) {
        btn.setBackgroundColor(if (selected) ACCENT else SURFACE)
        btn.setTextColor(if (selected) BG else TEXT_PRI)
    }

    private fun updateLiveStatus() {
        val voiceOn = FastVoiceService.isRunning
        val hasErr = FastVoiceService.lastError.isNotBlank()
        voiceOrb.setOrbState(voiceOn, hasErr)

        val statusTxt = when {
            hasErr -> "ERROR · ${FastVoiceService.lastError}"
            voiceOn -> "LISTENING · ${FastVoiceService.engineLabel}"
            else -> "PAUSED · TAP ORB TO START"
        }
        if (orbStatusLine.text != statusTxt) {
            orbStatusLine.text = statusTxt
            orbStatusLine.setTextColor(
                when {
                    hasErr -> DANGER
                    voiceOn -> ACCENT
                    else -> TEXT_SEC
                }
            )
        }
        val heardTxt = "\"${FastVoiceService.lastHeard}\""
        if (orbHeardLine.text != heardTxt) orbHeardLine.text = heardTxt
        val execTxt = FastVoiceService.lastExecution
        if (orbResultLine.text != execTxt) orbResultLine.text = execTxt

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
        val sec = if (checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED) "OK" else "NO"
        val shizuku = if (cachedShizukuReady) "OK" else "OFF"

        btnVoiceToggle.text = if (voiceOn) "MIC:ON" else "MIC:OFF"
        btnVoiceToggle.setBackgroundColor(if (voiceOn) ACCENT else DANGER)
        btnVoiceToggle.setTextColor(if (voiceOn) BG else TEXT_PRI)

        summaryLine.text = "TOTAL:${allItems.size} ($cachedOnOffCount ON/OFF · $cachedOpenCloseCount OPEN/CLOSE) | A11Y:$a11y SEC:$sec SHIZ:$shizuku"
    }

    private fun renderList() {
        listContainer.removeAllViews()
        val filtered = allItems.filter { item ->
            val tabMatch = when (activeTab) {
                FilterTab.ALL -> true
                FilterTab.ON_OFF -> item.kind == TwoStepKind.ON_OFF
                FilterTab.OPEN_CLOSE -> item.kind == TwoStepKind.OPEN_CLOSE
            }
            val qMatch = searchQuery.isEmpty() ||
                item.name.lowercase(Locale.US).contains(searchQuery) ||
                item.subtitle.lowercase(Locale.US).contains(searchQuery)
            tabMatch && qMatch
        }

        if (filtered.isEmpty()) {
            listContainer.addView(TextView(this).apply {
                text = "No matching 2-step commands"
                setTextColor(TEXT_SEC)
                typeface = Typeface.MONOSPACE
                textSize = 11.5f
                setPadding(px(8), px(16), px(8), px(16))
            })
            return
        }

        var lastCategory: TwoStepCategory? = null
        filtered.forEachIndexed { idx, item ->
            if (item.category != lastCategory) {
                lastCategory = item.category
                listContainer.addView(makeSectionHeader(item.category))
            }
            listContainer.addView(buildRow(item, idx))
        }
    }

    private fun makeSectionHeader(cat: TwoStepCategory): TextView {
        val label = when (cat) {
            TwoStepCategory.SETTING -> "PHONE SETTINGS (ON / OFF)"
            TwoStepCategory.PANEL -> "SYSTEM PANELS (OPEN / CLOSE)"
            TwoStepCategory.APP -> "INSTALLED APPS (OPEN / CLOSE)"
        }
        return TextView(this).apply {
            text = label
            setTextColor(ACCENT)
            setBackgroundColor(SURFACE)
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setPadding(px(8), px(6), px(8), px(6))
        }
    }

    private fun buildRow(item: TwoStepItem, idx: Int): View {
        val state = runCatching { item.readState(this) }.getOrNull()
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(if (idx % 2 == 0) BG else ROW_ALT)
            setPadding(px(8), px(7), px(6), px(7))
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
            textSize = 12f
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

        val posBg = if (state == true) ACCENT else SURFACE
        val posFg = if (state == true) BG else ACCENT
        val negBg = if (state == false) OFF_BG else SURFACE
        val negFg = if (state == false) WARN else TEXT_PRI

        row.addView(makeBtn(posLabel, posFg, posBg) { runItem(item, true) })
        row.addView(makeBtn(negLabel, negFg, negBg) { runItem(item, false) })
        return row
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
        textSize = 10.5f
        typeface = Typeface.MONOSPACE
        setTypeface(typeface, Typeface.BOLD)
        minHeight = 0
        minimumHeight = 0
        minWidth = 0
        minimumWidth = 0
        setPadding(px(9), px(7), px(9), px(7))
        layoutParams = if (weight > 0f) {
            LinearLayout.LayoutParams(0, px(34), weight).apply { marginEnd = px(4) }
        } else {
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, px(32)).apply { marginStart = px(5) }
        }
        setOnClickListener { onClick() }
    }
}