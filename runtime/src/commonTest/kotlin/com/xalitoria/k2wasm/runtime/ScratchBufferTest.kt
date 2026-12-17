package com.xalitoria.k2wasm.runtime

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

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
        assertFailsWith<IndexOutOfBoundsException> { buffer.sliceAddress(60, 5) }
        assertEquals(buffer.addressAt(16), buffer.sliceAddress(16, 48))
    }

    @Test
    fun `rejects negative capacity consistently and supports unsigned utf8 and varint cursor ops`() {
        assertFailsWith<IndexOutOfBoundsException> { withScratchBuffer(-1) { } }

        withScratchBuffer(capacityBytes = 128) { buffer ->
            buffer.withCursor(startOffset = 4, limitOffset = 64) { cursor ->
                cursor.writeByte((-1).toByte())
                cursor.writeBoolean(true)
                cursor.writeBoolean(false)
                cursor.writeShortLe((-2).toShort())
                cursor.writeIntLe(-1)
                cursor.writeBytes(byteArrayOf(9, 8, 7))
                val utf8Len = cursor.writeUtf8("k2wasm")
                val varIntSamples = listOf(0, 1, 127, 128, 16_384, 778, Int.MAX_VALUE, -1)
                for (sample in varIntSamples) {
                    cursor.writeVarInt(sample)
                }

                cursor.reset()
                assertEquals(255, cursor.readUByte())
                assertEquals(true, cursor.readBoolean())
                assertEquals(false, cursor.readBoolean())
                assertEquals(65_534, cursor.readUShortLe())
                assertEquals(0xFFFF_FFFFL, cursor.readUIntLe())
                val raw = ByteArray(3)
                cursor.readBytes(raw)
                assertContentEquals(byteArrayOf(9, 8, 7), raw)
                assertEquals("k2wasm", cursor.readUtf8(utf8Len))
                for (sample in varIntSamples) {
                    assertEquals(sample, cursor.readVarInt())
                }
            }

            // 6 continuation bytes must fail VarInt decoding.
            buffer.withCursor { cursor ->
                repeat(6) { cursor.writeByte(0x80.toByte()) }
                cursor.reset()
                assertFailsWith<IllegalArgumentException> { cursor.readVarInt() }
            }
        }
    }

    @Test
    fun `enforces ScratchCursor sub-slice limits and constructor bounds`(): Unit = withScratchBuffer(capacityBytes = 64) { buffer ->
        for (i in 0 until 64) buffer.putByte(i, (i + 1).toByte())

        assertFailsWith<IndexOutOfBoundsException> { ScratchCursor(buffer, startOffset = -1, limitOffset = 8) }
        assertFailsWith<IndexOutOfBoundsException> { ScratchCursor(buffer, startOffset = 10, limitOffset = 8) }
        assertFailsWith<IndexOutOfBoundsException> { ScratchCursor(buffer, startOffset = 0, limitOffset = 65) }

        buffer.withCursor(startOffset = 8, limitOffset = 16) { cursor ->
            assertEquals(8, cursor.remaining)
            assertFailsWith<IndexOutOfBoundsException> { cursor.reset(7) }
            assertFailsWith<IndexOutOfBoundsException> { cursor.reset(17) }
            assertFailsWith<IndexOutOfBoundsException> { cursor.skip(-1) }
            assertFailsWith<IndexOutOfBoundsException> { cursor.skip(9) }

            cursor.skip(5) // 3 bytes remaining inside [8, 16)
            assertFailsWith<IndexOutOfBoundsException> { cursor.readIntLe() }
            assertFailsWith<IndexOutOfBoundsException> { cursor.readFloatLe() }
            assertFailsWith<IndexOutOfBoundsException> { cursor.readLongLe() }
            assertFailsWith<IndexOutOfBoundsException> { cursor.readDoubleLe() }
            assertFailsWith<IndexOutOfBoundsException> { cursor.writeIntLe(0x7F7F_7F7F) }
            assertFailsWith<IndexOutOfBoundsException> { cursor.writeFloatLe(1f) }
            assertFailsWith<IndexOutOfBoundsException> { cursor.writeLongLe(1L) }
            assertFailsWith<IndexOutOfBoundsException> { cursor.writeDoubleLe(1.0) }
            assertFailsWith<IndexOutOfBoundsException> { cursor.readBytes(ByteArray(4)) }
            assertFailsWith<IndexOutOfBoundsException> { cursor.writeBytes(ByteArray(4)) }
            assertFailsWith<IndexOutOfBoundsException> { cursor.readUtf8(4) }
            assertFailsWith<IndexOutOfBoundsException> { cursor.writeUtf8("abcd") }

            cursor.skip(2) // 1 byte remaining
            assertFailsWith<IndexOutOfBoundsException> { cursor.readShortLe() }
            assertFailsWith<IndexOutOfBoundsException> { cursor.writeShortLe(1) }
            assertEquals(16.toByte(), cursor.readByte())
            assertEquals(0, cursor.remaining)
            assertFailsWith<IndexOutOfBoundsException> { cursor.readByte() }
            assertFailsWith<IndexOutOfBoundsException> { cursor.writeByte(0) }
        }
        // Bytes outside [8, 16) were never modified.
        assertEquals(8.toByte(), buffer.getByte(7))
        assertEquals(17.toByte(), buffer.getByte(16))

        // Truncated VarInt hitting limitOffset throws IndexOutOfBoundsException.
        buffer.withCursor(startOffset = 20, limitOffset = 22) { cursor ->
            cursor.writeByte(0x80.toByte())
            cursor.writeByte(0x80.toByte())
            cursor.reset()
            assertFailsWith<IndexOutOfBoundsException> { cursor.readVarInt() }
        }
    }

    @Test
    fun `handles zero capacity unaligned reads IEEE-754 specials UTF-8 edge cases nesting and large buffers`() {
        withScratchBuffer(capacityBytes = 0) { empty ->
            assertEquals(0, empty.capacityBytes)
            assertEquals(empty.baseAddress, empty.addressAt(0))
            assertEquals(empty.baseAddress, empty.sliceAddress(0, 0))
            assertEquals(0, empty.writeUtf8(0, ""))
            assertEquals("", empty.readUtf8(0, 0))
            empty.clear(0, 0)
            assertFailsWith<IndexOutOfBoundsException> { empty.getByte(0) }
            assertFailsWith<IndexOutOfBoundsException> { empty.addressAt(1) }
            assertFailsWith<IndexOutOfBoundsException> { empty.writeUtf8(0, "a") }
        }

        withScratchBuffer(capacityBytes = 128) { outer ->
            // Unaligned primitive round-trips + overflow-safe bounds checks.
            outer.putShortLe(1, Short.MIN_VALUE)
            outer.putIntLe(3, Int.MIN_VALUE)
            outer.putLongLe(7, Long.MIN_VALUE)
            outer.putFloatLe(15, -0.0f)
            outer.putDoubleLe(19, Double.NEGATIVE_INFINITY)
            outer.putFloatLe(27, Float.NaN)
            outer.putDoubleLe(31, Double.NaN)
            outer.putDoubleLe(39, Double.POSITIVE_INFINITY)

            assertEquals(Short.MIN_VALUE, outer.getShortLe(1))
            assertEquals(Int.MIN_VALUE, outer.getIntLe(3))
            assertEquals(Long.MIN_VALUE, outer.getLongLe(7))
            assertEquals((-0.0f).toRawBits(), outer.getFloatLe(15).toRawBits())
            assertEquals(Double.NEGATIVE_INFINITY, outer.getDoubleLe(19))
            assertTrue(outer.getFloatLe(27).isNaN())
            assertTrue(outer.getDoubleLe(31).isNaN())
            assertEquals(Double.POSITIVE_INFINITY, outer.getDoubleLe(39))

            assertFailsWith<IndexOutOfBoundsException> { outer.sliceAddress(Int.MAX_VALUE, 1) }
            assertFailsWith<IndexOutOfBoundsException> { outer.sliceAddress(1, Int.MAX_VALUE) }
            assertFailsWith<IndexOutOfBoundsException> { outer.sliceAddress(-1, 1) }
            assertFailsWith<IndexOutOfBoundsException> { outer.writeBytes(0, byteArrayOf(1, 2), sourceOffset = 1, length = 2) }
            assertFailsWith<IndexOutOfBoundsException> { outer.readBytes(0, ByteArray(2), destinationOffset = 2, length = 1) }

            // Multi-byte UTF-8 including 3-byte CJK, 4-byte surrogate pair, and lone surrogate -> U+FFFD.
            val text = "Aé€日本語\uD834\uDD1E"
            val written = outer.writeUtf8(50, text)
            assertEquals(1 + 2 + 3 + 9 + 4, written)
            assertEquals(text, outer.readUtf8(50, written))

            val loneLen = outer.writeUtf8(80, "\uD800x\uDC00")
            assertEquals(7, loneLen)
            assertEquals("\uFFFDx\uFFFD", outer.readUtf8(80, loneLen))

            // Multi-byte UTF-8 overflow leaves cursor position untouched.
            outer.withCursor(startOffset = 90, limitOffset = 92) { cursor ->
                assertFailsWith<IndexOutOfBoundsException> { cursor.writeUtf8("€") }
                assertEquals(90, cursor.position)
            }

            // Nested re-entrant scratch buffer must not clobber outer contents.
            withScratchBuffer(capacityBytes = 64) { inner ->
                inner.putIntLe(0, 0x1234_5678)
                inner.putIntLe(60, 0x7654_3210)
                assertEquals(0x1234_5678, inner.getIntLe(0))
                assertEquals(0x7654_3210, inner.getIntLe(60))
            }
            assertEquals(Int.MIN_VALUE, outer.getIntLe(3))
            assertEquals(text, outer.readUtf8(50, written))
        }

        // Large buffer (> 1 Wasm 64 KiB page) to exercise memory growth.
        withScratchBuffer(capacityBytes = 131_072) { large ->
            large.putLongLe(0, 0x0102_0304_0506_0708L)
            large.putLongLe(131_064, 0x1112_1314_1516_1718L)
            assertEquals(0x0102_0304_0506_0708L, large.getLongLe(0))
            assertEquals(0x1112_1314_1516_1718L, large.getLongLe(131_064))
            assertFailsWith<IndexOutOfBoundsException> { large.getByte(131_072) }
        }
    }

    @Test
    fun `round trips all VarInt encoding width boundaries`() = withScratchBuffer(capacityBytes = 128) { buffer ->
        val cases = listOf(
            0 to 1,
            127 to 1,
            128 to 2,
            16_383 to 2,
            16_384 to 3,
            2_097_151 to 3,
            2_097_152 to 4,
            268_435_455 to 4,
            268_435_456 to 5,
            Int.MAX_VALUE to 5,
            Int.MIN_VALUE to 5,
            -1 to 5,
        )
        buffer.withCursor { cursor ->
            for ((value, expectedWidth) in cases) {
                assertEquals(expectedWidth, cursor.writeVarInt(value), "width for $value")
            }
            cursor.reset()
            for ((value, _) in cases) {
                assertEquals(value, cursor.readVarInt(), "round-trip for $value")
            }
        }
    }

    @Test
    fun `round trips big-endian primitives on ScratchBuffer and ScratchCursor`(): Unit {
        withScratchBuffer(capacityBytes = 128) { buffer ->
            buffer.putShortBe(0, 0x1234)
            assertEquals(0x12.toByte(), buffer.getByte(0))
            assertEquals(0x34.toByte(), buffer.getByte(1))
            assertEquals(0x1234.toShort(), buffer.getShortBe(0))

            buffer.putIntBe(2, 0x0102_0304)
            assertEquals(0x01.toByte(), buffer.getByte(2))
            assertEquals(0x04.toByte(), buffer.getByte(5))
            assertEquals(0x0102_0304, buffer.getIntBe(2))

            buffer.putLongBe(6, 0x0102_0304_0506_0708L)
            assertEquals(0x01.toByte(), buffer.getByte(6))
            assertEquals(0x08.toByte(), buffer.getByte(13))
            assertEquals(0x0102_0304_0506_0708L, buffer.getLongBe(6))

            buffer.putFloatBe(15, -0.0f)
            assertEquals((-0.0f).toRawBits(), buffer.getFloatBe(15).toRawBits())
            buffer.putFloatBe(19, 12.5f)
            assertEquals(12.5f, buffer.getFloatBe(19))

            buffer.putDoubleBe(23, -42.75)
            assertEquals(-42.75, buffer.getDoubleBe(23))
            buffer.putDoubleBe(31, Double.NaN)
            assertTrue(buffer.getDoubleBe(31).isNaN())

            assertFailsWith<IndexOutOfBoundsException> { buffer.getShortBe(127) }
            assertFailsWith<IndexOutOfBoundsException> { buffer.putIntBe(125, 1) }
            assertFailsWith<IndexOutOfBoundsException> { buffer.getLongBe(121) }

            buffer.withCursor(startOffset = 40, limitOffset = 72) { cursor ->
                cursor.writeShortBe(0xBEEF.toShort())
                cursor.writeIntBe(0xCAFE_BABE.toInt())
                cursor.writeLongBe(-0x1122_3344_5566_7788L)
                cursor.writeFloatBe(3.25f)
                cursor.writeDoubleBe(99.125)
                assertEquals(6, cursor.remaining)
                assertFailsWith<IndexOutOfBoundsException> { cursor.writeLongBe(0L) }

                cursor.reset()
                assertEquals(0xBEEF, cursor.readUShortBe())
                assertEquals(0xCAFE_BABEL, cursor.readUIntBe())
                assertEquals(-0x1122_3344_5566_7788L, cursor.readLongBe())
                assertEquals(3.25f, cursor.readFloatBe())
                assertEquals(99.125, cursor.readDoubleBe())
                assertFailsWith<IndexOutOfBoundsException> { cursor.readDoubleBe() }
            }
        }
    }

    @Test
    fun `allocates reusable ScratchBuffer with persistence disjointness and bounds checks`(): Unit {
        assertFailsWith<IndexOutOfBoundsException> { allocateScratchBuffer(-1) }
        val empty = allocateScratchBuffer(0)
        assertEquals(0, empty.capacityBytes)
        assertFailsWith<IndexOutOfBoundsException> { empty.getByte(0) }

        val first = allocateScratchBuffer(64)
        val second = allocateScratchBuffer(64)
        first.putLongBe(0, 0x1122_3344_5566_7788L)
        first.putIntLe(60, 123_456)
        second.putLongBe(0, 0x7766_5544_3322_1100L)

        withScratchBuffer(64) { scoped ->
            scoped.putLongBe(0, 0x0F0E_0D0C_0B0A_0908L)
            assertEquals(0x0F0E_0D0C_0B0A_0908L, scoped.getLongBe(0))
        }

        // Neither the second reusable buffer nor the scoped buffer may clobber the first.
        assertEquals(0x1122_3344_5566_7788L, first.getLongBe(0))
        assertEquals(123_456, first.getIntLe(60))
        assertEquals(0x7766_5544_3322_1100L, second.getLongBe(0))
        assertFailsWith<IndexOutOfBoundsException> { first.getByte(64) }
    }

    @Test
    fun `rejects use after release of scoped ScratchBuffer`() {
        var escaped: ScratchBuffer? = null
        withScratchBuffer(capacityBytes = 16) { buffer ->
            buffer.putIntLe(0, 7)
            assertEquals(7, buffer.getIntLe(0))
            escaped = buffer
        }
        val stale = escaped!!
        assertFailsWith<IllegalStateException> { stale.getByte(0) }
        assertFailsWith<IllegalStateException> { stale.putByte(0, 1) }
        assertFailsWith<IllegalStateException> { stale.addressAt(0) }
        assertFailsWith<IllegalStateException> { stale.clear(0, 4) }

        var escapedOnThrow: ScratchBuffer? = null
        assertFailsWith<IllegalArgumentException> {
            withScratchBuffer(capacityBytes = 8) { buffer ->
                escapedOnThrow = buffer
                throw IllegalArgumentException("boom")
            }
        }
        assertFailsWith<IllegalStateException> { escapedOnThrow!!.getByte(0) }
    }

    @Test
    fun `keeps readVarInt and writeVarInt atomic and rejects 5th-byte overflow`() = withScratchBuffer(capacityBytes = 32) { buffer ->
        // 5th byte 0x10 sets bit 32 (overflows unsigned 32-bit LEB128).
        val overflowBytes = byteArrayOf(
            0x80.toByte(),
            0x80.toByte(),
            0x80.toByte(),
            0x80.toByte(),
            0x10.toByte(),
        )
        buffer.writeBytes(4, overflowBytes)
        buffer.withCursor(startOffset = 4, limitOffset = 16) { cursor ->
            assertFailsWith<IllegalArgumentException> { cursor.readVarInt() }
            assertEquals(4, cursor.position, "readVarInt must not advance position on 5th-byte overflow")
        }

        // Truncated VarInt must not advance position.
        buffer.putByte(10, 0x80.toByte())
        buffer.putByte(11, 0x81.toByte())
        buffer.withCursor(startOffset = 10, limitOffset = 12) { cursor ->
            assertFailsWith<IndexOutOfBoundsException> { cursor.readVarInt() }
            assertEquals(10, cursor.position, "readVarInt must not advance position on truncation")
        }

        // writeVarInt with insufficient remaining space must not advance position or write partial bytes.
        buffer.putByte(20, 0x5A)
        buffer.putByte(21, 0x5B)
        buffer.withCursor(startOffset = 20, limitOffset = 22) { cursor ->
            assertFailsWith<IndexOutOfBoundsException> { cursor.writeVarInt(16_384) } // needs 3 bytes
            assertEquals(20, cursor.position, "writeVarInt must not advance position on overflow")
        }
        assertEquals(0x5A.toByte(), buffer.getByte(20))
        assertEquals(0x5B.toByte(), buffer.getByte(21))
    }
}
