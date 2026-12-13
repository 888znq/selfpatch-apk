package com.selfpatch.app.context

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.Display
import android.view.Surface
import android.view.accessibility.AccessibilityEvent
import androidx.core.content.ContextCompat
import com.selfpatch.app.MyAccessibilityService
import com.selfpatch.app.fastvoice.CommandRegistry
import com.selfpatch.app.fastvoice.TwoStepCommands
import java.util.concurrent.atomic.AtomicBoolean

/**
 * LAYER 3: Zero-Polling Event-Driven Device State & Hardware Telemetry Store.
 * Maintained via OS callbacks & broadcasts so snapshot reads finish in <50us lock-free.
 */
object DeviceTelemetryStore {

    const val NET_OFFLINE = 0
    const val NET_WIFI = 1
    const val NET_CELL = 2

    data class Snapshot(
        val fgPkg: String,
        val fgActivity: String,
        val screenW: Int,
        val screenH: Int,
        val densityDpi: Int,
        val rotationDeg: Int,
        val imeVisible: Boolean,
        val imeTopY: Int,
        val hasFocusedEditable: Boolean,
        val focusedTextPreview: String,
        val selStart: Int,
        val selEnd: Int,
        val shadeOpen: Boolean,
        val qsOpen: Boolean,
        val wifiOn: Boolean,
        val btOn: Boolean,
        val torchOn: Boolean,
        val musicActive: Boolean,
        val brightnessPct: Int,
        val volumePct: Int,
        val batteryPct: Int,
        val shizukuReady: Boolean,
        val a11yReady: Boolean,
        val clipboardPreview: String,
        val isCharging: Boolean,
        val ringerMode: Int,
        val netType: Int,
        val screenInteractive: Boolean,
        val writeSecureGranted: Boolean,
        val writeSettingsGranted: Boolean,
        val readUs: Int
    )

    private val initialized = AtomicBoolean(false)
    @Volatile private var appCtx: Context? = null

    @Volatile var fgPkg: String = ""
        private set
    @Volatile var fgActivity: String = ""
        private set
    @Volatile var screenW: Int = 1080
        private set
    @Volatile var screenH: Int = 2400
        private set
    @Volatile var densityDpi: Int = 420
        private set
    @Volatile var imeVisible: Boolean = false
        private set
    @Volatile var imeTopY: Int = 2400
        private set
    @Volatile var hasFocusedEditable: Boolean = false
        private set
    @Volatile var focusedTextPreview: String = ""
        private set
    @Volatile var selStart: Int = -1
        private set
    @Volatile var selEnd: Int = -1
        private set
    @Volatile var shadeOpen: Boolean = false
        private set
    @Volatile var qsOpen: Boolean = false
        private set
    @Volatile var wifiOn: Boolean = false
        private set
    @Volatile var btOn: Boolean = false
        private set
    @Volatile var musicActive: Boolean = false
        private set
    @Volatile var batteryPct: Int = 100
        private set
    @Volatile var volumePct: Int = 50
        private set
    @Volatile var brightnessPct: Int = 50
        private set
    @Volatile var rotationDeg: Int = 0
        private set
    @Volatile var isCharging: Boolean = false
        private set
    @Volatile var ringerMode: Int = AudioManager.RINGER_MODE_NORMAL
        private set
    @Volatile var netType: Int = NET_OFFLINE
        private set
    @Volatile var screenInteractive: Boolean = true
        private set
    @Volatile var writeSecureGranted: Boolean = false
        private set
    @Volatile var writeSettingsGranted: Boolean = false
        private set
    @Volatile var clipboardPreview: String = ""
        private set

    fun init(ctx: Context) {
        val c = ctx.applicationContext
        appCtx = c
        if (!initialized.compareAndSet(false, true)) return

        refreshDisplayRotation(c)
        refreshBrightness(c)
        runCatching {
            val mainH = Handler(Looper.getMainLooper())
            c.contentResolver.registerContentObserver(
                Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS),
                false,
                object : ContentObserver(mainH) {
                    override fun onChange(selfChange: Boolean) {
                        refreshBrightness(c)
                    }
                }
            )
            val dispMgr = c.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            dispMgr?.registerDisplayListener(object : DisplayManager.DisplayListener {
                override fun onDisplayAdded(displayId: Int) {}
                override fun onDisplayRemoved(displayId: Int) {}
                override fun onDisplayChanged(displayId: Int) {
                    if (displayId == Display.DEFAULT_DISPLAY) refreshDisplayRotation(c)
                }
            }, mainH)
        }

