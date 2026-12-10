package com.selfpatch.app.eaglehawk

import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicLong

/**
 * Task 4 (EAGLEHAWK): Lock-free power-of-two ring buffer backed by DirectByteBuffer.
 * Each slot is fixed 256 bytes (EGH1 binary schema) to guarantee zero heap churn on hot paths:
 *   [0..7]    sequence number (Long) - commit fence (odd = writing, even = committed)
 *   [8..15]   monotonic timestamp ns (Long)
 *   [16]      eventType (Byte)
 *   [17]      priority/tier (Byte)
 *   [18..19]  payload length (Short, max 236 bytes UTF-8)
 *   [20..255] UTF-8 compact event payload
 */
class EaglehawkRingBuffer(capacityPow2: Int = 256) {

    companion object {
        const val SLOT_BYTES = 256
        const val HEADER_BYTES = 20
        const val MAX_PAYLOAD_BYTES = SLOT_BYTES - HEADER_BYTES

        const val EV_UI_FOCUS: Byte = 0x01
        const val EV_VOICE_VAD: Byte = 0x02
        const val EV_VOICE_TEXT: Byte = 0x03
        const val EV_TIER0_SPELL: Byte = 0x04
        const val EV_ACTUATION_RESULT: Byte = 0x05
        const val EV_CERBERUS_ALERT: Byte = 0x06
    }

    data class SensoryEvent(
        val seq: Long,
        val timestampNs: Long,
        val type: Byte,
        val tier: Byte,
        val payload: String,
    )

    private val capacity: Int = Integer.highestOneBit(capacityPow2.coerceAtLeast(16))
    private val mask: Long = (capacity - 1).toLong()
    private val buffer: ByteBuffer = ByteBuffer.allocateDirect(capacity * SLOT_BYTES)
        .order(ByteOrder.LITTLE_ENDIAN)
    private val writeCursor = AtomicLong(0L)

    fun publish(type: Byte, tier: Byte, payload: String): Long {
        val seq = writeCursor.getAndIncrement()
        val slotOffset = ((seq and mask).toInt()) * SLOT_BYTES
        val raw = payload.toByteArray(Charsets.UTF_8)
        val len = raw.size.coerceAtMost(MAX_PAYLOAD_BYTES)
        val ts = SystemClock.elapsedRealtimeNanos()

        // Mark slot in-progress (odd version), write payload, then commit (even version)
        val writeStamp = (seq shl 1) or 1L
        val commitStamp = (seq + 1L) shl 1
        val dup = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        dup.putLong(slotOffset, writeStamp)
        dup.putLong(slotOffset + 8, ts)
        dup.put(slotOffset + 16, type)
        dup.put(slotOffset + 17, tier)
        dup.putShort(slotOffset + 18, len.toShort())
        if (len > 0) {
            dup.position(slotOffset + HEADER_BYTES)
            dup.put(raw, 0, len)
        }
        dup.putLong(slotOffset, commitStamp)
        return seq
    }

    fun snapshotRecent(limit: Int = 24): List<SensoryEvent> {
        val head = writeCursor.get()
        if (head <= 0L) return emptyList()
        val count = limit.coerceIn(1, capacity).toLong().coerceAtMost(head)
        val start = head - count
        val out = ArrayList<SensoryEvent>(count.toInt())
        val dup = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val scratch = ByteArray(MAX_PAYLOAD_BYTES)

        var seq = start
        while (seq < head) {
            val slotOffset = ((seq and mask).toInt()) * SLOT_BYTES
            val expectedCommit = (seq + 1L) shl 1
            val stamp1 = dup.getLong(slotOffset)
            if (stamp1 == expectedCommit) {
                val ts = dup.getLong(slotOffset + 8)
                val type = dup.get(slotOffset + 16)
                val tier = dup.get(slotOffset + 17)
                val len = (dup.getShort(slotOffset + 18).toInt() and 0xFFFF).coerceAtMost(MAX_PAYLOAD_BYTES)
                if (len > 0) {
                    dup.position(slotOffset + HEADER_BYTES)
                    dup.get(scratch, 0, len)
                }
                val stamp2 = dup.getLong(slotOffset)
                if (stamp2 == expectedCommit) {
                    out.add(
                        SensoryEvent(
                            seq = seq,
                            timestampNs = ts,
                            type = type,
                            tier = tier,
                            payload = if (len > 0) String(scratch, 0, len, Charsets.UTF_8) else "",
                        )
                    )
                }
            }
            seq++
        }
        return out
    }

    fun totalPublished(): Long = writeCursor.get()

    fun toJson(limit: Int = 20): JSONArray {
        val arr = JSONArray()
        for (ev in snapshotRecent(limit)) {
            arr.put(
                JSONObject().apply {
                    put("seq", ev.seq)
                    put("tsNs", ev.timestampNs)
                    put("type", ev.type.toInt())
                    put("tier", ev.tier.toInt())
                    put("payload", ev.payload)
                }
            )
        }
        return arr
    }
}