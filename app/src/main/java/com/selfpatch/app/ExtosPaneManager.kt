package com.selfpatch.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File

class ExtosPaneManager(
    private val context: Context,
    private val hostContainer: FrameLayout,
    private val engine: PatchEngine,
    private val onSendToShell: (paneKey: String, msgJson: String, origin: String) -> Unit,
    private val onPaneUrlChanged: (paneKey: String, url: String, title: String) -> Unit,
    private val onPaneAction: (paneKey: String, action: String) -> Unit
) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val panes = LinkedHashMap<String, WebView>()
    private val paneContainers = LinkedHashMap<String, FrameLayout>()
    private val paneUrls = LinkedHashMap<String, String>()
    private val paneZooms = LinkedHashMap<String, Double>()
    private val adblockDomains = HashSet<String>()
    private val scriptCache = HashMap<String, String>()
    private val paneControls = LinkedHashMap<String, LinearLayout>()
    private val panePoBtns = LinkedHashMap<String, TextView>()
    private val dp = context.resources.displayMetrics.density
    @Volatile private var panesOnlyActive: Boolean = false
    @Volatile var focusedPaneKey: String = "top"

    init {
        loadAdblockRules()
    }

    private fun readUiFile(name: String): String {
        scriptCache[name]?.let { return it }
        val wsFile = File(engine.wsDir, "app/src/main/assets/ui/$name")
        val text = try {
            if (wsFile.exists()) wsFile.readText(Charsets.UTF_8)
            else context.assets.open("ui/$name").bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (_: Exception) {
            ""
        }
        scriptCache[name] = text
        return text
    }

    fun clearScriptCache() {
        scriptCache.clear()
        loadAdblockRules()
    }

    private fun loadAdblockRules() {
        adblockDomains.clear()
        try {
            val raw = readUiFile("adblock_rules.json")
            if (raw.isBlank()) return
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val cond = arr.optJSONObject(i)?.optJSONObject("condition") ?: continue
                val filter = cond.optString("urlFilter", "")
                if (filter.startsWith("||")) {
                    val dom = filter.removePrefix("||").substringBefore("^").substringBefore("/").lowercase()
                    if (dom.isNotBlank()) adblockDomains.add(dom)
                }
            }
        } catch (_: Exception) {}
    }

    private fun isBlockedByAdblock(req: WebResourceRequest): Boolean {
        if (req.isForMainFrame) return false
        val host = req.url?.host?.lowercase() ?: return false
        if (adblockDomains.contains(host)) return true
        var idx = host.indexOf('.')
        while (idx > 0) {
            val suffix = host.substring(idx + 1)
            if (adblockDomains.contains(suffix)) return true
            idx = host.indexOf('.', idx + 1)
        }
        return false
    }

    private fun hostMatches(host: String, vararg bases: String): Boolean {
        val h = host.lowercase()
        return bases.any { b -> h == b || h.endsWith(".$b") }
    }

    private fun patchOriginGuard(js: String): String {
        return js
            .replace("if (window === window.top) return;", "if (window === window.top && !window.__EXTOS_APK__) return;")
            .replace("if (window.top === window.self) return;", "if (window.top === window.self && !window.__EXTOS_APK__) return;")
            .replace("if (!anc || anc.length !== 1 || anc[0] !== extOrigin) return;", "if (!window.__EXTOS_APK__ && (!anc || anc.length !== 1 || anc[0] !== extOrigin)) return;")
            .replace("if (!anc || anc.length !== 1 || String(anc[0]).indexOf('chrome-extension://') !== 0) return;", "if (!window.__EXTOS_APK__ && (!anc || anc.length !== 1 || String(anc[0]).indexOf('chrome-extension://') !== 0)) return;")
            .replace("if (!ancestors || !ancestors.length) return;", "if (!window.__EXTOS_APK__ && (!ancestors || !ancestors.length)) return;")
            .replace("if (!isPane && !isNested) return;", "if (!window.__EXTOS_APK__ && !isPane && !isNested) return;")
    }

    private fun buildDocumentStartPrelude(paneKey: String): String {
        val swipeJs = patchOriginGuard(readUiFile("content-swipe.js"))
        val poBridgeJs = patchOriginGuard(readUiFile("content-po-bridge.js"))
        val poAuthJs = patchOriginGuard(readUiFile("content-po-auth.js"))
        return buildString {
            append("(function(){\n")
            append("  if (window.__EXTOS_APK_INIT__) return;\n")
            append("  window.__EXTOS_APK_INIT__ = true;\n")
            append("  window.__EXTOS_APK__ = true;\n")
            append("  window.__EXTOS_PANE_KEY__ = ").append(JSONObject.quote(paneKey)).append(";\n")
            append("  var EXT_ORIGIN = 'chrome-extension://extos-apk';\n")
            append("  window.chrome = window.chrome || {};\n")
            append("  window.chrome.runtime = window.chrome.runtime || {\n")
            append("    id: 'extos-apk',\n")
            append("    lastError: null,\n")
            append("    getURL: function(p){ return EXT_ORIGIN + '/' + String(p || '').replace(/^\\/+/, ''); },\n")
            append("    sendMessage: function(msg, cb){\n")
            append("      if (msg && msg.type === 'GET_PO_SESSION') {\n")
            append("        var s = '';\n")
            append("        try { s = window.ExtosPaneBridge ? window.ExtosPaneBridge.getPoSession(location.href) : ''; } catch(e){}\n")
            append("        if (typeof cb === 'function') setTimeout(function(){ cb({ ok: true, ci_session: s || '' }); }, 0);\n")
            append("        return;\n")
            append("      }\n")
            append("      if (typeof cb === 'function') setTimeout(function(){ cb({ ok: true }); }, 0);\n")
            append("    }\n")
            append("  };\n")
            append("  var fakeParent = {\n")
            append("    postMessage: function(data){\n")
            append("      try {\n")
            append("        if (window.ExtosPaneBridge) {\n")
            append("          window.ExtosPaneBridge.postToShell(window.__EXTOS_PANE_KEY__, JSON.stringify(data), location.origin || '*');\n")
            append("        }\n")
            append("      } catch(e){}\n")
            append("    }\n")
            append("  };\n")
            append("  function isRelayMsg(d){return !!(d && typeof d === 'object' && (d.splitViewTap || d.splitViewMenu || d.splitViewReady || d.trinityOS_pair || d.trinityOS_dir || d.trinityOS_trade || d.forecast || d.sigId || d.pair || d.aiReply || d.sendToAI || d.aiPaneReady || typeof d.nutsMode === 'boolean' || d.copyToClipboard || d.readClipboard));}\n")
            append("  if (window === window.top) {\n")
            append("    try { var origPM = window.postMessage.bind(window); window.postMessage = function(d, o){ if (isRelayMsg(d)) { fakeParent.postMessage(d); return; } origPM(d, o); }; } catch(e2){}\n")
            append("    window.addEventListener('message', function(e){ if (window.__EXTOS_FROM_SHELL__ || e.origin === EXT_ORIGIN) return; if (isRelayMsg(e.data)) { try { if (window.ExtosPaneBridge) window.ExtosPaneBridge.postToShell(window.__EXTOS_PANE_KEY__, JSON.stringify(e.data), e.origin || location.origin || '*'); } catch(err){} } }, true);\n")
            append("  }\n")
            append("  window.__extosFromShell = function(jsonStr){ try { var d = JSON.parse(jsonStr); var ev = new MessageEvent('message', { data: d, origin: EXT_ORIGIN }); try { Object.defineProperty(ev, 'source', { value: fakeParent, enumerable: true, configurable: true }); } catch(e1){} window.__EXTOS_FROM_SHELL__ = true; try { window.dispatchEvent(ev); } finally { window.__EXTOS_FROM_SHELL__ = false; } } catch(e){} };\n")
            append("  var h = (location.hostname || '').toLowerCase();\n")
            append("  if (h === 'po.trade' || h.endsWith('.po.trade') || h === 'pocketoption.com' || h.endsWith('.pocketoption.com')) {\n")
            append("    try { (function(){\n").append(poBridgeJs).append("\n})(); } catch(e){}\n")
            append("    try { (function(){\n").append(poAuthJs).append("\n})(); } catch(e){}\n")
            append("  }\n")
            append("  try { (function(){\n").append(swipeJs).append("\n})(); } catch(e){}\n")
            append("})();\n")
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun getOrCreatePane(paneKey: String): WebView {
        panes[paneKey]?.let { return it }
        val wv = WebView(context).apply {
            setBackgroundColor(Color.parseColor("#282c34"))
            visibility = View.GONE
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            settings.javaScriptCanOpenWindowsAutomatically = true
            settings.userAgentString = settings.userAgentString
                .replace("; wv)", ")")
                .replace("Version/4.0 ", "")

            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)

            addJavascriptInterface(PaneJsBridge(), "ExtosPaneBridge")

            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                try {
                    WebViewCompat.addDocumentStartJavaScript(
                        this,
                        buildDocumentStartPrelude(paneKey),
                        setOf("*")
                    )
                } catch (_: Exception) {}
            }

            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                    if (request != null && isBlockedByAdblock(request)) {
                        return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                    }
                    return super.shouldInterceptRequest(view, request)
                }

                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val u = request?.url?.toString() ?: return false
                    return !(u.startsWith("http://") || u.startsWith("https://") || u == "about:blank")
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    val curUrl = url ?: return
                    paneUrls[paneKey] = curUrl
                    onPaneUrlChanged(paneKey, curUrl, view?.title ?: "")

                    view?.evaluateJavascript(buildDocumentStartPrelude(paneKey), null)

                    // Re-apply live EXTOS pane zoom level on each page navigation
                    val z = paneZooms[paneKey] ?: 1.0
                    if (z != 1.0) {
                        // native viewport scaling handles zoom
                    }

                    val host = try { Uri.parse(curUrl).host?.lowercase() ?: "" } catch (_: Exception) { "" }
                    if (hostMatches(host, "olymptrade.com", "po.trade", "pocketoption.com", "qxbroker.com", "quotex.com", "quotex.io", "market-qx.pro")) {
                        val pairSync = patchOriginGuard(readUiFile("content-pair-sync.js"))
                        if (pairSync.isNotBlank()) view?.evaluateJavascript(pairSync, null)
                    }
                    if (hostMatches(host, "claude.ai", "chatgpt.com", "gemini.google.com")) {
                        val aiJs = patchOriginGuard(readUiFile("content-ai.js"))
                        if (aiJs.isNotBlank()) view?.evaluateJavascript(aiJs, null)
                    }
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest?) {
                    request?.let {
                        mainHandler.post {
                            try { it.grant(it.resources) } catch (_: Exception) {}
                        }
                    }
                }
            }
        }

        val wrap = FrameLayout(context).apply { setBackgroundColor(Color.parseColor("#282c34")); clipChildren = true; clipToPadding = true; visibility = View.GONE }
        wrap.addView(wv, FrameLayout.LayoutParams(1, 1, Gravity.TOP or Gravity.START))
        hostContainer.addView(wrap, FrameLayout.LayoutParams(1, 1))
        paneContainers[paneKey] = wrap
        panes[paneKey] = wv
        ensurePaneControls(paneKey)
        return wv
    }

    private fun styleControlBtn(tv: TextView, active: Boolean) {
        val fill = if (active) Color.parseColor("#528BFF") else Color.parseColor("#EB21252B")
        val stroke = if (active) Color.parseColor("#528BFF") else Color.parseColor("#73528BFF")
        val fg = if (active) Color.WHITE else Color.parseColor("#ABB2BF")
        tv.setTextColor(fg)
        tv.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fill)
            setStroke((1 * dp).toInt().coerceAtLeast(1), stroke)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun makePaneBtn(label: String, paneKey: String, action: String, repeatable: Boolean): TextView {
        val sz = (22 * dp).toInt()
        val tv = TextView(context).apply {
            text = label
            textSize = if (action == "panesOnly") 11f else 14f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            includeFontPadding = false
            layoutParams = LinearLayout.LayoutParams(sz, sz).apply {
                val m = (2 * dp).toInt()
                setMargins(m, 0, m, 0)
            }
        }
        styleControlBtn(tv, action == "panesOnly" && panesOnlyActive)
        if (repeatable) {
            var repeatRun: Runnable? = null
            tv.setOnTouchListener { v, ev ->
                when (ev.action) {
                    MotionEvent.ACTION_DOWN -> {
                        v.alpha = 1f
                        onPaneAction(paneKey, action)
                        val r = object : Runnable {
                            override fun run() {
                                onPaneAction(paneKey, action)
                                mainHandler.postDelayed(this, 85)
                            }
                        }
                        repeatRun = r
                        mainHandler.postDelayed(r, 320)
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        repeatRun?.let { mainHandler.removeCallbacks(it) }
                        repeatRun = null
                        v.alpha = 0.85f
                        true
                    }
                    else -> false
                }
            }
        } else {
            tv.setOnClickListener { onPaneAction(paneKey, action) }
            tv.setOnLongClickListener { onPaneAction(paneKey, "zoomReset"); true }
        }
        return tv
    }

    private fun ensurePaneControls(paneKey: String): LinearLayout {
        paneControls[paneKey]?.let { return it }
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            alpha = 0.82f
            visibility = View.GONE
        }
        val bOut = makePaneBtn("−", paneKey, "zoomOut", true)
        val bIn = makePaneBtn("+", paneKey, "zoomIn", true)
        val bPo = makePaneBtn("⛶", paneKey, "panesOnly", false)
        bar.addView(bOut)
        bar.addView(bIn)
        bar.addView(bPo)
        hostContainer.addView(bar, FrameLayout.LayoutParams((78 * dp).toInt(), (24 * dp).toInt()))
        paneControls[paneKey] = bar
        panePoBtns[paneKey] = bPo
        return bar
    }

    fun setPanesOnlyActive(on: Boolean) {
        panesOnlyActive = on
        mainHandler.post {
            panePoBtns.values.forEach { styleControlBtn(it, on) }
        }
    }

    fun loadPane(paneKey: String, url: String) {
        mainHandler.post {
            val clean = url.trim().ifBlank { "about:blank" }
            if (clean == "about:blank") {
                paneUrls[paneKey] = "about:blank"
                paneContainers[paneKey]?.visibility = View.GONE
                panes[paneKey]?.apply {
                    visibility = View.GONE
                    loadUrl("about:blank")
                }
                paneControls[paneKey]?.visibility = View.GONE
                return@post
            }
            val wv = getOrCreatePane(paneKey)
            if (paneUrls[paneKey] == clean) {
                wv.reload()
                return@post
            }
            paneUrls[paneKey] = clean
            wv.loadUrl(clean)
        }
    }

    fun navPane(paneKey: String, dir: String) {
        mainHandler.post {
            val wv = panes[paneKey] ?: return@post
            when (dir) {
                "back" -> if (wv.canGoBack()) wv.goBack()
                "forward", "fwd" -> if (wv.canGoForward()) wv.goForward()
                "reload" -> wv.reload()
            }
        }
    }

    fun handleBackPress(): Boolean {
        val target = panes[focusedPaneKey]
        if (target != null && target.visibility == View.VISIBLE && target.canGoBack()) {
            target.goBack()
            return true
        }
        val anyVisible = panes.values.firstOrNull { it.visibility == View.VISIBLE && it.canGoBack() }
        if (anyVisible != null) {
            anyVisible.goBack()
            return true
        }
        return false
    }

    fun postToPane(paneKey: String, msgJson: String) {
        mainHandler.post {
            val wv = panes[paneKey] ?: return@post
            val call = "window.__extosFromShell && window.__extosFromShell(${JSONObject.quote(msgJson)});"
            wv.evaluateJavascript(call, null)
        }
    }

    fun syncLayout(layoutJson: String) {
        mainHandler.post {
            try {
                val arr = JSONArray(layoutJson)
                for (i in 0 until arr.length()) {
                    val item = arr.getJSONObject(i)
                    val key = item.getString("key")
                    val visible = item.optBoolean("visible", false)
                    if (item.optBoolean("focused", false)) focusedPaneKey = key
                    val wv = panes[key] ?: continue
                    if (!visible) {
                        paneContainers[key]?.let { if (it.visibility != View.GONE) it.visibility = View.GONE }
                        if (wv.visibility != View.GONE) wv.visibility = View.GONE
                        paneControls[key]?.let { if (it.visibility != View.GONE) it.visibility = View.GONE }
                        continue
                    }
                    val x = item.optInt("x", 0)
                    val y = item.optInt("y", 0)
                    val w = item.optInt("w", 0).coerceAtLeast(1)
                    val h = item.optInt("h", 0).coerceAtLeast(1)
                    val zoom = item.optDouble("zoom", 1.0).coerceIn(0.3, 3.0)

                    applyPaneBoundsAndZoom(key, x, y, w, h, zoom)
                    paneContainers[key]?.let { if (it.visibility != View.VISIBLE) it.visibility = View.VISIBLE }
                    if (wv.visibility != View.VISIBLE) wv.visibility = View.VISIBLE
                    val ctrl = ensurePaneControls(key)
                    val barW = (78 * dp).toInt()
                    val barH = (24 * dp).toInt()
                    val cx = (x + (w - barW) / 2).coerceAtLeast(x)
                    val cy = (y + h - barH - (6 * dp).toInt()).coerceAtLeast(y)
                    val clp = (ctrl.layoutParams as? FrameLayout.LayoutParams) ?: FrameLayout.LayoutParams(barW, barH)
                    if (clp.width != barW || clp.height != barH || clp.leftMargin != cx || clp.topMargin != cy) {
                        clp.width = barW
                        clp.height = barH
                        clp.leftMargin = cx
                        clp.topMargin = cy
                        ctrl.layoutParams = clp
                    }
                    if (ctrl.visibility != View.VISIBLE) ctrl.visibility = View.VISIBLE
                    ctrl.bringToFront()
                }
            } catch (_: Exception) {}
        }
    }

    private fun applyPaneBoundsAndZoom(key: String, x: Int, y: Int, w: Int, h: Int, zoom: Double) {
        val wrap = paneContainers[key] ?: return
        val wv = panes[key] ?: return
        val z = zoom.coerceIn(0.3, 3.0)
        val wlp = (wrap.layoutParams as? FrameLayout.LayoutParams) ?: FrameLayout.LayoutParams(w, h)
        if (wlp.width != w || wlp.height != h || wlp.leftMargin != x || wlp.topMargin != y) { wlp.width = w; wlp.height = h; wlp.leftMargin = x; wlp.topMargin = y; wrap.layoutParams = wlp }
        val vw = (w / z).toInt().coerceAtLeast(1); val vh = (h / z).toInt().coerceAtLeast(1)
        val vlp = (wv.layoutParams as? FrameLayout.LayoutParams) ?: FrameLayout.LayoutParams(vw, vh, Gravity.TOP or Gravity.START)
        if (vlp.width != vw || vlp.height != vh || vlp.leftMargin != 0 || vlp.topMargin != 0) { vlp.width = vw; vlp.height = vh; vlp.leftMargin = 0; vlp.topMargin = 0; wv.layoutParams = vlp }
        wv.pivotX = 0f; wv.pivotY = 0f; val sf = z.toFloat()
        if (kotlin.math.abs(wv.scaleX - sf) > 0.001f || kotlin.math.abs(wv.scaleY - sf) > 0.001f) { wv.scaleX = sf; wv.scaleY = sf }
        paneZooms[key] = z
    }

    fun hideAllPanes() {
        mainHandler.post {
            paneContainers.values.forEach { it.visibility = View.GONE }
            panes.values.forEach { it.visibility = View.GONE }
            paneControls.values.forEach { it.visibility = View.GONE }
        }
    }

    fun getPoSessionCookie(url: String): String {
        val cm = CookieManager.getInstance()
        val targets = listOf(url, "https://po.trade", "https://pocketoption.com", "https://po.market")
        for (t in targets) {
            val raw = cm.getCookie(t) ?: continue
            raw.split(";").forEach { part ->
                val kv = part.trim().split("=", limit = 2)
                if (kv.size == 2 && kv[0].trim() == "ci_session" && kv[1].isNotBlank()) {
                    return kv[1].trim()
                }
            }
        }
        return ""
    }

    fun destroyAll() {
        panes.values.forEach {
            try {
                // removed via paneContainers
                it.destroy()
            } catch (_: Exception) {}
        }
        paneContainers.values.forEach { try { hostContainer.removeView(it) } catch (_: Exception) {} }
        paneControls.values.forEach { try { hostContainer.removeView(it) } catch (_: Exception) {} }
        paneContainers.clear()
        paneControls.clear()
        panePoBtns.clear()
        panes.clear()
    }

    inner class PaneJsBridge {
        @JavascriptInterface
        fun postToShell(paneKey: String, msgJson: String, origin: String) {
            onSendToShell(paneKey, msgJson, origin)
        }

        @JavascriptInterface
        fun getPoSession(url: String): String = getPoSessionCookie(url)
    }
}
