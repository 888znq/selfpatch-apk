package com.selfpatch.app.cerberus

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.selfpatch.app.vani.Tier0Shell

/**
 * Task 1 (CERBERUS / t1-4): Compact minimalist dark-mode Permission Checklist Wizard.
 * Jumps straight to exact Android Settings screens and refreshes live on return.
 */
object PermissionWizard {
    @Volatile private var dialogRef: Dialog? = null
    @Volatile private var contentHost: LinearLayout? = null
    @Volatile private var infoLine: TextView? = null

    fun show(activity: Activity) {
        dismissIfShowing()
        val dp = activity.resources.displayMetrics.density
        val dlg = Dialog(activity)
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dlg.setCancelable(true)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B0D10"))
            setPadding((10 * dp).toInt(), (10 * dp).toInt(), (10 * dp).toInt(), (10 * dp).toInt())
        }

        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, (6 * dp).toInt())
        }
        val title = TextView(activity).apply {
            text = "CERBERUS // SECURITY GATEWAY"
            setTextColor(Color.parseColor("#00FF85"))
            textSize = 12.5f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeX = TextView(activity).apply {
            text = "✕"
            setTextColor(Color.parseColor("#9DA5B4"))
            textSize = 14f
            typeface = Typeface.MONOSPACE
            setPadding((8 * dp).toInt(), (2 * dp).toInt(), (4 * dp).toInt(), (2 * dp).toInt())
            setOnClickListener { dismissIfShowing() }
        }
        headerRow.addView(title)
        headerRow.addView(closeX)
        root.addView(headerRow)

        val statusTxt = TextView(activity).apply {
            setTextColor(Color.parseColor("#9DA5B4"))
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setPadding(0, 0, 0, (6 * dp).toInt())
        }
        infoLine = statusTxt
        root.addView(statusTxt)

        val listCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        contentHost = listCol
        val scroll = ScrollView(activity).apply {
            addView(listCol)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        root.addView(scroll)

        val footer = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, (8 * dp).toInt(), 0, 0)
        }
        fun actionBtn(label: String, fg: Int, onClick: () -> Unit): Button = Button(activity).apply {
            text = label
            setTextColor(fg)
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setPadding((8 * dp).toInt(), (6 * dp).toInt(), (8 * dp).toInt(), (6 * dp).toInt())
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#161B22"))
                cornerRadius = 4 * dp
            }
            layoutParams = LinearLayout.LayoutParams(0, (32 * dp).toInt(), 1f).apply {
                marginEnd = (4 * dp).toInt()
            }
            setOnClickListener { onClick() }
        }

        footer.addView(actionBtn("SHIELD", Color.parseColor("#61AFEF")) {
            val paused = PrivacySafeZone.toggleManualShield()
            statusTxt.text = if (paused) "SAFE-ZONE: GLOBAL SHIELD PAUSE ACTIVE" else "SAFE-ZONE: AUTO BANKING/AUTH FILTER ACTIVE"
            renderRows(activity)
        })
        footer.addView(actionBtn("VAULT TEST", Color.parseColor("#E5C07B")) {
            val ms = CerberusVault.get(activity).selfTestMs()
            val backend = CerberusVault.get(activity).statusJson().optString("backend", "TEE")
            statusTxt.text = if (ms > 0) "VAULT OK ($backend AES-256-GCM in ${ms}ms)" else "VAULT ERR: ${CerberusVault.get(activity).lastError}"
        })
        footer.addView(actionBtn("REFRESH", Color.parseColor("#00FF85")) {
            Thread {
                PrivilegeGateway.probeRootSync(force = true)
                activity.runOnUiThread { renderRows(activity) }
            }.start()
        })
        footer.addView(actionBtn("AUTO", Color.parseColor("#C084FC")) {
            Thread {
                val msg = CerberusGates.autoEnable(activity)
                activity.runOnUiThread {
                    statusTxt.text = msg
                    renderRows(activity)
                }
            }.start()
        })
        root.addView(footer)

        dlg.setContentView(root)
        dlg.window?.apply {
            setBackgroundDrawable(GradientDrawable().apply {
                setColor(Color.parseColor("#0B0D10"))
                cornerRadius = 8 * dp
            })
            val h = (activity.resources.displayMetrics.heightPixels * 0.82f).toInt()
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, h)
        }
        dlg.setOnDismissListener {
            dialogRef = null
            contentHost = null
            infoLine = null
        }

        dialogRef = dlg
        renderRows(activity)
        dlg.show()
    }

    fun refreshIfShowing(activity: Activity) {
        if (dialogRef?.isShowing == true) {
            renderRows(activity)
        }
    }

    fun dismissIfShowing() {
        runCatching { dialogRef?.dismiss() }
        dialogRef = null
        contentHost = null
        infoLine = null
    }

    private fun renderRows(activity: Activity) {
        val host = contentHost ?: return
        val dp = activity.resources.displayMetrics.density
        val report = PermissionWatchdog.audit(activity, notifyOnRevoke = false)
        val tier = PrivilegeGateway.currentTier().name
        val vaultBackend = CerberusVault.get(activity).statusJson().optString("backend", "TEE")
        val szState = if (PrivacySafeZone.manualShieldPaused) "GLOBAL-LOCK" else if (PrivacySafeZone.enabled) "ON" else "OFF"

        infoLine?.text = "PERMS ${report.grantedCount}/${report.totalCount} | TIER:$tier | VAULT:$vaultBackend | SHIELD:$szState | ${CerberusDeviceProfile.shortTag(activity)}"
        host.removeAllViews()

        report.items.forEach { item ->
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(Color.parseColor("#13171D"))
                setPadding((8 * dp).toInt(), (7 * dp).toInt(), (8 * dp).toInt(), (7 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = (3 * dp).toInt() }
            }

            val badge = TextView(activity).apply {
                text = if (item.granted) "✓" else if (item.revoked) "!" else "✕"
                setTextColor(
                    when {
                        item.granted -> Color.parseColor("#00FF85")
                        item.revoked -> Color.parseColor("#E5C07B")
                        else -> Color.parseColor("#FF3D5A")
                    },
                )
                textSize = 12f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                setPadding(0, 0, (8 * dp).toInt(), 0)
            }

            val label = TextView(activity).apply {
                val tag = if (item.critical) " [CORE]" else ""
                text = "${item.label}$tag"
                setTextColor(if (item.granted) Color.parseColor("#8FA3BF") else Color.parseColor("#F2F6FF"))
                textSize = 11f
                typeface = Typeface.MONOSPACE
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val action = TextView(activity).apply {
                text = if (item.granted) "OK" else "GRANT >"
                setTextColor(if (item.granted) Color.parseColor("#00FF85") else Color.parseColor("#61AFEF"))
                textSize = 10f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                setPadding((6 * dp).toInt(), (2 * dp).toInt(), (2 * dp).toInt(), (2 * dp).toInt())
            }

            row.addView(badge)
            row.addView(label)
            row.addView(action)

            row.setOnClickListener {
                when (item.id) {
                    "mic" -> activity.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 102)
                    "post_notif" -> {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            activity.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
                        }
                    }
                    "secure_settings" -> {
                        infoLine?.text = "Granting via Shizuku..."
                        Thread {
                            val ok = CerberusGates.selfGrantSecureBlocking(activity)
                            activity.runOnUiThread {
                                infoLine?.text = if (ok) "SECURE SETTINGS GRANTED" else CerberusGates.ADB_SECURE_HINT
                                renderRows(activity)
                            }
                        }.start()
                    }
                    "priv_tier" -> {
                        if (!Tier0Shell.requestPermission(104)) {
                            val launch = activity.packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
                            if (launch != null) {
                                activity.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            } else {
                                infoLine?.text = "Install Shizuku or grant Root (su) for Tier-0 Gateway"
                            }
                        }
                    }
                    else -> {
                        val intent = PermissionWatchdog.intentFor(activity, item.id)
                        if (intent != null) {
                            runCatching { activity.startActivity(intent) }
                                .onFailure { infoLine?.text = "Cannot open setting: ${it.message}" }
                        }
                    }
                }
            }
            host.addView(row)
        }
    }
}