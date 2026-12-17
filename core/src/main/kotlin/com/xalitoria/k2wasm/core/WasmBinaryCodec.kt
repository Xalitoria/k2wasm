package com.xalitoria.k2wasm.core

import java.io.ByteArrayOutputStream

/**
 * Thrown when a WebAssembly core module or Component Model binary violates framing, header,
 * LEB128, or section-length invariants.
 *
 * Subclasses [IllegalArgumentException] so existing callers catching [IllegalArgumentException]
 * continue to work.
 */
public class MalformedWasmException(
    public val offset: Int,
    public val reason: String,
    cause: Throwable? = null,
) : IllegalArgumentException("Malformed Wasm at offset $offset: $reason", cause)

/**
 * Canonical WebAssembly proposal/feature names and alias normalization used across inspection,
 * target capability descriptors, and [WasmContract.forbiddenFeatures].
 */
public object WasmFeatureNames {
    public val CANONICAL_NAMES: Set<String> = sortedSetOf(
        "bulk-memory",
        "exception-handling",
        "extended-const",
        "function-references",
        "gc",
        "memory64",
        "multi-memory",
        "multivalue",
        "mutable-globals",
        "nontrapping-fptoint",
        "reference-types",
        "relaxed-simd",
        "sign-ext",
        "simd",
        "stack-switching",
        "tail-call",
        "threads",
    )

    private val ALIASES: Map<String, String> = mapOf(
        "atomics" to "threads",
        "bulk-memory-opt" to "bulk-memory",
        "exceptions" to "exception-handling",
        "multi-value" to "multivalue",
        "nontrapping-float-to-int" to "nontrapping-fptoint",
        "reference-type" to "reference-types",
        "shared-memory" to "threads",
        "simd128" to "simd",
        "tail-calls" to "tail-call",
        "typed-function-references" to "function-references",
    )

    /** Normalizes case/separators and maps common aliases (e.g. `simd128` -> `simd`). */
    public fun normalize(raw: String): String {
        val cleaned = raw.trim().lowercase().replace('_', '-')
        return ALIASES[cleaned] ?: cleaned
    }

    /** Normalizes [raw] and rejects unknown feature names with the canonical feature list. */
    public fun validate(raw: String): String {
        val canonical = normalize(raw)
        require(canonical in CANONICAL_NAMES) {
            "Unknown WebAssembly feature '$raw' (expected one of: ${CANONICAL_NAMES.joinToString()})."
        }
        return canonical
    }
}

internal data class ParsedLimits(
    val min: Long,
    val max: Long?,
    val isMemory64: Boolean,
    val isShared: Boolean,
    val hasCustomPageSize: Boolean,
)

/**
 * Strictly bounds-checked WebAssembly binary cursor with canonical LEB128 width validation and
 * overflow-safe length/offset helpers.
 */
