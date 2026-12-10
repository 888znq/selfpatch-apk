package com.selfpatch.app.odonata

import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import kotlin.math.ln

/**
 * Task 2 (ODONATA / t2-4): Streaming SHA-256 (ARMv8 Crypto Extensions via JCA)
 * and single-pass 256-bin Shannon entropy calculator.
 */
object OdonataHasher {
    private const val BUF_SIZE = 65536
    private val HEX = "0123456789abcdef".toCharArray()

    data class DigestResult(
        val sha256: String,
        val entropy: Double,
        val bytesRead: Long,
    )

    fun hashAndEntropy(file: File, maxBytes: Long = Long.MAX_VALUE): DigestResult {
        val md = MessageDigest.getInstance("SHA-256")
        val freq = LongArray(256)
        val buf = ByteArray(BUF_SIZE)
        var total = 0L

        FileInputStream(file).use { inp ->
            while (total < maxBytes) {
                val want = minOf(buf.size.toLong(), maxBytes - total).toInt()
                val n = inp.read(buf, 0, want)
                if (n <= 0) break
                md.update(buf, 0, n)
                for (i in 0 until n) {
                    freq[buf[i].toInt() and 0xFF]++
                }
                total += n
            }
        }

        val shaHex = toHex(md.digest())
        val entropy = computeEntropy(freq, total)
        return DigestResult(shaHex, entropy, total)
    }

    fun sha256Bytes(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(data)

    fun sha256Hex(data: ByteArray): String = toHex(sha256Bytes(data))

    private fun computeEntropy(freq: LongArray, total: Long): Double {
        if (total <= 0L) return 0.0
        val invTotal = 1.0 / total.toDouble()
        val invLn2 = 1.0 / ln(2.0)
        var h = 0.0
        for (i in 0 until 256) {
            val c = freq[i]
            if (c > 0L) {
                val p = c.toDouble() * invTotal
                h -= p * (ln(p) * invLn2)
            }
        }
        return (h * 1000.0).toLong() / 1000.0
    }

    fun toHex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = HEX[v ushr 4]
            out[i * 2 + 1] = HEX[v and 0x0F]
        }
        return String(out)
    }
}
