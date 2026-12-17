package com.xalitoria.k2wasm.runtime

/** Default scratch buffer capacity (64 KiB = 1 WebAssembly linear memory page). */
public const val DEFAULT_SCRATCH_CAPACITY_BYTES: Int = 65_536

/**
 * Allocates a bounds-checked [ScratchBuffer] of [capacityBytes] for the duration of [block] and
 * releases it automatically upon return (even on exception).
 *
 * **Lifetime contract**: Callers must **not** retain or return the [ScratchBuffer] (or any
 * [ScratchCursor] wrapping it) beyond [block]. Accessing a released buffer throws
 * [IllegalStateException] on both `wasmWasi` and non-Wasm targets so escaped references fail loudly
 * in unit tests as well as at runtime.
 *
 * On `wasmWasi`, this delegates directly to Kotlin's public `withScopedMemoryAllocator`, so it
 * never overwrites offset `0` or static data, never leaks linear memory, is re-entrant for nested
 * calls, and requires zero internal stdlib APIs.
 *
 * On `jvm`, `wasmJs`, and Kotlin/Native targets, this allocates a `ByteArray`-backed [ScratchBuffer]
 * (with `baseAddress == 0`) so `commonMain` code can be unit-tested natively without a Wasm runtime.
 */
public expect inline fun <R> withScratchBuffer(
    capacityBytes: Int = DEFAULT_SCRATCH_CAPACITY_BYTES,
    block: (ScratchBuffer) -> R,
): R

/**
 * Allocates a reusable, persistent [ScratchBuffer] of [capacityBytes] intended to be stored once
 * (for example, in a top-level `private val` or singleton field) and reused across repeated
 * `@WasmExport` calls with zero per-call allocation (allowing hot-path exports to be annotated
 * with [WasmNoAlloc]).
 *
 * On `wasmWasi`, the region is allocated once from Kotlin's linear-memory allocator (8-byte
 * aligned, never overwriting address `0`, and disjoint from [withScratchBuffer], `println`, and
 * WASI calls) and remains reserved for the lifetime of the WebAssembly module instance. Callers
 * must not share the same [ScratchBuffer] across overlapping/re-entrant calls; use
 * [withScratchBuffer] when scoped, re-entrant, auto-freed temporary buffers are needed.
 *
 * Note: because Kotlin/Wasm 2.5.0 emits `(memory 0)` and its internal `FreeListAllocator` manages
 * linear memory starting at address `8`, this function still uses Kotlin's allocator for the
 * one-time reservation rather than silently bypassing it. Kotlin/Wasm initializes top-level `val`
 * properties lazily on the first export call into that file (not inside `_initialize()`), so if a
 * hot export lives in its own file (or an init export like `on_enable()` isn't invoked first), the
 * very first call pays the one-time `FreeListAllocator` setup cost (typically ~100 fuel) — leave
 * enough fuel headroom on `on_enable()` or that first call.
 *
 * On `jvm`, `wasmJs`, and Kotlin/Native targets, this allocates a `ByteArray`-backed [ScratchBuffer].
 */
public expect fun allocateScratchBuffer(
    capacityBytes: Int = DEFAULT_SCRATCH_CAPACITY_BYTES,
): ScratchBuffer

/**
 * Reusable, bounds-checked linear-memory scratch buffer for host ABI marshaling (supporting both
 * little-endian and big-endian primitives).
 *
 * Obtain a scoped instance via [withScratchBuffer] or a persistent reusable instance via
 * [allocateScratchBuffer]. On non-Wasm targets, you may also inspect the backing array via
 * `backingArray()`.
 */
