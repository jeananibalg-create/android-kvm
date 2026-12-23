package com.galaxyflow.mouse.net

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pacote binário UDP de 28 bytes com reuso de buffer (sem pausas de GC).
 */
data class PointerPacket(
    var magic: Int = MAGIC,
    var type: Byte = TYPE_MOVE,
    var buttons: Byte = 0,
    var screenId: Short = 0,
    var seq: Int = 0,
    var dx: Float = 0f,
    var dy: Float = 0f,
    var scroll: Float = 0f,
    var timestampNs: Int = 0
) {
    fun writeTo(buffer: ByteBuffer) {
        buffer.clear()
        buffer.order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(magic)
        buffer.put(type)
        buffer.put(buttons)
        buffer.putShort(screenId)
        buffer.putInt(seq)
        buffer.putFloat(dx)
        buffer.putFloat(dy)
        buffer.putFloat(scroll)
        buffer.putInt(timestampNs)
        buffer.flip()
    }

    fun readFrom(buffer: ByteBuffer): Boolean {
        if (buffer.remaining() < SIZE_BYTES) return false
        buffer.order(ByteOrder.LITTLE_ENDIAN)
        val m = buffer.int
        if (m != MAGIC) return false
        magic = m
        type = buffer.get()
        buttons = buffer.get()
        screenId = buffer.short
        seq = buffer.int
        dx = buffer.float
        dy = buffer.float
        scroll = buffer.float
        timestampNs = buffer.int
        return true
    }

    companion object {
        const val SIZE_BYTES = 28
        const val MAGIC = 0x47464D31 // "GFM1"
        const val TYPE_MOVE: Byte = 1
        const val TYPE_CLICK: Byte = 2
        const val TYPE_EDGE_RETURN: Byte = 3
    }
}
