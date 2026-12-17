@file:OptIn(UnsafeWasmMemoryApi::class, ExperimentalWasmInterop::class)

package com.xalitoria.k2wasm.runtime

import kotlin.wasm.ExperimentalWasmInterop
import kotlin.wasm.unsafe.ComponentModelInternalApi
import kotlin.wasm.unsafe.Pointer
import kotlin.wasm.unsafe.UnsafeWasmMemoryApi
import kotlin.wasm.unsafe.componentModelRealloc
import kotlin.wasm.unsafe.withScopedMemoryAllocator

@OptIn(UnsafeWasmMemoryApi::class)
public actual inline fun <R> withScratchBuffer(
    capacityBytes: Int,
    block: (ScratchBuffer) -> R,
): R {
    checkBounds(capacityBytes >= 0 && capacityBytes <= Int.MAX_VALUE - 7)
    return withScopedMemoryAllocator { allocator ->
        val alignedSize = (capacityBytes.coerceAtLeast(8) + 7) and 7.inv()
        val pointer = allocator.allocate(alignedSize)
        val buffer = ScratchBuffer(pointer, capacityBytes)
        try {
            block(buffer)
        } finally {
            buffer.release()
        }
    }
}

@OptIn(UnsafeWasmMemoryApi::class, ComponentModelInternalApi::class)
public actual fun allocateScratchBuffer(capacityBytes: Int): ScratchBuffer {
    checkBounds(capacityBytes >= 0 && capacityBytes <= Int.MAX_VALUE - 7)
    val alignedSize = (capacityBytes.coerceAtLeast(8) + 7) and 7.inv()
    val address = componentModelRealloc(originalPtr = 0, originalSize = 0, newSize = alignedSize)
    // Check != 0 (not > 0) so valid wasm32 linear-memory addresses >= 2 GiB are accepted.
    checkBounds(address != 0)
    return ScratchBuffer(Pointer(address.toUInt()), capacityBytes)
}

// Intentionally throw message-less exceptions on wasmWasi so k2wasm-runtime never roots Kotlin's string pool.
internal actual fun throwIllegalArgument(message: String): Nothing =
    throw IllegalArgumentException()

internal actual fun throwIndexOutOfBounds(message: String): Nothing =
    throw IndexOutOfBoundsException()

/**
 * WebAssembly (`wasmWasi`) linear-memory implementation of [ScratchBuffer] backed by Kotlin's
 * public [withScopedMemoryAllocator] (for scoped [withScratchBuffer] calls) or
 * [componentModelRealloc] (for persistent [allocateScratchBuffer] reservations).
 */