public expect class ScratchBuffer {
    /** Total usable size of this scratch buffer in bytes. */
    public val capacityBytes: Int

    /**
     * Base linear-memory byte address of index `0` inside the module's exported `"memory"`.
     * Returns `0` on non-Wasm targets where linear memory is backed by a heap [ByteArray].
     */
    public val baseAddress: Int

    /** Returns the linear-memory byte address at [offset] (checked against `0..capacityBytes`). */
    public fun addressAt(offset: Int): Int

    /** Reads a single signed byte at [offset]. */
    public fun getByte(offset: Int): Byte

    /** Writes a single byte at [offset]. */
    public fun putByte(offset: Int, value: Byte)

    /** Reads a 16-bit little-endian integer at [offset]. */
    public fun getShortLe(offset: Int): Short

    /** Writes a 16-bit little-endian integer at [offset]. */
    public fun putShortLe(offset: Int, value: Short)

    /** Reads a 32-bit little-endian integer at [offset]. */
    public fun getIntLe(offset: Int): Int

    /** Writes a 32-bit little-endian integer at [offset]. */
    public fun putIntLe(offset: Int, value: Int)

    /** Reads a 64-bit little-endian integer at [offset]. */
    public fun getLongLe(offset: Int): Long

    /** Writes a 64-bit little-endian integer at [offset]. */
    public fun putLongLe(offset: Int, value: Long)

    /** Reads an IEEE-754 little-endian 32-bit float at [offset]. */
    public fun getFloatLe(offset: Int): Float

    /** Writes an IEEE-754 little-endian 32-bit float at [offset]. */
    public fun putFloatLe(offset: Int, value: Float)

    /** Reads an IEEE-754 little-endian 64-bit double at [offset]. */
    public fun getDoubleLe(offset: Int): Double

    /** Writes an IEEE-754 little-endian 64-bit double at [offset]. */
    public fun putDoubleLe(offset: Int, value: Double)

    /** Reads a 16-bit big-endian (network byte order) integer at [offset]. */
    public fun getShortBe(offset: Int): Short

    /** Writes a 16-bit big-endian (network byte order) integer at [offset]. */
    public fun putShortBe(offset: Int, value: Short)

    /** Reads a 32-bit big-endian (network byte order) integer at [offset]. */
    public fun getIntBe(offset: Int): Int

    /** Writes a 32-bit big-endian (network byte order) integer at [offset]. */
    public fun putIntBe(offset: Int, value: Int)

    /** Reads a 64-bit big-endian (network byte order) integer at [offset]. */
    public fun getLongBe(offset: Int): Long

    /** Writes a 64-bit big-endian (network byte order) integer at [offset]. */
    public fun putLongBe(offset: Int, value: Long)

    /** Reads an IEEE-754 big-endian 32-bit float at [offset]. */
    public fun getFloatBe(offset: Int): Float

    /** Writes an IEEE-754 big-endian 32-bit float at [offset]. */
    public fun putFloatBe(offset: Int, value: Float)

    /** Reads an IEEE-754 big-endian 64-bit double at [offset]. */
    public fun getDoubleBe(offset: Int): Double

    /** Writes an IEEE-754 big-endian 64-bit double at [offset]. */
    public fun putDoubleBe(offset: Int, value: Double)

    /** Copies [length] bytes from [source] starting at [sourceOffset] into this buffer at [offset]. */
    public fun writeBytes(
        offset: Int,
        source: ByteArray,
        sourceOffset: Int = 0,
        length: Int = source.size - sourceOffset,
    )

    /** Copies [length] bytes from this buffer starting at [offset] into [destination] at [destinationOffset]. */
    public fun readBytes(
        offset: Int,
        destination: ByteArray,
        destinationOffset: Int = 0,
        length: Int = destination.size - destinationOffset,
    )

    /**
     * Encodes [value] as UTF-8 directly into this buffer starting at [offset] without allocating a
     * temporary `ByteArray`, returning the number of bytes written.
     */
    public fun writeUtf8(offset: Int, value: CharSequence): Int

    /** Decodes [byteLength] UTF-8 bytes starting at [offset] into a Kotlin [String] (allocates on heap). */
    public fun readUtf8(offset: Int, byteLength: Int): String

    /** Zero-fills [length] bytes starting at [offset]. */
    public fun clear(offset: Int = 0, length: Int = capacityBytes - offset)
}

/**
 * Lightweight, bounds-checked cursor over a [ScratchBuffer] slice for sequential little-endian and
 * big-endian binary reading and writing (e.g., fixed-width event payloads, packets, or host ABI
 * structs).
 *
 * **Allocation note**: `ScratchCursor` is a regular heap-allocated class (not allocation-free per
 * construction). Constructing `ScratchCursor(...)` or calling [withCursor] inside a [WasmNoAlloc]
 * scope allocates on the WasmGC heap and is flagged by the compiler plugin. For zero-allocation hot
 * paths, construct a `ScratchCursor` once alongside a persistent [allocateScratchBuffer] and reuse
 * it via [reset].
 */
