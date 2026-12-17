package com.xalitoria.k2wasm.runtime

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ScratchBufferTest {
    @Test
    fun `round trips little-endian primitives and UTF-8`() = withScratchBuffer(capacityBytes = 256) { buffer ->
        buffer.putByte(0, 0x7A)
        buffer.putShortLe(2, 0x1234)
        buffer.putIntLe(4, 0x0102_0304)
        buffer.putLongLe(8, 0x1122_3344_5566_7788L)
        buffer.putFloatLe(16, 12.5f)
        buffer.putDoubleLe(24, -42.75)

        assertEquals(0x7A.toByte(), buffer.getByte(0))
        assertEquals(0x1234.toShort(), buffer.getShortLe(2))
        assertEquals(0x0102_0304, buffer.getIntLe(4))
        assertEquals(0x1122_3344_5566_7788L, buffer.getLongLe(8))
        assertEquals(12.5f, buffer.getFloatLe(16))
        assertEquals(-42.75, buffer.getDoubleLe(24))

        val message = "Hello, MineKMP! \uD83D\uDE80 café"
        val writtenBytes = buffer.writeUtf8(64, message)
        assertEquals(message.encodeToByteArray().size, writtenBytes)
        assertEquals(message, buffer.readUtf8(64, writtenBytes))

        val payload = byteArrayOf(1, 2, 3, 4, 5)
        buffer.writeBytes(128, payload)
        val copied = ByteArray(payload.size)
        buffer.readBytes(128, copied)
        assertContentEquals(payload, copied)

        buffer.clear(128, 3)
        buffer.readBytes(128, copied)
        assertContentEquals(byteArrayOf(0, 0, 0, 4, 5), copied)
    }

    @Test
    fun `reads sequentially with ScratchCursor and rejects out-of-bounds slices`() = withScratchBuffer(capacityBytes = 64) { buffer ->
        val cursor = ScratchCursor(buffer, startOffset = 8, limitOffset = 32)
        cursor.writeIntLe(42)
        cursor.writeLongLe(999_999_999L)
        cursor.writeDoubleLe(3.5)
        assertEquals(4, cursor.remaining)

        cursor.reset()
        assertEquals(42, cursor.readIntLe())
        assertEquals(999_999_999L, cursor.readLongLe())
        assertEquals(3.5, cursor.readDoubleLe())

        assertFailsWith<IndexOutOfBoundsException> { buffer.getIntLe(62) }
        assertFailsWith<IndexOutOfBoundsException> { buffer.addressAt(65) }
    }
}
