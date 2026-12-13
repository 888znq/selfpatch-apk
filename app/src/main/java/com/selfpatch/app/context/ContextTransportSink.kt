package com.selfpatch.app.context

import java.nio.ByteBuffer

/**
 * Zero-copy binary FlatBuffers transport sink.
 * Plug in a gRPC client-streaming stub or local Unix Domain Socket bridge here to stream
 * raw PerceptionFrame ByteBuffers with zero schema rewrite.
 */
interface ContextTransportSink {
    suspend fun sendFrame(buf: ByteBuffer): Boolean

    companion object {
        @Volatile var binarySink: ContextTransportSink? = null
    }
}