public class ScratchCursor(
    private val buffer: ScratchBuffer,
    private val startOffset: Int = 0,
    private val limitOffset: Int = buffer.capacityBytes,
) {
    init {
        checkBounds(startOffset >= 0 && limitOffset >= startOffset && limitOffset <= buffer.capacityBytes)
    }

    public var position: Int = startOffset
        private set

    public val remaining: Int
        get() = limitOffset - position

    private fun requireRemaining(byteCount: Int) {
        checkBounds(byteCount >= 0 && byteCount <= remaining)
    }

    public fun reset(newPosition: Int = startOffset) {
        checkBounds(newPosition >= startOffset && newPosition <= limitOffset)
        position = newPosition
    }

    public fun skip(byteCount: Int) {
        requireRemaining(byteCount)
        position += byteCount
    }

    public fun readByte(): Byte {
        requireRemaining(1)
        val value = buffer.getByte(position)
        position += 1
        return value
    }

    public fun readUByte(): Int = readByte().toInt() and 0xFF

    public fun readBoolean(): Boolean = readByte().toInt() != 0

    public fun readShortLe(): Short {
        requireRemaining(2)
        val value = buffer.getShortLe(position)
        position += 2
        return value
    }

    public fun readUShortLe(): Int = readShortLe().toInt() and 0xFFFF

    public fun readIntLe(): Int {
        requireRemaining(4)
        val value = buffer.getIntLe(position)
        position += 4
        return value
    }

    public fun readUIntLe(): Long = readIntLe().toLong() and 0xFFFF_FFFFL

    public fun readLongLe(): Long {
        requireRemaining(8)
        val value = buffer.getLongLe(position)
        position += 8
        return value
    }

    public fun readFloatLe(): Float {
        requireRemaining(4)
        val value = buffer.getFloatLe(position)
        position += 4
        return value
    }

    public fun readDoubleLe(): Double {
        requireRemaining(8)
        val value = buffer.getDoubleLe(position)
        position += 8
        return value
    }

    public fun readShortBe(): Short {
        requireRemaining(2)
        val value = buffer.getShortBe(position)
        position += 2
        return value
    }

    public fun readUShortBe(): Int = readShortBe().toInt() and 0xFFFF

    public fun readIntBe(): Int {
        requireRemaining(4)
        val value = buffer.getIntBe(position)
        position += 4
        return value
    }

    public fun readUIntBe(): Long = readIntBe().toLong() and 0xFFFF_FFFFL

    public fun readLongBe(): Long {
        requireRemaining(8)
        val value = buffer.getLongBe(position)
        position += 8
        return value
    }

    public fun readFloatBe(): Float {
        requireRemaining(4)
        val value = buffer.getFloatBe(position)
        position += 4
        return value
    }

    public fun readDoubleBe(): Double {
        requireRemaining(8)
        val value = buffer.getDoubleBe(position)
        position += 8
        return value
    }

    public fun readBytes(
        destination: ByteArray,
        destinationOffset: Int = 0,
        length: Int = destination.size - destinationOffset,
    ) {
        requireRemaining(length)
        buffer.readBytes(position, destination, destinationOffset, length)
        position += length
    }

    /** Decodes [byteLength] UTF-8 bytes starting at [position] into a [String] (allocates on heap). */
    public fun readUtf8(byteLength: Int): String {
        requireRemaining(byteLength)
        val value = buffer.readUtf8(position, byteLength)
        position += byteLength
        return value
    }

    /**
     * Reads a 1–5 byte unsigned 32-bit LEB128 VarInt (returning its raw two's-complement 32-bit
     * bit pattern, matching WebAssembly `u32`, Protobuf `uint32`, and Minecraft `VarInt` — note
     * that `-1` is encoded as 5 bytes `FF FF FF FF 0F`, unlike WebAssembly signed `s32` or
     * Protobuf `int32`).
     *
     * This operation is atomic: on truncation ([IndexOutOfBoundsException]) or 5th-byte overflow /
     * >5-byte input ([IllegalArgumentException]), [position] is left unchanged.
     */
    public fun readVarInt(): Int {
        var cursor = position
        var result = 0
        var shift = 0
        while (true) {
            if (cursor >= limitOffset) throwIndexOutOfBounds("Truncated VarInt")
            val byte = buffer.getByte(cursor++).toInt() and 0xFF
            if (shift == 28 && (byte and 0xF0) != 0) {
                throwIllegalArgument("VarInt exceeds 32-bit unsigned range")
            }
            result = result or ((byte and 0x7F) shl shift)
            if ((byte and 0x80) == 0) {
                position = cursor
                return result
            }
            shift += 7
        }
    }

    public fun writeByte(value: Byte) {
        requireRemaining(1)
        buffer.putByte(position, value)
        position += 1
    }

    public fun writeBoolean(value: Boolean) {
        writeByte(if (value) 1 else 0)
    }

    public fun writeShortLe(value: Short) {
        requireRemaining(2)
        buffer.putShortLe(position, value)
        position += 2
    }

    public fun writeIntLe(value: Int) {
        requireRemaining(4)
        buffer.putIntLe(position, value)
        position += 4
    }

    public fun writeLongLe(value: Long) {
        requireRemaining(8)
        buffer.putLongLe(position, value)
        position += 8
    }

    public fun writeFloatLe(value: Float) {
        requireRemaining(4)
        buffer.putFloatLe(position, value)
        position += 4
    }

    public fun writeDoubleLe(value: Double) {
        requireRemaining(8)
        buffer.putDoubleLe(position, value)
        position += 8
    }

    public fun writeShortBe(value: Short) {
        requireRemaining(2)
        buffer.putShortBe(position, value)
        position += 2
    }

    public fun writeIntBe(value: Int) {
        requireRemaining(4)
        buffer.putIntBe(position, value)
        position += 4
    }

    public fun writeLongBe(value: Long) {
        requireRemaining(8)
        buffer.putLongBe(position, value)
        position += 8
    }

    public fun writeFloatBe(value: Float) {
        requireRemaining(4)
        buffer.putFloatBe(position, value)
        position += 4
    }

    public fun writeDoubleBe(value: Double) {
        requireRemaining(8)
        buffer.putDoubleBe(position, value)
        position += 8
    }

    public fun writeBytes(
        source: ByteArray,
        sourceOffset: Int = 0,
        length: Int = source.size - sourceOffset,
    ) {
        requireRemaining(length)
        buffer.writeBytes(position, source, sourceOffset, length)
        position += length
    }

    public fun writeUtf8(value: CharSequence): Int {
        val written = Utf8ScratchCodec.encodeInto(value, position, remaining) { targetOffset, byte ->
            buffer.putByte(targetOffset, byte)
        }
        position += written
        return written
    }

    /**
     * Writes a 1–5 byte unsigned 32-bit LEB128 VarInt (two's-complement 32-bit bit pattern; see
     * [readVarInt]) and returns the number of bytes written.
     *
     * This operation is atomic: if [remaining] is smaller than the encoded length,
     * [IndexOutOfBoundsException] is thrown before writing any bytes or advancing [position].
     */
    public fun writeVarInt(value: Int): Int {
        val needed = varIntLength(value)
        requireRemaining(needed)
        var remainingBits = value
        var cursor = position
        do {
            var byte = remainingBits and 0x7F
            remainingBits = remainingBits ushr 7
            if (remainingBits != 0) byte = byte or 0x80
            buffer.putByte(cursor++, byte.toByte())
        } while (remainingBits != 0)
        position = cursor
        return needed
    }
}