internal class ByteReader(
    private val bytes: ByteArray,
    var position: Int = 0,
    val limit: Int = bytes.size,
) {
    init {
        require(position >= 0 && limit >= position && limit <= bytes.size) {
            "Invalid ByteReader bounds: position=$position, limit=$limit, size=${bytes.size}"
        }
    }

    val remaining: Int
        get() = limit - position

    fun hasRemaining(): Boolean = position < limit

    fun readU8(): Int {
        if (position >= limit) {
            throw MalformedWasmException(position, "Unexpected end of input (limit=$limit)")
        }
        return bytes[position++].toInt() and 0xFF
    }

    fun peekU8(): Int {
        if (position >= limit) {
            throw MalformedWasmException(position, "Unexpected end of input (limit=$limit)")
        }
        return bytes[position].toInt() and 0xFF
    }

    fun skip(count: Int, label: String = "bytes") {
        if (count < 0 || count > limit - position) {
            throw MalformedWasmException(position, "Truncated $label (needs $count bytes, remaining=${limit - position})")
        }
        position += count
    }

    fun readUleb32(): Int {
        val start = position
        var result = 0
        var shift = 0
        while (true) {
            val byte = readU8()
            if (shift == 28 && (byte and 0xF0) != 0) {
                throw MalformedWasmException(start, "Invalid ULEB128-32 (exceeds 32-bit range)")
            }
            result = result or ((byte and 0x7F) shl shift)
            if ((byte and 0x80) == 0) return result
            shift += 7
        }
    }

    fun readUleb32NonNegative(label: String = "integer"): Int {
        val start = position
        val value = readUleb32()
        if (value < 0) {
            throw MalformedWasmException(start, "$label exceeds signed 32-bit range")
        }
        return value
    }

    fun readUleb32Size(maxAllowed: Int, label: String = "length"): Int {
        val start = position
        val value = readUleb32()
        val unsigned = value.toLong() and 0xFFFF_FFFFL
        if (maxAllowed < 0 || unsigned > maxAllowed.toLong()) {
            throw MalformedWasmException(start, "Truncated or out-of-range $label (needs $unsigned bytes, remaining=$maxAllowed)")
        }
        return value
    }

    fun readUleb64(): Long {
        val start = position
        var result = 0L
        var shift = 0
        while (true) {
            val byte = readU8().toLong()
            if (shift == 63 && (byte and 0xFEL) != 0L) {
                throw MalformedWasmException(start, "Invalid ULEB128-64 (exceeds 64-bit range)")
            }
            result = result or ((byte and 0x7FL) shl shift)
            if ((byte and 0x80L) == 0L) return result
            shift += 7
        }
    }

    fun readSleb32(): Int {
        val start = position
        var result = 0
        var shift = 0
        while (true) {
            val byte = readU8()
            if (shift == 28) {
                val signBits = byte and 0x78
                if ((byte and 0x80) != 0 || (signBits != 0x00 && signBits != 0x78)) {
                    throw MalformedWasmException(start, "Invalid SLEB128-32 (exceeds 32-bit signed range)")
                }
            }
            result = result or ((byte and 0x7F) shl shift)
            shift += 7
            if ((byte and 0x80) == 0) {
                if (shift < 32 && (byte and 0x40) != 0) {
                    result = result or (0.inv() shl shift)
                }
                return result
            }
        }
    }

    fun readSleb33(): Long {
        val start = position
        var result = 0L
        var shift = 0
        while (true) {
            val byte = readU8()
            if (shift == 28) {
                val signBits = byte and 0x70
                if ((byte and 0x80) != 0 || (signBits != 0x00 && signBits != 0x70)) {
                    throw MalformedWasmException(start, "Invalid SLEB128-33 (exceeds 33-bit signed range)")
                }
            }
            result = result or ((byte and 0x7F).toLong() shl shift)
            shift += 7
            if ((byte and 0x80) == 0) {
                if (shift < 64 && (byte and 0x40) != 0) {
                    result = result or (0L.inv() shl shift)
                }
                return result
            }
        }
    }

    fun skipSleb33() {
        readSleb33()
    }

    fun skipHeapType() {
        skipSleb33()
    }

    fun skipSleb64() {
        val start = position
        var shift = 0
        while (true) {
            val byte = readU8()
            if (shift == 63) {
                val signBits = byte and 0x7F
                if ((byte and 0x80) != 0 || (signBits != 0x00 && signBits != 0x7F)) {
                    throw MalformedWasmException(start, "Invalid SLEB128-64 (exceeds 64-bit signed range)")
                }
            }
            if ((byte and 0x80) == 0) return
            shift += 7
        }
    }

    fun readUtf8Name(maxEnd: Int = limit): String {
        val effectiveEnd = minOf(maxEnd, limit)
        val len = readUleb32Size(effectiveEnd - position, "UTF-8 name")
        val text = String(bytes, position, len, Charsets.UTF_8)
        position += len
        return text
    }

    fun skipName(maxEnd: Int = limit) {
        val effectiveEnd = minOf(maxEnd, limit)
        val len = readUleb32Size(effectiveEnd - position, "UTF-8 name")
        position += len
    }

    fun readHeapType(): String {
        val raw = readSleb33()
        return if (raw >= 0) {
            "\$$raw"
        } else {
            when ((raw and 0x7FL).toInt()) {
                0x70 -> "func"
                0x6F -> "extern"
                0x6E -> "any"
                0x6D -> "eq"
                0x6C -> "i31"
                0x6B -> "struct"
                0x6A -> "array"
                0x69 -> "exn"
                0x71 -> "none"
                0x72 -> "noextern"
                0x73 -> "nofunc"
                0x74 -> "noexn"
                else -> "heap#${(raw and 0x7FL).toString(16)}"
            }
        }
    }

    fun readValType(
        onSimd: (() -> Unit)? = null,
        onFeature: ((String) -> Unit)? = null,
        simdAggregateTypes: Set<Int> = emptySet(),
        onHeapTypeIndex: ((Int) -> Unit)? = null,
    ): String {
        val tag = readU8()
        if (tag == 0x7B) {
            onSimd?.invoke()
            onFeature?.invoke("simd")
        }
        return formatTypeTag(tag, isTableElem = false, onFeature = onFeature, simdAggregateTypes = simdAggregateTypes, onHeapTypeIndex = onHeapTypeIndex)
    }

    fun readRefType(
        onFeature: ((String) -> Unit)? = null,
        simdAggregateTypes: Set<Int> = emptySet(),
        isTableElem: Boolean = false,
        onHeapTypeIndex: ((Int) -> Unit)? = null,
    ): String {
        val tag = readU8()
        return formatTypeTag(tag, isTableElem = isTableElem, onFeature = onFeature, simdAggregateTypes = simdAggregateTypes, onHeapTypeIndex = onHeapTypeIndex)
    }

    fun readStorageType(onSimd: (() -> Unit)? = null): String {
        val tag = readU8()
        return when (tag) {
            0x78 -> "i8"
            0x77 -> "i16"
            else -> {
                if (tag == 0x7B) onSimd?.invoke()
                formatTypeTag(tag)
            }
        }
    }

    private fun formatTypeTag(
        tag: Int,
        isTableElem: Boolean = false,
        onFeature: ((String) -> Unit)? = null,
        simdAggregateTypes: Set<Int> = emptySet(),
        onHeapTypeIndex: ((Int) -> Unit)? = null,
    ): String = when (tag) {
        0x7F -> "i32"
        0x7E -> "i64"
        0x7D -> "f32"
        0x7C -> "f64"
        0x7B -> "v128"
        0x70 -> {
            if (!isTableElem) onFeature?.invoke("reference-types")
            "funcref"
        }
        0x6F -> {
            onFeature?.invoke("reference-types")
            "externref"
        }
        0x6E -> { onFeature?.invoke("gc"); "anyref" }
        0x6D -> { onFeature?.invoke("gc"); "eqref" }
        0x6C -> { onFeature?.invoke("gc"); "i31ref" }
        0x6B -> { onFeature?.invoke("gc"); "structref" }
        0x6A -> { onFeature?.invoke("gc"); "arrayref" }
        0x69 -> { onFeature?.invoke("exception-handling"); "exnref" }
        0x71 -> { onFeature?.invoke("gc"); "nullref" }
        0x72 -> { onFeature?.invoke("gc"); "nullexternref" }
        0x73 -> { onFeature?.invoke("gc"); "nullfuncref" }
        0x74 -> { onFeature?.invoke("exception-handling"); "nullexnref" }
        0x63 -> {
            onFeature?.invoke("function-references")
            val raw = readSleb33()
            recordHeapTypeFeatures(raw, onFeature, simdAggregateTypes, onHeapTypeIndex)
            "(ref null ${formatHeapTypeRaw(raw)})"
        }
        0x64 -> {
            onFeature?.invoke("function-references")
            val raw = readSleb33()
            recordHeapTypeFeatures(raw, onFeature, simdAggregateTypes, onHeapTypeIndex)
            "(ref ${formatHeapTypeRaw(raw)})"
        }
        else -> throw MalformedWasmException(position - 1, "Unknown Wasm value type tag 0x${tag.toString(16)}")
    }

    private fun recordHeapTypeFeatures(
        raw: Long,
        onFeature: ((String) -> Unit)?,
        simdAggregateTypes: Set<Int>,
        onHeapTypeIndex: ((Int) -> Unit)?,
    ) {
        if (raw in 0..Int.MAX_VALUE) {
            val idx = raw.toInt()
            onHeapTypeIndex?.invoke(idx)
            if (idx in simdAggregateTypes) onFeature?.invoke("simd")
        } else if (onFeature != null) {
            when ((raw and 0x7FL).toInt()) {
                0x6F -> onFeature("reference-types")
                0x69, 0x74 -> onFeature("exception-handling")
                0x6E, 0x6D, 0x6C, 0x6B, 0x6A, 0x71, 0x72, 0x73 -> onFeature("gc")
            }
        }
    }

    private fun formatHeapTypeRaw(raw: Long): String = if (raw >= 0) {
        "\$$raw"
    } else {
        when ((raw and 0x7FL).toInt()) {
            0x70 -> "func"
            0x6F -> "extern"
            0x6E -> "any"
            0x6D -> "eq"
            0x6C -> "i31"
            0x6B -> "struct"
            0x6A -> "array"
            0x69 -> "exn"
            0x71 -> "none"
            0x72 -> "noextern"
            0x73 -> "nofunc"
            0x74 -> "noexn"
            else -> "heap#${(raw and 0x7FL).toString(16)}"
        }
    }

    fun readLimits(): ParsedLimits {
        val flags = readU8()
        val hasMax = (flags and 0x01) != 0
        val isShared = (flags and 0x02) != 0
        val isMemory64 = (flags and 0x04) != 0
        val hasCustomPageSize = (flags and 0x08) != 0
        val min = if (isMemory64) readUleb64() else (readUleb32().toLong() and 0xFFFF_FFFFL)
        val max = if (hasMax) {
            if (isMemory64) readUleb64() else (readUleb32().toLong() and 0xFFFF_FFFFL)
        } else {
            null
        }
        if (hasCustomPageSize) readUleb32()
        return ParsedLimits(
            min = min,
            max = max,
            isMemory64 = isMemory64,
            isShared = isShared,
            hasCustomPageSize = hasCustomPageSize,
        )
    }

    fun skipMemArg(onMultiMemory: (() -> Unit)? = null) {
        val align = readUleb32()
        if ((align and 0x40) != 0) {
            readUleb32() // multi-memory index
            onMultiMemory?.invoke()
        }
        readUleb64() // supports both memory32 and memory64 offsets
    }
}

internal data class WasmSectionSlice(
    val id: Int,
    val sectionStart: Int,
    val payloadStart: Int,
    val payloadEnd: Int,
    val customName: String? = null,
    val customPayloadStart: Int = payloadStart,
) {
    val payloadSize: Int get() = payloadEnd - payloadStart
    val totalSize: Int get() = payloadEnd - sectionStart
}

internal data class TypeSectionInfo(
    val totalDefinedTypes: Int,
    val firstVoidVoidType: Int?,
    val hasGc: Boolean,
    val hasContinuation: Boolean,
    val hasSimd: Boolean,
    val functionSignatures: Map<Int, String>,
    val incomplete: Boolean,
    /**
     * Type indices of `struct`/`array` definitions containing a `v128` field/element.
     *
     * Kept separate from [hasSimd] because Kotlin/Wasm emits uninstantiated nominal-brand structs
     * (`$mixin_type_N`) inside `rec` groups containing immutable `v128` fields as structural-typing
     * salt; Chasm and Binaryen ignore unreferenced `v128` aggregate fields until `--remove-unused-types`
     * strips them. Any code/global instruction referencing one of these indices promotes to `simd`.
     */
    val simdAggregateTypes: Set<Int> = emptySet(),
    val detectedFeatures: Set<String> = emptySet(),
)

