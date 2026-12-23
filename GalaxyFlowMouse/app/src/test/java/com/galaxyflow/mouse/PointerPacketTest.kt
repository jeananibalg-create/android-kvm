package com.galaxyflow.mouse

import com.galaxyflow.mouse.net.PointerPacket
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer

class PointerPacketTest {
    @Test fun packetSizeIs28Bytes() {
        val buf = ByteBuffer.allocate(PointerPacket.SIZE_BYTES)
        val p = PointerPacket(dx = 12.5f, dy = -4.0f, seq = 7)
        p.writeTo(buf)
        assertEquals(28, buf.limit())
    }

    @Test fun rejectsInvalidMagic() {
        val buf = ByteBuffer.allocate(PointerPacket.SIZE_BYTES)
        buf.putInt(0x12345678).flip()
        assertFalse(PointerPacket().readFrom(buf))
    }

    @Test fun preservesSequenceAndCoords() {
        val buf = ByteBuffer.allocate(PointerPacket.SIZE_BYTES)
        val out = PointerPacket(seq = 42, dx = 3.5f, dy = 8.25f)
        out.writeTo(buf)
        val inp = PointerPacket()
        assertTrue(inp.readFrom(buf))
        assertEquals(42, inp.seq)
        assertEquals(3.5f, inp.dx, 0.001f)
        assertEquals(8.25f, inp.dy, 0.001f)
    }
}