private fun varIntLength(value: Int): Int = when {
    (value and 0.inv().shl(7)) == 0 -> 1
    (value and 0.inv().shl(14)) == 0 -> 2
    (value and 0.inv().shl(21)) == 0 -> 3
    (value and 0.inv().shl(28)) == 0 -> 4
    else -> 5
}

/**
 * Validates that `[offset, offset + length)` fits inside this [ScratchBuffer] and returns the
 * linear-memory start address of that slice (safer than [ScratchBuffer.addressAt] when passing
 * `(ptr, len)` pairs to host imports).
 */
public fun ScratchBuffer.sliceAddress(offset: Int, length: Int): Int {
    checkSlice(capacityBytes, offset, length)
    return addressAt(offset)
}

/**
 * Allocates a new [ScratchCursor] bounded to `[startOffset, limitOffset)` and passes it to [block].
 *
 * Note: Because this constructs a heap-allocated [ScratchCursor], it is flagged inside
 * [WasmNoAlloc] scopes. Reuse a pre-allocated [ScratchCursor] via [ScratchCursor.reset] on
 * allocation-free hot paths.
 */
public inline fun <R> ScratchBuffer.withCursor(
    startOffset: Int = 0,
    limitOffset: Int = capacityBytes,
    block: (ScratchCursor) -> R,
): R {
    checkBounds(startOffset >= 0 && limitOffset >= startOffset && limitOffset <= capacityBytes)
    return block(ScratchCursor(this, startOffset, limitOffset))
}

