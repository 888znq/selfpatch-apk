package com.selfpatch.app.hot

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import java.io.File

/** Real on-device Kotlin check: runs six small tests, shows PASS/FAIL, logs under SelfPatch and writes files/kotlin-selftest.txt. */
object KotlinSelfTest {
    private data class Pt(val x: Int, val y: Int)

    private fun List<Int>.sumSquares(): Int = fold(0) { a, b -> a + b * b }

    @JvmStatic
    fun selfTest(ctx: Context) {
        val fails = ArrayList<String>()
        var total = 0

        fun check(name: String, ok: Boolean) {
            total++
            if (!ok) fails.add(name)
        }

        check("data class copy", Pt(1, 2).copy(y = 5) == Pt(1, 5))
        check("extension fold", listOf(1, 2, 3, 4).sumSquares() == 30)
        check("map values", mapOf("a" to 1, "b" to 2).values.sum() == 3)
        check("range filter map", (1..10).filter { it % 2 == 0 }.map { it * it }.sum() == 220)
        val s: String? = null
        check("null safety", (s?.length ?: -1) == -1)
        check("string ops", "kotlin".reversed() == "niltok" && "a-b-c".split("-").size == 3)

        val ver = KotlinVersion.CURRENT.toString()
        val msg = if (fails.isEmpty()) "KOTLIN SELFTEST PASS $total/$total (stdlib $ver)"
        else "KOTLIN SELFTEST FAIL ${fails.size}/$total: ${fails.joinToString()} (stdlib $ver)"

        Log.i("SelfPatch", msg)
        try {
            File(ctx.filesDir, "kotlin-selftest.txt").writeText(msg + "\n" + System.currentTimeMillis() + "\n")
        } catch (e: Exception) {
            Log.w("SelfPatch", "KOTLIN selftest file not written: $e")
        }
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
            try {
                KtDashboard.install(ctx)
            } catch (t: Throwable) {
                Log.w("SelfPatch", "KOTLIN dashboard failed: $t")
            }
        }
    }
}
