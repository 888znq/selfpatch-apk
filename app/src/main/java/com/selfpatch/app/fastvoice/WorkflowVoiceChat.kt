package com.selfpatch.app.fastvoice

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log

/**
 * Lightweight state controller for natural back-and-forth Gemini Voice Chat ("hello gemini").
 * Keeps Gemini's native 24kHz voice open across conversational turns without hijacking normal
 * offline O(1) commands when chat mode is inactive.
 */
object WorkflowVoiceChat {

    private const val TAG = "GeminiLearner"
    private const val IDLE_TIMEOUT_MS = 40_000L

    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var active = false
    @Volatile private var expiresAtMs = 0L
    private var timeoutRunnable: Runnable? = null

    private val WAKE_PREFIXES = listOf(
        "hello gemini", "hey gemini", "hi gemini", "ok gemini", "okay gemini",
        "suno gemini", "gemini suno", "gemini baat karo", "baat karo gemini",
        "talk to me gemini", "gemini talk to me", "gemini hello", "gemini hi", "gemini hey",
        "हेलो जेमिनी", "हे जेमिनी", "हाय जेमिनी", "सुनो जेमिनी", "जेमिनी सुनो", "जेमिनी बात करो"
    )

    private val EXIT_PHRASES = setOf(
        "bye", "bye gemini", "goodbye", "goodbye gemini", "ok bye", "okay bye",
        "stop talking", "stop chat", "exit chat", "close chat", "quiet", "silence",
        "chup", "chup ho jao", "bas", "bas karo", "band karo", "baat band karo",
        "ok thanks", "thank you bye", "thanks bye", "shukriya bye", "theek hai bye",
        "बाय", "बाय जेमिनी", "चुप", "चुप हो जाओ", "बस", "बस करो", "बंद करो", "बात बंद करो"
    )

    fun isWakePhrase(raw: String): Boolean {
        val norm = WorkflowDisambiguator.normalizePreserveIndic(raw)
        if (norm.length < 5) return false
        if (norm.startsWith("open ") || norm.startsWith("close ")) return false
        return WAKE_PREFIXES.any { prefix ->
            norm == prefix || norm.startsWith("$prefix ")
        }
    }

    fun isExitPhrase(raw: String): Boolean {
        val norm = WorkflowDisambiguator.normalizePreserveIndic(raw)
        if (norm.isEmpty()) return false
        return norm in EXIT_PHRASES || EXIT_PHRASES.any { norm.startsWith("$it ") }
    }

    fun enterChat() {
        active = true
        touch()
        Log.i(TAG, "VOICE-CHAT active (normal conversational mode)")
    }

    fun touch() {
        if (!active) return
        expiresAtMs = SystemClock.elapsedRealtime() + IDLE_TIMEOUT_MS
        timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            if (active && SystemClock.elapsedRealtime() >= expiresAtMs) {
                active = false
                Log.i(TAG, "VOICE-CHAT idle timeout -> returning to silent standby")
                GeminiLearnerService.cancelSession(stopLive = true, speakFeedback = false)
            }
        }
        timeoutRunnable = r
        mainHandler.postDelayed(r, IDLE_TIMEOUT_MS)
    }

    fun isChatActive(): Boolean {
        if (!active) return false
        if (SystemClock.elapsedRealtime() >= expiresAtMs) {
            clear()
            return false
        }
        return true
    }

    fun clear() {
        if (active) Log.i(TAG, "VOICE-CHAT ended")
        active = false
        expiresAtMs = 0L
        timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        timeoutRunnable = null
    }

    fun formatChatTurnPacket(utterance: String, nextGen: Long, liveDomPacket: String): String {
        val clean = WorkflowDisambiguator.normalizePreserveIndic(utterance).replace('"', '\'').take(360)
        val header = "G:$nextGen CHAT_TURN:\"$clean\""
        val withDom = if (liveDomPacket.isBlank()) header else "$header\n$liveDomPacket"
        return WorkflowPreferenceStore.appendPrefsWire(withDom)
    }
}