internal data class ImportSectionInfo(
    val imports: List<WasmImportInfo>,
    val functionCount: Int,
    val tagCount: Int,
    val importedMemories: List<WasmMemoryInfo>,
    val importedFuncSignatures: List<String>,
    val importedTableSignatures: List<String>,
    val importedGlobalSignatures: List<String>,
    val importedGlobalMutable: List<Boolean> = emptyList(),
    val importedTagSignatures: List<String>,
    val hasSimd: Boolean,
    val detectedFeatures: Set<String> = emptySet(),
)

internal data class CodeSectionInfo(
    val bodyRanges: List<IntRange>,
    val detectedFeatures: Set<String>,
    val hasUnknownOpcodes: Boolean,
)

/**
 * Single shared, validated WebAssembly 3.0 section & structure scanner used by both
 * [WasmBinaryInspector] and [WasmStripper].
 */
internal object WasmSectionScanner {
    private val WASM_MAGIC: ByteArray = byteArrayOf(0x00, 0x61, 0x73, 0x6D)
    const val CORE_MODULE_VERSION: Int = 1
    const val COMPONENT_VERSION: Int = 0x0D
    const val COMPONENT_LAYER: Int = 1
    /** Per-function local variable limit matching major WebAssembly engine implementation bounds. */
    const val MAX_LOCALS_PER_FUNCTION: Int = 50_000

    fun detectFormat(wasmBytes: ByteArray): WasmBinaryFormat {
        if (wasmBytes.size < 8) {
            throw MalformedWasmException(wasmBytes.size, "Wasm binary too short (${wasmBytes.size} bytes)")
        }
        for (i in 0 until 4) {
            if (wasmBytes[i] != WASM_MAGIC[i]) {
                throw MalformedWasmException(i, "Invalid Wasm magic header (expected \\0asm)")
            }
        }
        val versionWord = (wasmBytes[4].toInt() and 0xFF) or
            ((wasmBytes[5].toInt() and 0xFF) shl 8) or
            ((wasmBytes[6].toInt() and 0xFF) shl 16) or
            ((wasmBytes[7].toInt() and 0xFF) shl 24)
        val version = versionWord and 0xFFFF
        val layer = (versionWord ushr 16) and 0xFFFF
        return when {
            layer == 0 && version == CORE_MODULE_VERSION -> WasmBinaryFormat.CORE_MODULE
            layer == COMPONENT_LAYER && version == COMPONENT_VERSION -> WasmBinaryFormat.COMPONENT
            else -> throw MalformedWasmException(4, "Unsupported Wasm binary version $versionWord (expected 1)")
        }
    }

    fun requireFormat(wasmBytes: ByteArray, expected: WasmBinaryFormat) {
        val actual = detectFormat(wasmBytes)
        if (actual == expected) return
        when (expected) {
            WasmBinaryFormat.CORE_MODULE -> throw MalformedWasmException(
                4,
                "Binary is a WebAssembly Component (version 0x0001000d, layer 1), not a core Wasm module (version 1). " +
                    "Use inspectComponent() for components, or inspect/verify/strip the core module before componentization.",
            )
            WasmBinaryFormat.COMPONENT -> throw MalformedWasmException(
                4,
                "Expected a WebAssembly Component (version 0x0001000d, layer 1), but got a core Wasm module (version 1).",
            )
        }
    }

    inline fun forEachSection(
        wasmBytes: ByteArray,
        expectedFormat: WasmBinaryFormat,
        readCustomName: Boolean = true,
        visitor: (WasmSectionSlice) -> Unit,
    ) {
        requireFormat(wasmBytes, expectedFormat)
        val reader = ByteReader(wasmBytes, 8, wasmBytes.size)
        while (reader.hasRemaining()) {
            val sectionStart = reader.position
            val sectionId = reader.readU8()
            val sizeOffset = reader.position
            val payloadSize = try {
                reader.readUleb32NonNegative("section payload size")
            } catch (e: MalformedWasmException) {
                throw MalformedWasmException(sizeOffset, "Truncated Wasm section id=$sectionId: ${e.reason}", e)
            }
            val payloadStart = reader.position
            if (payloadSize > wasmBytes.size - payloadStart) {
                throw MalformedWasmException(
                    sizeOffset,
                    "Truncated Wasm section id=$sectionId (needs $payloadSize bytes at $payloadStart, file size ${wasmBytes.size})",
                )
            }
            val payloadEnd = payloadStart + payloadSize
            val customName: String?
            val customPayloadStart: Int
            if (sectionId == 0 && readCustomName) {
                if (payloadSize == 0) {
                    throw MalformedWasmException(sizeOffset, "Empty custom section (missing name length)")
                }
                val customReader = ByteReader(wasmBytes, payloadStart, payloadEnd)
                customName = customReader.readUtf8Name(payloadEnd)
                customPayloadStart = customReader.position
            } else {
                customName = null
                customPayloadStart = payloadStart
            }
            visitor(
                WasmSectionSlice(
                    id = sectionId,
                    sectionStart = sectionStart,
                    payloadStart = payloadStart,
                    payloadEnd = payloadEnd,
                    customName = customName,
                    customPayloadStart = customPayloadStart,
                ),
            )
            reader.position = payloadEnd
        }
    }

