package com.selfpatch.app.condylostylus

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Task 3 (CONDYLOSTYLUS): Fixed-header binary opcode frame (CND1).
 * Layout:
 *   [0..3]   Magic "CND1" (4 bytes)
 *   [4]      Version = 1 (1 byte)
 *   [5]      Opcode ID (1 byte)
 *   [6]      Flags (bit0 = tier0FastPath, bit1 = boolArgTrue)
 *   [7]      Reserved (1 byte)
 *   [8..11]  Int arg1 (e.g., x coord / globalActionId)
 *   [12..15] Int arg2 (e.g., y coord / durationMs)
 *   [16..17] UTF-8 payload length (unsigned short)
 *   [18..18+len-1] UTF-8 payload (package name, shell cmd, swipe dir)
 *   [last 32] CerberusVault HMAC-SHA256 tag over all preceding bytes
 */
object CondylostylusOpCodes {

    val MAGIC = byteArrayOf('C'.code.toByte(), 'N'.code.toByte(), 'D'.code.toByte(), '1'.code.toByte())
    const val VERSION: Byte = 1
    const val HMAC_LEN = 32
    const val HEADER_LEN = 18

    const val OP_NOOP: Byte = 0x00
    const val OP_FLASH_SET: Byte = 0x01
    const val OP_WIFI_SET: Byte = 0x02
    const val OP_BT_SET: Byte = 0x03
    const val OP_AIRPLANE_SET: Byte = 0x04
    const val OP_DATA_SET: Byte = 0x05
    const val OP_DARK_MODE_SET: Byte = 0x06
    const val OP_GLOBAL_ACTION: Byte = 0x10
    const val OP_A11Y_TAP: Byte = 0x11
    const val OP_A11Y_SWIPE: Byte = 0x12
    const val OP_INTENT_LAUNCH: Byte = 0x20
    const val OP_SHIZUKU_SHELL: Byte = 0x30

    const val FLAG_TIER0: Byte = 0x01
    const val FLAG_BOOL_TRUE: Byte = 0x02

    data class Frame(
        val opcode: Byte,
        val flags: Byte,
        val arg1: Int = 0,
        val arg2: Int = 0,
        val payload: String = "",
    ) {
        val isTier0: Boolean get() = (flags.toInt() and FLAG_TIER0.toInt()) != 0
        val boolArg: Boolean get() = (flags.toInt() and FLAG_BOOL_TRUE.toInt()) != 0
    }

    fun encodeSigned(frame: Frame, hmacKey: ByteArray): ByteArray {
        val pBytes = frame.payload.toByteArray(Charsets.UTF_8)
        val bodyLen = HEADER_LEN + pBytes.size
        val out = ByteArray(bodyLen + HMAC_LEN)
        val bb = ByteBuffer.wrap(out, 0, bodyLen).order(ByteOrder.LITTLE_ENDIAN)
        bb.put(MAGIC)
        bb.put(VERSION)
        bb.put(frame.opcode)
        bb.put(frame.flags)
        bb.put(0)
        bb.putInt(frame.arg1)
        bb.putInt(frame.arg2)
        bb.putShort(pBytes.size.coerceAtMost(0xFFFF).toShort())
        if (pBytes.isNotEmpty()) bb.put(pBytes)

        val mac = computeHmac(hmacKey, out, bodyLen)
        System.arraycopy(mac, 0, out, bodyLen, HMAC_LEN)
        return out
    }

    fun decodeVerified(raw: ByteArray, hmacKey: ByteArray): Frame? {
        if (raw.size < HEADER_LEN + HMAC_LEN) return null
        val bodyLen = raw.size - HMAC_LEN
        for (i in 0..3) {
            if (raw[i] != MAGIC[i]) return null
        }
        if (raw[4] != VERSION) return null

        val expectedMac = computeHmac(hmacKey, raw, bodyLen)
        val actualMac = raw.copyOfRange(bodyLen, raw.size)
        if (!MessageDigest.isEqual(expectedMac, actualMac)) return null

        val bb = ByteBuffer.wrap(raw, 5, bodyLen - 5).order(ByteOrder.LITTLE_ENDIAN)
        val opcode = bb.get()
        val flags = bb.get()
        bb.get() // reserved
        val arg1 = bb.int
        val arg2 = bb.int
        val pLen = bb.short.toInt() and 0xFFFF
        if (HEADER_LEN + pLen != bodyLen) return null
        val payload = if (pLen > 0) String(raw, HEADER_LEN, pLen, Charsets.UTF_8) else ""
        return Frame(opcode, flags, arg1, arg2, payload)
    }

    private fun computeHmac(key: ByteArray, data: ByteArray, len: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        mac.update(data, 0, len)
        return mac.doFinal()
    }
}