        // Cached privilege flags (zero per-turn IPC)
        writeSecureGranted = runCatching {
            ContextCompat.checkSelfPermission(c, Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        writeSettingsGranted = runCatching { Settings.System.canWrite(c) }.getOrDefault(false)
        screenInteractive = runCatching {
            (c.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive ?: true
        }.getOrDefault(true)

        // Initial radio / battery / volume prime
        runCatching {
            val wm = c.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wm != null) wifiOn = wm.isWifiEnabled
        }
        runCatching {
            val bm = c.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            btOn = bm?.adapter?.isEnabled == true
        }
        runCatching {
            val am = c.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (am != null) {
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                volumePct = (am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / max).coerceIn(0, 100)
                musicActive = am.isMusicActive
                ringerMode = am.ringerMode
                am.registerAudioPlaybackCallback(object : AudioManager.AudioPlaybackCallback() {
                    override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
                        musicActive = am.isMusicActive
                    }
                }, null)
            }
        }
        runCatching {
            val cm = c.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.addPrimaryClipChangedListener {
                runCatching {
                    val txt = cm.primaryClip?.getItemAt(0)?.coerceToText(c)?.toString()?.trim().orEmpty()
                    clipboardPreview = txt.replace('\n', ' ').take(80)
                }
            }
        }
        runCatching {
            val conn = c.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val curCaps = conn?.getNetworkCapabilities(conn.activeNetwork)
            if (curCaps != null) {
                netType = when {
                    curCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NET_WIFI
                    curCaps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NET_CELL
                    else -> NET_OFFLINE
                }
            }
            conn?.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    val hasWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    wifiOn = hasWifi
                    netType = when {
                        hasWifi -> NET_WIFI
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NET_CELL
                        else -> NET_OFFLINE
                    }
                }
                override fun onLost(network: Network) {
                    netType = NET_OFFLINE
                }
            })
        }

        // Event-driven broadcast receiver for battery, wifi, bluetooth, volume, ringer, screen
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction("android.media.VOLUME_CHANGED_ACTION")
            addAction(AudioManager.RINGER_MODE_CHANGED_ACTION)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        runCatching {
            val sticky = ContextCompat.registerReceiver(c, object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    when (intent.action) {
                        Intent.ACTION_BATTERY_CHANGED -> {
                            val lvl = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
                            if (lvl >= 0) batteryPct = (lvl * 100 / scale).coerceIn(0, 100)
                            val st = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                            isCharging = (st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL)
                        }
                        WifiManager.WIFI_STATE_CHANGED_ACTION -> {
                            val st = intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, WifiManager.WIFI_STATE_UNKNOWN)
                            wifiOn = (st == WifiManager.WIFI_STATE_ENABLED)
                        }
                        BluetoothAdapter.ACTION_STATE_CHANGED -> {
                            val st = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                            btOn = (st == BluetoothAdapter.STATE_ON)
                        }
                        "android.media.VOLUME_CHANGED_ACTION" -> {
                            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
                            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                            volumePct = (am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / max).coerceIn(0, 100)
                        }
                        AudioManager.RINGER_MODE_CHANGED_ACTION -> {
                            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
                            ringerMode = am.ringerMode
                        }
                        Intent.ACTION_SCREEN_ON -> screenInteractive = true
                        Intent.ACTION_SCREEN_OFF -> screenInteractive = false
                    }
                }
            }, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            if (sticky != null) {
                val lvl = sticky.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = sticky.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
                if (lvl >= 0) batteryPct = (lvl * 100 / scale).coerceIn(0, 100)
                val st = sticky.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                isCharging = (st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL)
            }
        }
    }

    fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString()
        if (!pkg.isNullOrBlank()) fgPkg = pkg
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val cls = event.className?.toString().orEmpty()
            if (cls.isNotBlank() && !cls.startsWith("android.widget.") && !cls.startsWith("android.view.")) {
                fgActivity = cls.substringAfterLast('.', cls).take(40)
            }
        }
    }

    fun updateFromDom(dom: LiveDomIndex.RichDomSnapshot) {
        if (dom.activePkg.isNotBlank() && dom.activePkg != "offline") fgPkg = dom.activePkg
        screenW = dom.screenW
        screenH = dom.screenH
        imeVisible = dom.imeVisible
        imeTopY = dom.imeTopY
        shadeOpen = dom.shadeOpen
        qsOpen = dom.qsOpen
        hasFocusedEditable = dom.hasFocusedEditable
        focusedTextPreview = dom.focusedTextPreview
        selStart = dom.selStart
        selEnd = dom.selEnd
    }

    private fun refreshBrightness(c: Context) {
        runCatching {
            brightnessPct = (Settings.System.getInt(c.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128) * 100 / 255)
                .coerceIn(0, 100)
        }
    }

    private fun refreshDisplayRotation(c: Context) {
        runCatching {
            val dispMgr = c.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            val rot = dispMgr?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
            rotationDeg = when (rot) {
                Surface.ROTATION_90 -> 90
                Surface.ROTATION_180 -> 180
                Surface.ROTATION_270 -> 270
                else -> 0
            }
            val metrics = c.resources.displayMetrics
            screenW = metrics.widthPixels
            screenH = metrics.heightPixels
            densityDpi = metrics.densityDpi
        }
    }

    fun snapshot(ctx: Context? = appCtx): Snapshot {
        val t0 = SystemClock.elapsedRealtimeNanos()
        if (ctx != null && !initialized.get()) init(ctx)
        val us = ((SystemClock.elapsedRealtimeNanos() - t0) / 1000L).toInt().coerceAtLeast(1)
        return Snapshot(
            fgPkg = fgPkg.ifBlank { MyAccessibilityService.lastPackage },
            fgActivity = fgActivity,
            screenW = screenW,
            screenH = screenH,
            densityDpi = densityDpi,
            rotationDeg = rotationDeg,
            imeVisible = imeVisible,
            imeTopY = imeTopY,
            hasFocusedEditable = hasFocusedEditable,
            focusedTextPreview = focusedTextPreview,
            selStart = selStart,
            selEnd = selEnd,
            shadeOpen = shadeOpen,
            qsOpen = qsOpen,
            wifiOn = wifiOn,
            btOn = btOn,
            torchOn = CommandRegistry.torchState,
            musicActive = musicActive,
            brightnessPct = brightnessPct,
            volumePct = volumePct,
            batteryPct = batteryPct,
            shizukuReady = TwoStepCommands.isShizukuReady(),
            a11yReady = MyAccessibilityService.isRunning,
            clipboardPreview = clipboardPreview,
            isCharging = isCharging,
            ringerMode = ringerMode,
            netType = netType,
            screenInteractive = screenInteractive,
            writeSecureGranted = writeSecureGranted,
            writeSettingsGranted = writeSettingsGranted,
            readUs = us
        )
    }
}