    /**
     * Validates core-module header, section framing, declared vector counts, per-function local
     * totals (capped at [MAX_LOCALS_PER_FUNCTION]), nested expression vectors (`br_table`,
     * `try_table`, `select t*`), element/data segment lengths, import/export names, and standard
     * custom `name` section map counts against remaining payload bytes before calling Chasm's
     * decoder. Rejects oversized counts with [MalformedWasmException] rather than letting Chasm
     * attempt huge `ArrayList` / `List` allocations on tiny malformed payloads.
     */
    fun validateCoreModuleFraming(wasmBytes: ByteArray) {
        forEachSection(wasmBytes, WasmBinaryFormat.CORE_MODULE) { section ->
            if (section.id == 0) {
                if (section.customName == "name") {
                    validateNameSectionFraming(wasmBytes, section.customPayloadStart, section.payloadEnd)
                }
                return@forEachSection
            }
            val minBytesPerEntry = when (section.id) {
                1 -> 1 // type
                2 -> 4 // import (mod len + name len + kind + desc)
                3 -> 1 // function
                4 -> 3 // table
                5 -> 2 // memory
                6 -> 3 // global
                7 -> 3 // export (name len + kind + idx)
                9 -> 1 // element
                10 -> 2 // code body
                11 -> 2 // data segment
                13 -> 2 // tag
                else -> 0
            }
            if (minBytesPerEntry > 0) {
                val reader = ByteReader(wasmBytes, section.payloadStart, section.payloadEnd)
                val countOffset = reader.position
                val count = reader.readUleb32NonNegative("section#${section.id} count")
                if (count > reader.remaining / minBytesPerEntry) {
                    throw MalformedWasmException(
                        countOffset,
                        "Section#${section.id} declares $count entries, exceeding remaining ${reader.remaining} payload bytes",
                    )
                }
                when (section.id) {
                    1 -> scanTypeSection(wasmBytes, section.payloadStart, section.payloadEnd, strictUnknown = false)
                    2 -> scanImportSection(wasmBytes, section.payloadStart, section.payloadEnd, strict = true)
                    4 -> scanTableSection(wasmBytes, section.payloadStart, section.payloadEnd, features = null)
                    6 -> scanGlobalSection(wasmBytes, section.payloadStart, section.payloadEnd, features = null)
                    7 -> {
                        var i = 0
                        while (i < count) {
                            reader.skipName(section.payloadEnd)
                            reader.readU8() // kind
                            reader.readUleb32NonNegative("export index")
                            i++
                        }
                    }
                    9 -> scanElementSection(wasmBytes, section.payloadStart, section.payloadEnd, features = null, strict = false)
                    10 -> {
                        var i = 0
                        while (i < count) {
                            val bodySize = reader.readUleb32Size(reader.remaining, "code body")
                            val bodyStart = reader.position
                            val bodyEnd = bodyStart + bodySize
                            val bodyReader = ByteReader(wasmBytes, bodyStart, bodyEnd)
                            val localDeclOffset = bodyReader.position
                            val localDeclCount = bodyReader.readUleb32NonNegative("local declaration count")
                            if (localDeclCount > bodyReader.remaining / 2) {
                                throw MalformedWasmException(
                                    localDeclOffset,
                                    "Code body declares $localDeclCount local groups, exceeding remaining ${bodyReader.remaining} bytes",
                                )
                            }
                            var totalLocals = 0L
                            var l = 0
                            while (l < localDeclCount) {
                                val groupOffset = bodyReader.position
                                val groupCount = bodyReader.readUleb32NonNegative("local group count")
                                totalLocals += groupCount.toLong()
                                if (totalLocals > MAX_LOCALS_PER_FUNCTION.toLong()) {
                                    throw MalformedWasmException(
                                        groupOffset,
                                        "Code body declares $totalLocals locals, exceeding limit of $MAX_LOCALS_PER_FUNCTION",
                                    )
                                }
                                bodyReader.readValType()
                                l++
                            }
                            // Walk expression to validate nested br_table / try_table / select t* counts.
                            skipExpression(bodyReader, features = null)
                            reader.position = bodyEnd
                            i++
                        }
                    }
                    11 -> scanDataSection(wasmBytes, section.payloadStart, section.payloadEnd, features = null)
                }
            }
        }
    }

    private fun validateNameSectionFraming(bytes: ByteArray, start: Int, end: Int) {
        val reader = ByteReader(bytes, start, end)
        fun validateNameMap(subReader: ByteReader, subEnd: Int) {
            val countOffset = subReader.position
            val count = subReader.readUleb32NonNegative("name map count")
            if (count > subReader.remaining / 2) {
                throw MalformedWasmException(
                    countOffset,
                    "Name map declares $count entries, exceeding remaining ${subReader.remaining} bytes",
                )
            }
            var i = 0
            while (i < count) {
                subReader.readUleb32NonNegative("name map index")
                subReader.skipName(subEnd)
                i++
            }
        }
        fun validateIndirectNameMap(subReader: ByteReader, subEnd: Int) {
            val countOffset = subReader.position
            val count = subReader.readUleb32NonNegative("indirect name map count")
            if (count > subReader.remaining / 2) {
                throw MalformedWasmException(
                    countOffset,
                    "Indirect name map declares $count entries, exceeding remaining ${subReader.remaining} bytes",
                )
            }
            var i = 0
            while (i < count) {
                subReader.readUleb32NonNegative("indirect name map index")
                validateNameMap(subReader, subEnd)
                i++
            }
        }
        while (reader.hasRemaining()) {
            val subId = reader.readU8()
            val subSize = reader.readUleb32Size(reader.remaining, "name subsection")
            val subStart = reader.position
            val subEnd = subStart + subSize
            val subReader = ByteReader(bytes, subStart, subEnd)
            when (subId) {
                0 -> subReader.skipName(subEnd)
                1, 4, 5, 6, 7, 8, 9, 11 -> validateNameMap(subReader, subEnd)
                2, 3, 10 -> validateIndirectNameMap(subReader, subEnd)
            }
            reader.position = subEnd
        }
    }

    fun scanTypeSection(
        bytes: ByteArray,
        start: Int,
        end: Int,
        strictUnknown: Boolean,
    ): TypeSectionInfo {
        val reader = ByteReader(bytes, start, end)
        var typeIndex = 0
        var voidVoid: Int? = null
        var hasGc = false
        var hasCont = false
        var hasSimd = false
        var incomplete = false
        val funcSigs = LinkedHashMap<Int, String>()
        val simdAggregateTypes = LinkedHashSet<Int>()
        val referencedFuncHeapTypes = LinkedHashSet<Int>()
        val detectedFeatures = LinkedHashSet<String>()

        fun requireCountFits(count: Int, minBytes: Int, label: String) {
            if (count > reader.remaining / minBytes) {
                throw MalformedWasmException(
                    reader.position,
                    "$label declares $count entries, exceeding remaining ${reader.remaining} bytes",
                )
            }
        }

        fun scanSubType(inRecGroup: Boolean) {
            val formOffset = reader.position
            val form = reader.readU8()
            val compForm = if (form == 0x50 || form == 0x4F) {
                hasGc = true
                val superCount = reader.readUleb32NonNegative("supertype count")
                requireCountFits(superCount, 1, "supertype count")
                var s = 0
                while (s < superCount) {
                    reader.readUleb32()
                    s++
                }
                reader.readU8()
            } else {
                form
            }
            when (compForm) {
                0x60 -> {
                    val pCount = reader.readUleb32NonNegative("param count")
                    requireCountFits(pCount, 1, "param count")
                    val params = ArrayList<String>(minOf(pCount, reader.remaining))
                    var p = 0
                    while (p < pCount) {
                        params.add(
                            reader.readValType(
                                onSimd = { hasSimd = true },
                                onFeature = { detectedFeatures.add(it) },
                                onHeapTypeIndex = { referencedFuncHeapTypes.add(it) },
                            ),
                        )
                        p++
                    }
                    val rCount = reader.readUleb32NonNegative("result count")
                    requireCountFits(rCount, 1, "result count")
                    val results = ArrayList<String>(minOf(rCount, reader.remaining))
                    var r = 0
                    while (r < rCount) {
                        results.add(
                            reader.readValType(
                                onSimd = { hasSimd = true },
                                onFeature = { detectedFeatures.add(it) },
                                onHeapTypeIndex = { referencedFuncHeapTypes.add(it) },
                            ),
                        )
                        r++
                    }
                    if (rCount > 1) detectedFeatures.add("multivalue")
                    funcSigs[typeIndex] = formatFuncSignature(params, results)
                    if (!inRecGroup && form == 0x60 && pCount == 0 && rCount == 0 && voidVoid == null) {
                        voidVoid = typeIndex
                    }
                }
                0x5F -> {
                    hasGc = true
                    val fieldCount = reader.readUleb32NonNegative("struct field count")
                    requireCountFits(fieldCount, 2, "struct field count")
                    var fieldHasSimd = false
                    var f = 0
                    while (f < fieldCount) {
                        reader.readStorageType { fieldHasSimd = true }
                        reader.readU8() // mutability
                        f++
                    }
                    if (fieldHasSimd) simdAggregateTypes.add(typeIndex)
                }
                0x5E -> {
                    hasGc = true
                    var elemHasSimd = false
                    reader.readStorageType { elemHasSimd = true }
                    reader.readU8() // mutability
                    if (elemHasSimd) simdAggregateTypes.add(typeIndex)
                }
                0x5D -> {
                    hasCont = true
                    reader.skipHeapType()
                }
                else -> {
                    if (strictUnknown) {
                        throw MalformedWasmException(formOffset, "Unsupported composite type form 0x${compForm.toString(16)}")
                    }
                    incomplete = true
                    reader.position = end
                    return
                }
            }
            typeIndex++
        }

        val count = reader.readUleb32NonNegative("type count")
        requireCountFits(count, 1, "type count")
        var i = 0
        while (i < count && !incomplete) {
            if (!reader.hasRemaining()) {
                if (strictUnknown) throw MalformedWasmException(reader.position, "Truncated type section (entry $i of $count)")
                incomplete = true
                break
            }
            val peek = reader.peekU8()
            if (peek == 0x4E) {
                hasGc = true
                reader.readU8()
                val recCount = reader.readUleb32NonNegative("rec group count")
                requireCountFits(recCount, 1, "rec group count")
                var r = 0
                while (r < recCount && !incomplete) {
                    if (!reader.hasRemaining()) {
                        if (strictUnknown) throw MalformedWasmException(reader.position, "Truncated rec group (entry $r of $recCount)")
                        incomplete = true
                        break
                    }
                    scanSubType(inRecGroup = true)
                    r++
                }
            } else {
                scanSubType(inRecGroup = false)
            }
            i++
        }
        if (referencedFuncHeapTypes.any { it in simdAggregateTypes }) {
            hasSimd = true
        }
        if (hasSimd) detectedFeatures.add("simd")
        return TypeSectionInfo(
            totalDefinedTypes = typeIndex,
            firstVoidVoidType = voidVoid,
            hasGc = hasGc,
            hasContinuation = hasCont,
            hasSimd = hasSimd,
            functionSignatures = funcSigs,
            incomplete = incomplete,
            simdAggregateTypes = simdAggregateTypes,
            detectedFeatures = detectedFeatures,
        )
    }

