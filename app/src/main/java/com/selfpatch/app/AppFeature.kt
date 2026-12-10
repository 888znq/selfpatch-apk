package com.selfpatch.app

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextClock
import android.widget.TextView

object AppFeature {

    // Patchable feature screen: test your first self-patch by editing this file via the bottom bar!
    const val FEATURE_TITLE = "SELFPATCH PROTOTYPE v1"
    const val FEATURE_BANNER = "Native Accessibility + Self-Patching Loop Ready"

    private data class ThemePalette(
        val name: String,
        val bg: String,
        val cardBg: String,
        val cardStroke: String,
        val accent: String,
        val textPrimary: String,
        val textSecondary: String,
        val buttonText: String
    )

    private val themes = listOf(
        ThemePalette(
            name = "OBSIDIAN AMBER",
            bg = "#121218",
            cardBg = "#1C1C26",
            cardStroke = "#FFB300",
            accent = "#FFB300",
            textPrimary = "#F5F5F7",
            textSecondary = "#A6A6BD",
            buttonText = "#121218"
        ),
        ThemePalette(
            name = "CYBER VIOLET",
            bg = "#130F26",
            cardBg = "#1F193D",
            cardStroke = "#C084FC",
            accent = "#C084FC",
            textPrimary = "#F8FAFC",
            textSecondary = "#B8B2D8",
            buttonText = "#130F26"
        ),
        ThemePalette(
            name = "ARCTIC SLATE",
            bg = "#F1F5F9",
            cardBg = "#FFFFFF",
            cardStroke = "#0284C7",
            accent = "#0284C7",
            textPrimary = "#0F172A",
            textSecondary = "#475569",
            buttonText = "#FFFFFF"
        ),
        ThemePalette(
            name = "CRIMSON CARBON",
            bg = "#161113",
            cardBg = "#241B1E",
            cardStroke = "#FF4D6D",
            accent = "#FF4D6D",
            textPrimary = "#FFF0F3",
            textSecondary = "#C9A7B0",
            buttonText = "#161113"
        )
    )

    private var liveStatsView: TextView? = null
    private var tapCount = 0
    private var themeIndex = 0

    fun render(context: Context, container: LinearLayout, onToast: (String) -> Unit) {
        container.removeAllViews()
        val dp = context.resources.displayMetrics.density
        val theme = themes[themeIndex]
        val bgColor = Color.parseColor(theme.bg)
        val cardColor = Color.parseColor(theme.cardBg)
        val strokeDefault = Color.parseColor(theme.cardStroke)
        val accentColor = Color.parseColor(theme.accent)
        val primaryText = Color.parseColor(theme.textPrimary)
        val secondaryText = Color.parseColor(theme.textSecondary)
        val buttonText = Color.parseColor(theme.buttonText)

        container.background = GradientDrawable().apply {
            setColor(bgColor)
            cornerRadius = 10 * dp
        }
        container.setPadding((6 * dp).toInt(), (6 * dp).toInt(), (6 * dp).toInt(), (6 * dp).toInt())

        fun cardBg(strokeColor: Int = strokeDefault): GradientDrawable = GradientDrawable().apply {
            setColor(cardColor)
            setStroke((2 * dp).toInt(), strokeColor)
            cornerRadius = 10 * dp
        }

        val header = TextView(context).apply {
            text = "$FEATURE_TITLE  (build ${BuildConfig.VERSION_NAME} / #${BuildConfig.VERSION_CODE})"
            setTextColor(accentColor)
            textSize = 15f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setPadding((10 * dp).toInt(), (10 * dp).toInt(), (10 * dp).toInt(), (4 * dp).toInt())
        }
        container.addView(header)

        val sub = TextView(context).apply {
            text = FEATURE_BANNER
            setTextColor(secondaryText)
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setPadding((10 * dp).toInt(), 0, (10 * dp).toInt(), (10 * dp).toInt())
        }
        container.addView(sub)

        val clockCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = cardBg(accentColor)
            setPadding((12 * dp).toInt(), (12 * dp).toInt(), (12 * dp).toInt(), (12 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins((6 * dp).toInt(), (2 * dp).toInt(), (6 * dp).toInt(), (8 * dp).toInt())
            }

            addView(
                TextView(context).apply {
                    text = "LIVE CLOCK"
                    setTextColor(secondaryText)
                    textSize = 11f
                    typeface = Typeface.MONOSPACE
                    setTypeface(typeface, Typeface.BOLD)
                    gravity = Gravity.CENTER
                }
            )

            addView(
                TextClock(context).apply {
                    format12Hour = "hh:mm:ss a"
                    format24Hour = "HH:mm:ss"
                    setTextColor(accentColor)
                    textSize = 28f
                    typeface = Typeface.MONOSPACE
                    setTypeface(typeface, Typeface.BOLD)
                    gravity = Gravity.CENTER
                    setPadding(0, (4 * dp).toInt(), 0, (2 * dp).toInt())
                }
            )

            addView(
                TextClock(context).apply {
                    format12Hour = "EEEE, dd MMM yyyy"
                    format24Hour = "EEEE, dd MMM yyyy"
                    setTextColor(primaryText)
                    textSize = 12f
                    typeface = Typeface.MONOSPACE
                    gravity = Gravity.CENTER
                }
            )
        }
        container.addView(clockCard)

        val statsBox = TextView(context).apply {
            background = cardBg()
            setTextColor(primaryText)
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setPadding((12 * dp).toInt(), (12 * dp).toInt(), (12 * dp).toInt(), (12 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins((6 * dp).toInt(), (2 * dp).toInt(), (6 * dp).toInt(), (8 * dp).toInt())
            }
        }
        liveStatsView = statsBox
        container.addView(statsBox)
        refreshLiveStats()

        val themeBtn = Button(context).apply {
            text = "THEME: ${theme.name} (TAP TO SWITCH)"
            setTextColor(accentColor)
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            background = cardBg(accentColor)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (42 * dp).toInt()
            ).apply {
                setMargins((6 * dp).toInt(), (2 * dp).toInt(), (6 * dp).toInt(), (6 * dp).toInt())
            }
            setOnClickListener {
                themeIndex = (themeIndex + 1) % themes.size
                val nextName = themes[themeIndex].name
                render(context, container, onToast)
                onToast("Theme switched to $nextName")
            }
        }
        container.addView(themeBtn)

        val testBtn = Button(context).apply {
            text = "TEST FEATURE ACTION (TAPS: $tapCount)"
            setTextColor(buttonText)
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            background = GradientDrawable().apply {
                setColor(accentColor)
                setStroke((2 * dp).toInt(), primaryText)
                cornerRadius = 10 * dp
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (42 * dp).toInt()
            ).apply {
                setMargins((6 * dp).toInt(), (2 * dp).toInt(), (6 * dp).toInt(), (8 * dp).toInt())
            }
            setOnClickListener {
                tapCount++
                text = "TEST FEATURE ACTION (TAPS: $tapCount)"
                onToast("Patchable feature tapped #$tapCount")
            }
        }
        container.addView(testBtn)
    }

    fun refreshLiveStats() {
        val status = if (MyAccessibilityService.isRunning) "RUNNING" else "OFF (grant above)"
        liveStatsView?.text = buildString {
            appendLine("ACCESSIBILITY : $status")
            appendLine("EVENTS SEEN   : ${MyAccessibilityService.eventCount}")
            appendLine("LAST PACKAGE  : ${MyAccessibilityService.lastPackage}")
            append("LAST TEXT     : ${MyAccessibilityService.lastEventText}")
        }
    }
}
