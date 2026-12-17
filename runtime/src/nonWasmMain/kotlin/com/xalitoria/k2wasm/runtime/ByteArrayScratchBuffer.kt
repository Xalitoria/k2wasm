package com.xalitoria.k2wasm.runtime

public actual inline fun <R> withScratchBuffer(
    capacityBytes: Int,
    block: (ScratchBuffer) -> R,
): R = block(ScratchBuffer(capacityBytes))

public actual fun allocateScratchBuffer(capacityBytes: Int): ScratchBuffer =
    ScratchBuffer(capacityBytes)

/**
 * Heap [ByteArray]-backed [ScratchBuffer] implementation shared by `jvm` and Kotlin/Native targets
 * (with `baseAddress == 0`) so `commonMain` codecs can be unit-tested natively without a Wasm runtime.
 */
public actual class ScratchBuffer @PublishedApi internal constructor(
    public actual val capacityBytes: Int,
) {
    private val backingBytes: ByteArray

    init {
        checkBounds(capacityBytes >= 0)
        backingBytes = ByteArray(capacityBytes)
    }

    public actual val baseAddress: Int = 0

    /** Exposes the underlying backing array for host-side assertions in unit tests. */
    public fun backingArray(): ByteArray = backingBytes

    public actual fun addressAt(offset: Int): Int {
        checkBounds(offset in 0..capacityBytes)
        return offset
    }

    public actual fun getByte(offset: Int): Byte {
        checkBounds(offset in 0 until capacityBytes)
        return backingBytes[offset]
    }

    public actual fun putByte(offset: Int, value: Byte) {
        checkBounds(offset in 0 until capacityBytes)
        backingBytes[offset] = value
    }

    public actual fun getShortLe(offset: Int): Short {
        checkSlice(capacityBytes, offset, 2)
        val low = backingBytes[offset].toInt() and 0xFF
        val high = backingBytes[offset + 1].toInt() and 0xFF
        return (low or (high shl 8)).toShort()
    }

    public actual fun putShortLe(offset: Int, value: Short) {
        checkSlice(capacityBytes, offset, 2)
        val bits = value.toInt()
        backingBytes[offset] = (bits and 0xFF).toByte()
        backingBytes[offset + 1] = ((bits ushr 8) and 0xFF).toByte()
    }

    public actual fun getIntLe(offset: Int): Int {
        checkSlice(capacityBytes, offset, 4)
        return (backingBytes[offset].toInt() and 0xFF) or
            ((backingBytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((backingBytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((backingBytes[offset + 3].toInt() and 0xFF) shl 24)
    }

    public actual fun putIntLe(offset: Int, value: Int) {
        checkSlice(capacityBytes, offset, 4)
        backingBytes[offset] = (value and 0xFF).toByte()
        backingBytes[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        backingBytes[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        backingBytes[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    public actual fun getLongLe(offset: Int): Long {
        checkSlice(capacityBytes, offset, 8)
        val low = getIntLe(offset).toLong() and 0xFFFF_FFFFL
        val high = getIntLe(offset + 4).toLong()
        return low or (high shl 32)
    }

    public actual fun putLongLe(offset: Int, value: Long) {
        checkSlice(capacityBytes, offset, 8)
        putIntLe(offset, value.toInt())
        putIntLe(offset + 4, (value ushr 32).toInt())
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
        checkSlice(capacityBytes, offset, length)
        checkSlice(source.size, sourceOffset, length)
        source.copyInto(backingBytes, destinationOffset = offset, startIndex = sourceOffset, endIndex = sourceOffset + length)
    }

    public actual fun readBytes(offset: Int, destination: ByteArray, destinationOffset: Int, length: Int) {
        checkSlice(capacityBytes, offset, length)
        checkSlice(destination.size, destinationOffset, length)
        backingBytes.copyInto(destination, destinationOffset = destinationOffset, startIndex = offset, endIndex = offset + length)
    }

    public actual fun writeUtf8(offset: Int, value: CharSequence): Int {
        checkBounds(offset in 0..capacityBytes)
        return Utf8ScratchCodec.encodeInto(value, offset, capacityBytes - offset) { targetOffset, byte ->
            backingBytes[targetOffset] = byte
        }
    }

    public actual fun readUtf8(offset: Int, byteLength: Int): String {
        checkSlice(capacityBytes, offset, byteLength)
        if (byteLength == 0) return ""
        return backingBytes.decodeToString(startIndex = offset, endIndex = offset + byteLength)
    }

    public actual fun clear(offset: Int, length: Int) {
        checkSlice(capacityBytes, offset, length)
        backingBytes.fill(0, fromIndex = offset, toIndex = offset + length)
    }

    public companion object {
        /** Creates a standalone `ByteArray`-backed [ScratchBuffer] for unit testing host/guest codecs. */
        public fun forJvmTesting(capacityBytes: Int = DEFAULT_SCRATCH_CAPACITY_BYTES): ScratchBuffer =
            ScratchBuffer(capacityBytes)
    }
}