    fun scanImportSection(
        bytes: ByteArray,
        start: Int,
        end: Int,
        funcTypeSignatures: Map<Int, String> = emptyMap(),
        strict: Boolean = true,
        simdAggregateTypes: Set<Int> = emptySet(),
    ): ImportSectionInfo {
        val reader = ByteReader(bytes, start, end)
        val count = reader.readUleb32NonNegative("import count")
        val imports = ArrayList<WasmImportInfo>(minOf(count, reader.remaining / 4 + 1))
        val importedMemories = mutableListOf<WasmMemoryInfo>()
        val importedFuncSigs = mutableListOf<String>()
        val importedTableSigs = mutableListOf<String>()
        val importedGlobalSigs = mutableListOf<String>()
        val importedGlobalMutable = mutableListOf<Boolean>()
        val importedTagSigs = mutableListOf<String>()
        val detectedFeatures = LinkedHashSet<String>()
        var hasSimd = false
        var i = 0
        while (i < count) {
            if (!reader.hasRemaining()) {
                if (strict) throw MalformedWasmException(reader.position, "Truncated import section (entry $i of $count)")
                break
            }
            val modName = reader.readUtf8Name(end)
            val entityName = reader.readUtf8Name(end)
            val kindOffset = reader.position
            when (val kindByte = reader.readU8()) {
                0x00 -> {
                    val typeIdx = reader.readUleb32NonNegative("import function type index")
                    val sig = funcTypeSignatures[typeIdx] ?: "type#$typeIdx"
                    importedFuncSigs.add(sig)
                    imports.add(WasmImportInfo(modName, entityName, WasmEntityKind.FUNCTION, sig))
                }
                0x01 -> {
                    val refType = reader.readRefType(
                        onFeature = { detectedFeatures.add(it) },
                        simdAggregateTypes = simdAggregateTypes,
                        isTableElem = true,
                    )
                    val limits = reader.readLimits()
                    val sig = formatTableSignature(limits, refType)
                    importedTableSigs.add(sig)
                    imports.add(WasmImportInfo(modName, entityName, WasmEntityKind.TABLE, sig))
                }
                0x02 -> {
                    val limits = reader.readLimits()
                    val sig = formatMemorySignature(limits)
                    importedMemories.add(
                        WasmMemoryInfo(
                            index = importedMemories.size,
                            minPages = limits.min,
                            maxPages = limits.max,
                            isMemory64 = limits.isMemory64,
                            isShared = limits.isShared,
                            imported = true,
                        ),
                    )
                    imports.add(WasmImportInfo(modName, entityName, WasmEntityKind.MEMORY, sig))
                }
                0x03 -> {
                    val valType = reader.readValType(
                        onSimd = { hasSimd = true },
                        onFeature = { detectedFeatures.add(it) },
                        simdAggregateTypes = simdAggregateTypes,
                    )
                    val mut = reader.readU8()
                    val isMut = mut == 1
                    if (isMut) detectedFeatures.add("mutable-globals")
                    importedGlobalMutable.add(isMut)
                    val sig = if (isMut) "global(mut $valType)" else "global($valType)"
                    importedGlobalSigs.add(sig)
                    imports.add(WasmImportInfo(modName, entityName, WasmEntityKind.GLOBAL, sig))
                }
                0x04 -> {
                    reader.readU8() // attribute
                    val typeIdx = reader.readUleb32NonNegative("import tag type index")
                    val sig = "tag(${funcTypeSignatures[typeIdx] ?: "type#$typeIdx"})"
                    importedTagSigs.add(sig)
                    imports.add(WasmImportInfo(modName, entityName, WasmEntityKind.TAG, sig))
                }
                else -> {
                    if (strict) throw MalformedWasmException(kindOffset, "Unknown import kind 0x${kindByte.toString(16)}")
                    break
                }
            }
            i++
        }
        return ImportSectionInfo(
            imports = imports,
            functionCount = importedFuncSigs.size,
            tagCount = importedTagSigs.size,
            importedMemories = importedMemories,
            importedFuncSignatures = importedFuncSigs,
            importedTableSignatures = importedTableSigs,
            importedGlobalSignatures = importedGlobalSigs,
            importedGlobalMutable = importedGlobalMutable,
            importedTagSignatures = importedTagSigs,
            hasSimd = hasSimd || "simd" in detectedFeatures,
            detectedFeatures = detectedFeatures,
        )
    }

    fun scanFunctionSection(bytes: ByteArray, start: Int, end: Int): List<Int> {
        val reader = ByteReader(bytes, start, end)
        val count = reader.readUleb32NonNegative("function count")
        val typeIndices = ArrayList<Int>(minOf(count, reader.remaining))
        var i = 0
        while (i < count) {
            typeIndices.add(reader.readUleb32NonNegative("function type index"))
            i++
        }
        return typeIndices
    }

    fun scanTableSection(
        bytes: ByteArray,
        start: Int,
        end: Int,
        features: MutableSet<String>? = null,
        simdAggregateTypes: Set<Int> = emptySet(),
        onUnknownOpcode: (() -> Unit)? = null,
    ): List<String> {
        val reader = ByteReader(bytes, start, end)
        val count = reader.readUleb32NonNegative("table count")
        val sigs = ArrayList<String>(minOf(count, reader.remaining))
        var i = 0
        while (i < count && reader.hasRemaining()) {
            val peek = reader.peekU8()
            val hasInitExpr = peek == 0x40
            if (hasInitExpr) {
                reader.readU8()
                reader.readU8() // 0x00 reserved
            }
            val refType = reader.readRefType(
                onFeature = features?.let { f -> { f.add(it) } },
                simdAggregateTypes = simdAggregateTypes,
                isTableElem = true,
            )
            val limits = reader.readLimits()
            sigs.add(formatTableSignature(limits, refType))
            if (hasInitExpr) {
                if (!skipExpression(reader, features, simdAggregateTypes, isConstExpr = true)) {
                    onUnknownOpcode?.invoke()
                    return sigs
                }
            }
            i++
        }
        return sigs
    }

