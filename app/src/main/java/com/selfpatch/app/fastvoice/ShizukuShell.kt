package com.selfpatch.app.fastvoice

import android.content.pm.PackageManager
import rikka.shizuku.Shizuku
import java.io.BufferedWriter
import java.io.OutputStreamWriter

internal object ShizukuShell {

    private val lock = Any()
    @Volatile private var proc: java.lang.Process? = null
    @Volatile private var writer: BufferedWriter? = null
    @Volatile private var animZeroed = false

    fun isReady(): Boolean = runCatching {
        Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    fun warm(): Boolean {
        if (!isReady()) return false
        synchronized(lock) {
            return ensureLocked() != null
        }
    }

    fun runFast(cmd: String): Boolean {
        if (!isReady()) return false
        synchronized(lock) {
            for (attempt in 0..1) {
                val w = ensureLocked() ?: return false
                val ok = runCatching {
                    w.write(cmd)
                    w.newLine()
                    w.flush()
                    true
                }.getOrDefault(false)
                if (ok) return true
                closeLocked()
            }
            return false
        }
    }

    private fun ensureLocked(): BufferedWriter? {
        val curProc = proc
        val curWriter = writer
        if (curProc != null && curWriter != null && isAlive(curProc)) {
            return curWriter
        }
        closeLocked()
        return runCatching {
            val m = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            )
            m.isAccessible = true
            val p = m.invoke(null, arrayOf("sh"), null, null) as? java.lang.Process ?: return null
            Thread({ runCatching { p.inputStream.bufferedReader().forEachLine { } } }, "ShizukuOut").apply { isDaemon = true; start() }
            Thread({ runCatching { p.errorStream.bufferedReader().forEachLine { } } }, "ShizukuErr").apply { isDaemon = true; start() }
            val w = BufferedWriter(OutputStreamWriter(p.outputStream, Charsets.UTF_8))
            proc = p
            writer = w
            if (!animZeroed) {
                animZeroed = true
                runCatching {
                    w.write("settings put global window_animation_scale 0; settings put global transition_animation_scale 0; settings put global animator_duration_scale 0; settings put secure remove_animations 1; settings put system haptic_feedback_enabled 0")
                    w.newLine()
                    w.flush()
                }
            }
            w
        }.getOrNull()
    }

    private fun isAlive(p: java.lang.Process): Boolean = runCatching {
        p.exitValue()
        false
    }.getOrDefault(true)

    private fun closeLocked() {
        runCatching { writer?.close() }
        runCatching { proc?.destroy() }
        writer = null
        proc = null
    }
}