internal object Utf8ScratchCodec {
    /** Returns the exact UTF-8 byte count of [value] (replacing unpaired surrogates with U+FFFD). */
    internal fun encodedLength(value: CharSequence): Int {
        var total = 0
        var i = 0
        val length = value.length
        while (i < length) {
            val cu = value[i].code
            when {
                cu < 0x80 -> total += 1
                cu < 0x800 -> total += 2
                cu in 0xD800..0xDBFF && i + 1 < length && value[i + 1].code in 0xDC00..0xDFFF -> {
                    total += 4
                    i++
                }
                else -> total += 3
            }
            i++
        }
        return total
    }

    internal inline fun encodeInto(
        value: CharSequence,
        startOffset: Int,
        capacityBytes: Int,
        putByte: (offset: Int, byte: Byte) -> Unit,
    ): Int {
        checkBounds(value.length <= capacityBytes && encodedLength(value) <= capacityBytes)
        var cursor = startOffset
        var charIndex = 0
        val length = value.length
        while (charIndex < length) {
            val codeUnit = value[charIndex].code
            when {
                codeUnit < 0x80 -> {
                    putByte(cursor++, codeUnit.toByte())
                }
                codeUnit < 0x800 -> {
                    putByte(cursor++, (0xC0 or (codeUnit ushr 6)).toByte())
                    putByte(cursor++, (0x80 or (codeUnit and 0x3F)).toByte())
                }
                codeUnit in 0xD800..0xDBFF && charIndex + 1 < length && value[charIndex + 1].code in 0xDC00..0xDFFF -> {
                    val lowSurrogate = value[++charIndex].code
                    val codePoint = 0x10000 + (((codeUnit - 0xD800) shl 10) or (lowSurrogate - 0xDC00))
                    putByte(cursor++, (0xF0 or (codePoint ushr 18)).toByte())
                    putByte(cursor++, (0x80 or ((codePoint ushr 12) and 0x3F)).toByte())
                    putByte(cursor++, (0x80 or ((codePoint ushr 6) and 0x3F)).toByte())
                    putByte(cursor++, (0x80 or (codePoint and 0x3F)).toByte())
                }
                codeUnit in 0xD800..0xDFFF -> {
                    putByte(cursor++, 0xEF.toByte())
                    putByte(cursor++, 0xBF.toByte())
                    putByte(cursor++, 0xBD.toByte())
                }
                else -> {
                    putByte(cursor++, (0xE0 or (codeUnit ushr 12)).toByte())
                    putByte(cursor++, (0x80 or ((codeUnit ushr 6) and 0x3F)).toByte())
                    putByte(cursor++, (0x80 or (codeUnit and 0x3F)).toByte())
                }
            }
            charIndex++
        }
        return cursor - startOffset
    }
}

internal expect fun throwIllegalArgument(message: String): Nothing

internal expect fun throwIndexOutOfBounds(message: String): Nothing

@PublishedApi
internal fun checkBounds(condition: Boolean) {
    if (!condition) throw IndexOutOfBoundsException()
}

internal fun checkSlice(capacityBytes: Int, offset: Int, length: Int) {
    if (offset < 0 || length < 0 || offset > capacityBytes - length) {
        throw IndexOutOfBoundsException()
    }
}

internal fun reverseShortBytes(value: Short): Short {
    val bits = value.toInt()
    return (((bits and 0xFF) shl 8) or ((bits ushr 8) and 0xFF)).toShort()
}

internal fun reverseIntBytes(value: Int): Int =
    ((value and 0x0000_00FF) shl 24) or
        ((value and 0x0000_FF00) shl 8) or
        ((value ushr 8) and 0x0000_FF00) or
        ((value ushr 24) and 0x0000_00FF)

internal fun reverseLongBytes(value: Long): Long {
    val low = reverseIntBytes(value.toInt()).toLong() shl 32
    val high = reverseIntBytes((value ushr 32).toInt()).toLong() and 0xFFFF_FFFFL
    return low or high
}