    fun scanMemorySection(bytes: ByteArray, start: Int, end: Int, startIndex: Int): List<WasmMemoryInfo> {
        val reader = ByteReader(bytes, start, end)
        val count = reader.readUleb32NonNegative("memory count")
        val result = ArrayList<WasmMemoryInfo>(minOf(count, reader.remaining))
        var i = 0
        while (i < count) {
            val limits = reader.readLimits()
            result.add(
                WasmMemoryInfo(
                    index = startIndex + i,
                    minPages = limits.min,
                    maxPages = limits.max,
                    isMemory64 = limits.isMemory64,
                    isShared = limits.isShared,
                    imported = false,
                ),
            )
            i++
        }
        return result
    }

    fun scanGlobalSection(
        bytes: ByteArray,
        start: Int,
        end: Int,
        features: MutableSet<String>?,
        simdAggregateTypes: Set<Int> = emptySet(),
        outMutable: MutableList<Boolean>? = null,
        onUnknownOpcode: (() -> Unit)? = null,
    ): List<String> {
        val reader = ByteReader(bytes, start, end)
        val count = reader.readUleb32NonNegative("global count")
        val sigs = ArrayList<String>(minOf(count, reader.remaining))
        var i = 0
        while (i < count && reader.hasRemaining()) {
            val valType = reader.readValType(
                onFeature = features?.let { f -> { f.add(it) } },
                simdAggregateTypes = simdAggregateTypes,
            )
            val mut = reader.readU8()
            val isMut = mut == 1
            outMutable?.add(isMut)
            sigs.add(if (isMut) "global(mut $valType)" else "global($valType)")
            if (!skipExpression(reader, features, simdAggregateTypes, isConstExpr = true)) {
                onUnknownOpcode?.invoke()
                return sigs
            }
            i++
        }
        return sigs
    }

    fun scanElementSection(
        bytes: ByteArray,
        start: Int,
        end: Int,
        features: MutableSet<String>? = null,
        strict: Boolean = false,
        simdAggregateTypes: Set<Int> = emptySet(),
        onUnknownOpcode: (() -> Unit)? = null,
    ) {
        val reader = ByteReader(bytes, start, end)
        val count = reader.readUleb32NonNegative("element segment count")
        var i = 0
        while (i < count && reader.hasRemaining()) {
            val flagsOffset = reader.position
            val flags = reader.readUleb32()
            fun readOffsetExpr(): Boolean {
                val ok = skipExpression(reader, features, simdAggregateTypes, isConstExpr = true)
                if (!ok) onUnknownOpcode?.invoke()
                return ok
            }
            fun readFuncIdxVec() {
                val nOffset = reader.position
                val n = reader.readUleb32NonNegative("element funcidx count")
                if (n > reader.remaining) {
                    throw MalformedWasmException(nOffset, "Element segment declares $n indices, exceeding remaining ${reader.remaining} bytes")
                }
                var k = 0
                while (k < n) {
                    reader.readUleb32()
                    k++
                }
            }
            fun readExprVec(): Boolean {
                val nOffset = reader.position
                val n = reader.readUleb32NonNegative("element expr count")
                if (n > reader.remaining) {
                    throw MalformedWasmException(nOffset, "Element segment declares $n expressions, exceeding remaining ${reader.remaining} bytes")
                }
                var k = 0
                while (k < n) {
                    if (!skipExpression(reader, features, simdAggregateTypes, isConstExpr = true)) {
                        onUnknownOpcode?.invoke()
                        return false
                    }
                    k++
                }
                return true
            }
            when (flags) {
                0 -> {
                    if (!readOffsetExpr()) return
                    readFuncIdxVec()
                }
                1 -> {
                    features?.add("bulk-memory")
                    reader.readU8() // elemkind
                    readFuncIdxVec()
                }
                2 -> {
                    features?.add("bulk-memory")
                    val tableIdx = reader.readUleb32()
                    if (tableIdx != 0) features?.add("reference-types")
                    if (!readOffsetExpr()) return
                    reader.readU8() // elemkind
                    readFuncIdxVec()
                }
                3 -> {
                    features?.add("bulk-memory")
                    features?.add("reference-types")
                    reader.readU8() // elemkind
                    readFuncIdxVec()
                }
                4 -> {
                    features?.add("bulk-memory")
                    features?.add("reference-types")
                    if (!readOffsetExpr()) return
                    if (!readExprVec()) return
                }
                5, 7 -> {
                    features?.add("bulk-memory")
                    features?.add("reference-types")
                    reader.readRefType(onFeature = features?.let { f -> { f.add(it) } }, simdAggregateTypes = simdAggregateTypes, isTableElem = true)
                    if (!readExprVec()) return
                }
                6 -> {
                    features?.add("bulk-memory")
                    features?.add("reference-types")
                    reader.readUleb32() // tableidx
                    if (!readOffsetExpr()) return
                    reader.readRefType(onFeature = features?.let { f -> { f.add(it) } }, simdAggregateTypes = simdAggregateTypes, isTableElem = true)
                    if (!readExprVec()) return
                }
                else -> {
                    if (strict) throw MalformedWasmException(flagsOffset, "Unknown element segment flags $flags")
                    onUnknownOpcode?.invoke()
                    return
                }
            }
            i++
        }
    }

    fun scanDataSection(
        bytes: ByteArray,
        start: Int,
        end: Int,
        features: MutableSet<String>? = null,
        simdAggregateTypes: Set<Int> = emptySet(),
        onUnknownOpcode: (() -> Unit)? = null,
    ): Int {
        val reader = ByteReader(bytes, start, end)
        val count = reader.readUleb32NonNegative("data segment count")
        var i = 0
        while (i < count) {
            val flagsOffset = reader.position
            when (val flags = reader.readUleb32()) {
                0 -> {
                    if (!skipExpression(reader, features, simdAggregateTypes, isConstExpr = true)) {
                        onUnknownOpcode?.invoke()
                        return count
                    }
                    val len = reader.readUleb32Size(reader.remaining, "data segment bytes")
                    reader.skip(len, "data segment bytes")
                }
                1 -> {
                    features?.add("bulk-memory")
                    val len = reader.readUleb32Size(reader.remaining, "data segment bytes")
                    reader.skip(len, "data segment bytes")
                }
                2 -> {
                    features?.add("bulk-memory")
                    val memIdx = reader.readUleb32()
                    if (memIdx != 0) features?.add("multi-memory")
                    if (!skipExpression(reader, features, simdAggregateTypes, isConstExpr = true)) {
                        onUnknownOpcode?.invoke()
                        return count
                    }
                    val len = reader.readUleb32Size(reader.remaining, "data segment bytes")
                    reader.skip(len, "data segment bytes")
                }
                else -> throw MalformedWasmException(flagsOffset, "Unknown data segment flags $flags")
            }
            i++
        }
        return count
    }