@OptIn(UnsafeWasmMemoryApi::class)
public actual class ScratchBuffer @PublishedApi internal constructor(
    private val basePointer: Pointer,
    public actual val capacityBytes: Int,
) {
    private var released: Boolean = false

    @PublishedApi
    internal fun release() {
        released = true
    }

    private fun ensureActive() {
        if (released) throw IllegalStateException()
    }

    public actual val baseAddress: Int
        get() {
            ensureActive()
            return basePointer.address.toInt()
        }

    public actual fun addressAt(offset: Int): Int {
        ensureActive()
        checkBounds(offset in 0..capacityBytes)
        return (basePointer + offset).address.toInt()
    }

    public actual fun getByte(offset: Int): Byte {
        ensureActive()
        checkBounds(offset in 0 until capacityBytes)
        return (basePointer + offset).loadByte()
    }

    public actual fun putByte(offset: Int, value: Byte) {
        ensureActive()
        checkBounds(offset in 0 until capacityBytes)
        (basePointer + offset).storeByte(value)
    }

    public actual fun getShortLe(offset: Int): Short {
        ensureActive()
        checkSlice(capacityBytes, offset, 2)
        return (basePointer + offset).loadShort()
    }

    public actual fun putShortLe(offset: Int, value: Short) {
        ensureActive()
        checkSlice(capacityBytes, offset, 2)
        (basePointer + offset).storeShort(value)
    }

    public actual fun getIntLe(offset: Int): Int {
        ensureActive()
        checkSlice(capacityBytes, offset, 4)
        return (basePointer + offset).loadInt()
    }

    public actual fun putIntLe(offset: Int, value: Int) {
        ensureActive()
        checkSlice(capacityBytes, offset, 4)
        (basePointer + offset).storeInt(value)
    }

    public actual fun getLongLe(offset: Int): Long {
        ensureActive()
        checkSlice(capacityBytes, offset, 8)
        return (basePointer + offset).loadLong()
    }

    public actual fun putLongLe(offset: Int, value: Long) {
        ensureActive()
        checkSlice(capacityBytes, offset, 8)
        (basePointer + offset).storeLong(value)
    }

    public actual fun getFloatLe(offset: Int): Float = Float.fromBits(getIntLe(offset))

    public actual fun putFloatLe(offset: Int, value: Float) {
        putIntLe(offset, value.toRawBits())
    }

    public actual fun getDoubleLe(offset: Int): Double = Double.fromBits(getLongLe(offset))

    public actual fun putDoubleLe(offset: Int, value: Double) {
        putLongLe(offset, value.toRawBits())
    }

    public actual fun getShortBe(offset: Int): Short = reverseShortBytes(getShortLe(offset))

    public actual fun putShortBe(offset: Int, value: Short) {
        putShortLe(offset, reverseShortBytes(value))
    }

    public actual fun getIntBe(offset: Int): Int = reverseIntBytes(getIntLe(offset))

    public actual fun putIntBe(offset: Int, value: Int) {
        putIntLe(offset, reverseIntBytes(value))
    }

    public actual fun getLongBe(offset: Int): Long = reverseLongBytes(getLongLe(offset))

    public actual fun putLongBe(offset: Int, value: Long) {
        putLongLe(offset, reverseLongBytes(value))
    }

    public actual fun getFloatBe(offset: Int): Float = Float.fromBits(getIntBe(offset))

    public actual fun putFloatBe(offset: Int, value: Float) {
        putIntBe(offset, value.toRawBits())
    }

    public actual fun getDoubleBe(offset: Int): Double = Double.fromBits(getLongBe(offset))

    public actual fun putDoubleBe(offset: Int, value: Double) {
        putLongBe(offset, value.toRawBits())
    }

    public actual fun writeBytes(offset: Int, source: ByteArray, sourceOffset: Int, length: Int) {
        ensureActive()
        checkSlice(capacityBytes, offset, length)
        checkSlice(source.size, sourceOffset, length)
        var target = basePointer + offset
        var index = sourceOffset
        val end = sourceOffset + length
        while (index < end) {
            target.storeByte(source[index])
            target += 1
            index++
        }
    }

    public actual fun readBytes(offset: Int, destination: ByteArray, destinationOffset: Int, length: Int) {
        ensureActive()
        checkSlice(capacityBytes, offset, length)
        checkSlice(destination.size, destinationOffset, length)
        var source = basePointer + offset
        var index = destinationOffset
        val end = destinationOffset + length
        while (index < end) {
            destination[index] = source.loadByte()
            source += 1
            index++
        }
    }

    public actual fun writeUtf8(offset: Int, value: CharSequence): Int {
        ensureActive()
        checkBounds(offset in 0..capacityBytes)
        val ptr = basePointer
        return Utf8ScratchCodec.encodeInto(value, offset, capacityBytes - offset) { targetOffset, byte ->
            (ptr + targetOffset).storeByte(byte)
        }
    }

    public actual fun readUtf8(offset: Int, byteLength: Int): String {
        ensureActive()
        checkSlice(capacityBytes, offset, byteLength)
        if (byteLength == 0) return ""
        val bytes = ByteArray(byteLength)
        readBytes(offset, bytes, 0, byteLength)
        return bytes.decodeToString()
    }

    public actual fun clear(offset: Int, length: Int) {
        ensureActive()
        checkSlice(capacityBytes, offset, length)
        var ptr = basePointer + offset
        val end = offset + length
        var cursor = offset
        while (cursor <= end - 8) {
            ptr.storeLong(0L)
            ptr += 8
            cursor += 8
        }
        while (cursor < end) {
            ptr.storeByte(0)
            ptr += 1
            cursor++
        }
    }
}