    fun scanTagSection(bytes: ByteArray, start: Int, end: Int, funcTypeSignatures: Map<Int, String>): List<String> {
        val reader = ByteReader(bytes, start, end)
        val count = reader.readUleb32NonNegative("tag count")
        val sigs = ArrayList<String>(minOf(count, reader.remaining))
        var i = 0
        while (i < count) {
            reader.readU8() // attribute
            val typeIdx = reader.readUleb32NonNegative("tag type index")
            sigs.add("tag(${funcTypeSignatures[typeIdx] ?: "type#$typeIdx"})")
            i++
        }
        return sigs
    }

    fun scanCodeSection(
        bytes: ByteArray,
        start: Int,
        end: Int,
        scanFeatures: Boolean,
        simdAggregateTypes: Set<Int> = emptySet(),
    ): CodeSectionInfo {
        val reader = ByteReader(bytes, start, end)
        val count = reader.readUleb32NonNegative("code body count")
        val ranges = ArrayList<IntRange>(minOf(count, reader.remaining))
        val features = LinkedHashSet<String>()
        var hasUnknown = false
        var i = 0
        while (i < count) {
            val bodySize = reader.readUleb32Size(reader.remaining, "code body")
            val bodyStart = reader.position
            val bodyEnd = bodyStart + bodySize
            ranges.add(bodyStart until bodyEnd)
            if (scanFeatures) {
                val bodyReader = ByteReader(bytes, bodyStart, bodyEnd)
                try {
                    val localDeclCount = bodyReader.readUleb32NonNegative("local declaration count")
                    var l = 0
                    while (l < localDeclCount) {
                        bodyReader.readUleb32NonNegative("local count")
                        bodyReader.readValType(
                            onFeature = { features.add(it) },
                            simdAggregateTypes = simdAggregateTypes,
                        )
                        l++
                    }
                    if (!skipExpression(bodyReader, features, simdAggregateTypes)) {
                        hasUnknown = true
                    }
                } catch (_: MalformedWasmException) {
                    hasUnknown = true
                }
            }
            reader.position = bodyEnd
            i++
        }
        return CodeSectionInfo(ranges, features, hasUnknown)
    }

    /**
     * Walks a Wasm 3.0 expression until its matching `end` (or [ByteReader.limit]), recording
     * proposal features when [features] is non-null. Returns `false` if an unrecognized opcode
     * forced scanning of this expression to stop early.
     */
    fun skipExpression(
        reader: ByteReader,
        features: MutableSet<String>?,
        simdAggregateTypes: Set<Int> = emptySet(),
        isConstExpr: Boolean = false,
    ): Boolean {
        val onFeature: ((String) -> Unit)? = features?.let { f -> { f.add(it) } }
        val onMultiMemory: (() -> Unit)? = features?.let { f -> { f.add("multi-memory") } }
        var depth = 1
        while (reader.hasRemaining() && depth > 0) {
            val op = reader.readU8()
            when (op) {
                0x00, 0x01, 0x05, 0x0F, 0x1A, 0x1B -> Unit
                0xD1 -> features?.add("reference-types") // ref.is_null
                0xD4 -> features?.add("function-references") // ref.as_non_null
                0x0B -> depth--
                0x02, 0x03, 0x04 -> {
                    skipBlockType(reader, features, simdAggregateTypes)
                    depth++
                }
                0x06 -> { // legacy EH try
                    features?.add("exception-handling")
                    skipBlockType(reader, features, simdAggregateTypes)
                    depth++
                }
                0x07, 0x08, 0x09 -> { // catch, throw, rethrow
                    features?.add("exception-handling")
                    reader.readUleb32()
                }
                0x0A, 0x19 -> { // throw_ref, catch_all
                    features?.add("exception-handling")
                }
                0x18 -> { // delegate (ends try)
                    features?.add("exception-handling")
                    reader.readUleb32()
                    depth--
                }
                0x1F -> { // try_table
                    features?.add("exception-handling")
                    skipBlockType(reader, features, simdAggregateTypes)
                    val catchOffset = reader.position
                    val catchCount = reader.readUleb32NonNegative("try_table catch count")
                    if (catchCount > reader.remaining / 2) {
                        throw MalformedWasmException(
                            catchOffset,
                            "try_table declares $catchCount catch clauses, exceeding remaining ${reader.remaining} bytes",
                        )
                    }
                    var c = 0
                    while (c < catchCount) {
                        when (reader.readU8()) {
                            0x00, 0x01 -> {
                                reader.readUleb32()
                                reader.readUleb32()
                            }
                            0x02, 0x03 -> reader.readUleb32()
                            else -> return false
                        }
                        c++
                    }
                    depth++
                }
                0x0C, 0x0D, 0x10, 0x20, 0x21, 0x22, 0x23, 0x24 -> {
                    reader.readUleb32()
                }
                0x25, 0x26, 0xD2 -> { // table.get, table.set, ref.func
                    features?.add("reference-types")
                    reader.readUleb32()
                }
                0x3F, 0x40 -> { // memory.size, memory.grow
                    val memIdx = reader.readUleb32()
                    if (memIdx != 0) features?.add("multi-memory")
                }
                0xD5, 0xD6 -> { // br_on_null, br_on_non_null
                    features?.add("function-references")
                    reader.readUleb32()
                }
                0x11 -> { // call_indirect
                    reader.readUleb32()
                    val tableIdx = reader.readUleb32()
                    if (tableIdx != 0) features?.add("reference-types")
                }
                0x12 -> { // return_call
                    features?.add("tail-call")
                    reader.readUleb32()
                }
                0x13 -> { // return_call_indirect
                    features?.add("tail-call")
                    reader.readUleb32()
                    val tableIdx = reader.readUleb32()
                    if (tableIdx != 0) features?.add("reference-types")
                }
                0x14 -> { // call_ref
                    features?.add("function-references")
                    reader.readUleb32()
                }
                0x15 -> { // return_call_ref
                    features?.add("tail-call")
                    features?.add("function-references")
                    reader.readUleb32()
                }
                0x0E -> { // br_table
                    val countOffset = reader.position
                    val count = reader.readUleb32NonNegative("br_table count")
                    if (count > reader.remaining) {
                        throw MalformedWasmException(
                            countOffset,
                            "br_table declares $count targets, exceeding remaining ${reader.remaining} bytes",
                        )
                    }
                    var k = 0
                    while (k < count) {
                        reader.readUleb32()
                        k++
                    }
                    reader.readUleb32() // default
                }
                0x1C -> { // select t*
                    features?.add("reference-types")
                    val countOffset = reader.position
                    val count = reader.readUleb32NonNegative("select type count")
                    if (count > reader.remaining) {
                        throw MalformedWasmException(
                            countOffset,
                            "select declares $count types, exceeding remaining ${reader.remaining} bytes",
                        )
                    }
                    var k = 0
                    while (k < count) {
                        reader.readValType(onFeature = onFeature, simdAggregateTypes = simdAggregateTypes)
                        k++
                    }
                }
                in 0x28..0x3E -> reader.skipMemArg(onMultiMemory)
                0x41 -> reader.readSleb32()
                0x42 -> reader.skipSleb64()
                0x43 -> reader.skip(4, "f32 immediate")
                0x44 -> reader.skip(8, "f64 immediate")
                in 0x6A..0x6C, in 0x7C..0x7E -> if (isConstExpr) features?.add("extended-const")
                in 0x45..0xBF -> Unit
                in 0xC0..0xC4 -> features?.add("sign-ext")
                0xD0 -> { // ref.null
                    features?.add("reference-types")
                    val ht = reader.readSleb33()
                    if (ht in 0..Int.MAX_VALUE) {
                        features?.add("function-references")
                        if (ht.toInt() in simdAggregateTypes) features?.add("simd")
                    }
                }
                0xD3 -> features?.add("gc")
                in 0xE0..0xE6 -> {
                    features?.add("stack-switching")
                    return false // evolving stack-switching immediates; stop scanning this body
                }
                0xFB -> {
                    features?.add("gc")
                    if (!skipGcOpcode(reader, features, simdAggregateTypes)) return false
                }
                0xFC -> {
                    if (!skipMiscOpcode(reader, features)) return false
                }
                0xFD -> {
                    features?.add("simd")
                    if (!skipSimdOpcode(reader, features)) return false
                }
                0xFE -> {
                    features?.add("threads")
                    if (!skipAtomicOpcode(reader, features)) return false
                }
                else -> return false
            }
        }
        return true
    }

    private fun skipBlockType(
        reader: ByteReader,
        features: MutableSet<String>?,
        simdAggregateTypes: Set<Int> = emptySet(),
    ) {
        val peek = reader.peekU8()
        when {
            peek == 0x40 -> reader.readU8()
            peek == 0x63 || peek == 0x64 -> reader.readValType(
                onFeature = features?.let { f -> { f.add(it) } },
                simdAggregateTypes = simdAggregateTypes,
            )
            peek in 0x41..0x7F -> {
                reader.readValType(
                    onFeature = features?.let { f -> { f.add(it) } },
                    simdAggregateTypes = simdAggregateTypes,
                )
            }
            else -> {
                val raw = reader.readSleb33()
                if (raw in 0..Int.MAX_VALUE) {
                    // MVP grammar only permits 0x40 (empty) or a valtype; any non-negative s33 type index requires multivalue.
                    features?.add("multivalue")
                }
            }
        }
    }

    private fun skipGcOpcode(
        reader: ByteReader,
        features: MutableSet<String>?,
        simdAggregateTypes: Set<Int> = emptySet(),
    ): Boolean {
        fun checkTypeIndex(idx: Int) {
            if (features != null && idx >= 0 && idx in simdAggregateTypes) {
                features.add("simd")
            }
        }
        return when (val sub = reader.readUleb32()) {
            0x00, 0x01, 0x06, 0x07, 0x0B, 0x0C, 0x0D, 0x0E, 0x10 -> {
                checkTypeIndex(reader.readUleb32())
                true
            }
            0x02, 0x03, 0x04, 0x05, 0x08, 0x0A, 0x11, 0x13 -> {
                val first = reader.readUleb32()
                val second = reader.readUleb32()
                checkTypeIndex(first)
                if (sub == 0x11) checkTypeIndex(second) // array.copy dstType srcType
                true
            }
            0x09, 0x12 -> { // array.new_data, array.init_data
                features?.add("bulk-memory")
                checkTypeIndex(reader.readUleb32())
                reader.readUleb32()
                true
            }
            0x0F, 0x1A, 0x1B, 0x1C, 0x1D, 0x1E -> true
            0x14, 0x15, 0x16, 0x17 -> {
                val ht = reader.readSleb33()
                if (ht in 0..Int.MAX_VALUE) checkTypeIndex(ht.toInt())
                true
            }
            0x18, 0x19 -> { // br_on_cast, br_on_cast_fail
                reader.readU8()
                reader.readUleb32()
                val ht1 = reader.readSleb33()
                val ht2 = reader.readSleb33()
                if (ht1 in 0..Int.MAX_VALUE) checkTypeIndex(ht1.toInt())
                if (ht2 in 0..Int.MAX_VALUE) checkTypeIndex(ht2.toInt())
                true
            }
            else -> false
        }
    }

    private fun skipMiscOpcode(reader: ByteReader, features: MutableSet<String>?): Boolean {
        return when (val sub = reader.readUleb32()) {
            in 0..7 -> { // sat trunc
                features?.add("nontrapping-fptoint")
                true
            }
            8 -> { // memory.init
                features?.add("bulk-memory")
                reader.readUleb32()
                val memIdx = reader.readUleb32()
                if (memIdx != 0) features?.add("multi-memory")
                true
            }
            10 -> { // memory.copy
                features?.add("bulk-memory")
                val dst = reader.readUleb32()
                val src = reader.readUleb32()
                if (dst != 0 || src != 0) features?.add("multi-memory")
                true
            }
            9 -> { // data.drop
                features?.add("bulk-memory")
                reader.readUleb32()
                true
            }
            11 -> { // memory.fill
                features?.add("bulk-memory")
                val memIdx = reader.readUleb32()
                if (memIdx != 0) features?.add("multi-memory")
                true
            }
            12 -> { // table.init elemidx tableidx
                features?.add("bulk-memory")
                reader.readUleb32() // elemidx
                if (reader.readUleb32() != 0) features?.add("reference-types")
                true
            }
            13 -> { // elem.drop
                features?.add("bulk-memory")
                reader.readUleb32()
                true
            }
            14 -> { // table.copy dst src
                features?.add("bulk-memory")
                val dst = reader.readUleb32()
                val src = reader.readUleb32()
                if (dst != 0 || src != 0) features?.add("reference-types")
                true
            }
            15, 16, 17 -> { // table.grow/size/fill
                features?.add("reference-types")
                reader.readUleb32()
                true
            }
            else -> false
        }
    }

    private fun skipSimdOpcode(reader: ByteReader, features: MutableSet<String>?): Boolean {
        val onMultiMemory: (() -> Unit)? = features?.let { f -> { f.add("multi-memory") } }
        val sub = reader.readUleb32()
        if (sub in 0x100..0x113) {
            features?.add("relaxed-simd")
            return true
        }
        return when (sub) {
            in 0..11, 92, 93 -> {
                reader.skipMemArg(onMultiMemory)
                true
            }
            12, 13 -> { // v128.const, i8x16.shuffle
                reader.skip(16, "v128 immediate")
                true
            }
            in 21..34 -> { // extract_lane, replace_lane
                reader.readU8()
                true
            }
            in 84..91 -> { // v128.load*_lane, store*_lane
                reader.skipMemArg(onMultiMemory)
                reader.readU8()
                true
            }
            in 0..0xFF -> true
            else -> false
        }
    }

    private fun skipAtomicOpcode(reader: ByteReader, features: MutableSet<String>?): Boolean {
        val onMultiMemory: (() -> Unit)? = features?.let { f -> { f.add("multi-memory") } }
        return when (reader.readUleb32()) {
            0x03 -> {
                reader.readU8()
                true
            }
            in 0x00..0x02, in 0x10..0x4E -> {
                reader.skipMemArg(onMultiMemory)
                true
            }
            else -> false
        }
    }

    fun formatFuncSignature(params: List<String>, results: List<String>): String {
        val paramsText = params.joinToString(", ")
        val resultsText = when (results.size) {
            0 -> "()"
            1 -> results[0]
            else -> results.joinToString(", ", "(", ")")
        }
        return "($paramsText) -> $resultsText"
    }

    fun formatMemorySignature(limits: ParsedLimits): String {
        val addr = if (limits.isMemory64) "i64" else "i32"
        val shared = if (limits.isShared) " shared" else ""
        val max = limits.max?.let { " $it" } ?: ""
        return "memory($addr ${limits.min}$max$shared)"
    }

    fun formatTableSignature(limits: ParsedLimits, refType: String): String {
        val addr = if (limits.isMemory64) "i64 " else ""
        val max = limits.max?.let { "..$it" } ?: ""
        return "table($addr${limits.min}$max $refType)"
    }

    /** WebAssembly binary spec section ordering (note `tag` 13 precedes `global` 6, `dataCount` 12 precedes `code` 10). */
    fun canonicalSectionOrder(sectionId: Int): Int = when (sectionId) {
        1 -> 10
        2 -> 20
        3 -> 30
        4 -> 40
        5 -> 50
        13 -> 55
        6 -> 60
        7 -> 70
        8 -> 80
        9 -> 90
        12 -> 95
        10 -> 100
        11 -> 110
        Int.MAX_VALUE -> Int.MAX_VALUE
        else -> sectionId * 10
    }

    fun ByteArrayOutputStream.writeUleb32(rawValue: Int) {
        var remaining = rawValue
        do {
            var byte = remaining and 0x7F
            remaining = remaining ushr 7
            if (remaining != 0) byte = byte or 0x80
            write(byte)
        } while (remaining != 0)
    }

    fun bytesToHexLower(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val hex = "0123456789abcdef"
        val chars = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val value = bytes[i].toInt() and 0xFF
            chars[i * 2] = hex[value ushr 4]
            chars[i * 2 + 1] = hex[value and 0x0F]
        }
        return String(chars)
    }
}
