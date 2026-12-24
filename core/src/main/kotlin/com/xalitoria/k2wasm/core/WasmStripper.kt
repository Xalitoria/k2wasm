package com.xalitoria.k2wasm.core

import com.xalitoria.k2wasm.core.WasmSectionScanner.canonicalSectionOrder
import com.xalitoria.k2wasm.core.WasmSectionScanner.writeUleb32
import java.io.ByteArrayOutputStream

/** Composable byte-level WebAssembly core-module transformation pass. */
public fun interface WasmBinaryPass {
    public fun transform(wasmBytes: ByteArray): ByteArray
}

/** Outcome of a [WasmStripper] rewrite distinguishing modified output from a no-op with reason. */
public sealed interface WasmRewriteResult {
    public val bytes: ByteArray
    public val changed: Boolean

    public data class Changed(override val bytes: ByteArray) : WasmRewriteResult {
        override val changed: Boolean get() = true
        override fun equals(other: Any?): Boolean = this === other || (other is Changed && bytes.contentEquals(other.bytes))
        override fun hashCode(): Int = bytes.contentHashCode()
    }

    public data class Unchanged(override val bytes: ByteArray, val reason: String) : WasmRewriteResult {
        override val changed: Boolean get() = false
        override fun equals(other: Any?): Boolean =
            this === other || (other is Unchanged && reason == other.reason && bytes.contentEquals(other.bytes))
        override fun hashCode(): Int = 31 * bytes.contentHashCode() + reason.hashCode()
    }
}

/**
 * Pure-Kotlin, deterministic WebAssembly **core module** binary rewriter for section-level
 * transformations that do not require re-encoding function bodies:
 *
 * - [stripCustomSections]: removes debug/metadata custom sections (`name`, `producers`,
 *   `target_features`, `sourceMappingURL`, `.debug_*`) unless explicitly preserved.
 * - [dropExports]: removes exact named exports from section `7` (useful for dropping unused
 *   Component Model `cabi_realloc` exports when not running Binaryen).
 * - [pruneDeadInitStringTable]: removes a dead passive string-table loader in `start`.
 * - [convertStartToInitialize]: turns a WebAssembly `start` section (id `8`) into a standard
 *   WASI Preview 1 reactor `_initialize` export (or a custom name) for hosts that forbid `start`
 *   and invoke `_initialize()` explicitly after instantiation.
 * - [ensureExportedEmptyFunction]: ensures a `() -> ()` export exists (adding a minimal empty
 *   function only if absent).
 *
 * Every public method validates that the input is a well-formed core WebAssembly module (version 1,
 * layer 0) and throws [MalformedWasmException] on truncated inputs, overflowed LEB128 values, or
 * WebAssembly Component Model binaries.
 */
public object WasmStripper {
    /** Matches exact custom-section names or trailing-`*` prefixes (such as `"component-type:*"`). */
    internal fun matchesCustomSectionPattern(sectionName: String, patterns: Set<String>): Boolean {
        for (pattern in patterns) {
            if (pattern == sectionName) return true
            if (pattern.endsWith('*') && sectionName.startsWith(pattern.dropLast(1))) return true
        }
        return false
    }

    public fun stripCustomSectionsPass(preserveNames: Set<String> = emptySet(), keepAllCustom: Boolean = false): WasmBinaryPass =
        WasmBinaryPass { stripCustomSections(it, preserveNames, keepAllCustom) }

    public fun dropExportsPass(exportNames: Set<String>): WasmBinaryPass =
        WasmBinaryPass { dropExports(it, exportNames) }

    public fun stripCustomSections(
        wasmBytes: ByteArray,
        preserveNames: Set<String> = emptySet(),
        keepAllCustom: Boolean = false,
    ): ByteArray {
        WasmSectionScanner.requireFormat(wasmBytes, WasmBinaryFormat.CORE_MODULE)
        if (keepAllCustom) {
            return wasmBytes.copyOf()
        }
        val output = ByteArrayOutputStream(wasmBytes.size)
        output.write(wasmBytes, 0, 8)
        WasmSectionScanner.forEachSection(wasmBytes, WasmBinaryFormat.CORE_MODULE, readCustomName = true) { section ->
            if (section.id == 0) {
                if (matchesCustomSectionPattern(section.customName.orEmpty(), preserveNames)) {
                    output.write(wasmBytes, section.sectionStart, section.totalSize)
                }
            } else {
                output.write(wasmBytes, section.sectionStart, section.totalSize)
            }
        }
        return output.toByteArray()
    }

    public fun dropExports(wasmBytes: ByteArray, exportNames: Set<String>): ByteArray {
        WasmSectionScanner.requireFormat(wasmBytes, WasmBinaryFormat.CORE_MODULE)
        if (exportNames.isEmpty()) return wasmBytes.copyOf()
        val output = ByteArrayOutputStream(wasmBytes.size)
        output.write(wasmBytes, 0, 8)
        WasmSectionScanner.forEachSection(wasmBytes, WasmBinaryFormat.CORE_MODULE, readCustomName = false) { section ->
            if (section.id == 7) {
                val reader = ByteReader(wasmBytes, section.payloadStart, section.payloadEnd)
                val count = reader.readUleb32NonNegative("export count")
                val kept = ArrayList<ByteArray>(minOf(count, reader.remaining / 3 + 1))
                var i = 0
                while (i < count) {
                    val entryStart = reader.position
                    val name = reader.readUtf8Name(section.payloadEnd)
                    reader.readU8() // kind
                    reader.readUleb32NonNegative("export index")
                    if (name !in exportNames) {
                        kept.add(wasmBytes.copyOfRange(entryStart, reader.position))
                    }
                    i++
                }
                if (kept.isNotEmpty()) {
                    writeExportSection(output, kept)
                }
            } else {
                output.write(wasmBytes, section.sectionStart, section.totalSize)
            }
        }
        return output.toByteArray()
    }

    /**
     * Removes a dead Kotlin/Wasm string-index-table loader left in the `start` function after
     * Binaryen eliminates all string literals (when `--ignore-implicit-traps` is disabled for
     * soundness).
     *
     * Matches **only** the exact pattern:
     * 1. A `start` section targeting a non-exported local function whose entire body is
     *    `0 locals; i32.const 0; i32.const <N>; array.new_data <T> 0; drop; end`.
     * 2. A `data` section containing a single passive segment (`flags == 0x01`) of index `0`.
     * 3. Conservative byte scan confirming no other function body, global initializer, or element
     *    segment contains any data-segment instruction prefix (`0xFB 0x09` `array.new_data`,
     *    `0xFB 0x12` `array.init_data`, `0xFB 0x13` `array.init_elem`, `0xFC 0x08` `memory.init`,
     *    `0xFC 0x09` `data.drop`).
     *
     * When all three hold, the `start` section, `data` section, and `dataCount` section are
     * removed and the dead `start` function body is replaced with an empty `() -> ()` body
     * (`0x00 0x0B`) rather than deleted so all function indices and any remaining references stay
     * valid. Otherwise [wasmBytes] is returned unchanged.
     */
    public fun pruneDeadInitStringTable(wasmBytes: ByteArray): ByteArray =
        pruneDeadInitStringTableWithResult(wasmBytes).bytes

    /** Same as [pruneDeadInitStringTable], returning a [WasmRewriteResult] explaining any no-op. */
    public fun pruneDeadInitStringTableWithResult(wasmBytes: ByteArray): WasmRewriteResult {
        var importedFuncCount = 0
        var startFuncIndex: Int? = null
        val exportedFuncs = mutableSetOf<Int>()
        val globalSectionRanges = mutableListOf<IntRange>()
        val elementSectionRanges = mutableListOf<IntRange>()
        var codeSectionRange: IntRange? = null
        var dataSegmentCount = 0
        var singleDataSegmentIsPassive = false
        var hasDataSection = false

        WasmSectionScanner.forEachSection(wasmBytes, WasmBinaryFormat.CORE_MODULE, readCustomName = false) { section ->
            when (section.id) {
                2 -> {
                    val info = WasmSectionScanner.scanImportSection(wasmBytes, section.payloadStart, section.payloadEnd, strict = true)
                    importedFuncCount += info.functionCount
                }
                6 -> globalSectionRanges.add(section.payloadStart until section.payloadEnd)
                7 -> {
                    val reader = ByteReader(wasmBytes, section.payloadStart, section.payloadEnd)
                    val count = reader.readUleb32NonNegative("export count")
                    var i = 0
                    while (i < count) {
                        reader.skipName(section.payloadEnd)
                        val kind = reader.readU8()
                        val idx = reader.readUleb32NonNegative("export index")
                        if (kind == 0x00) exportedFuncs.add(idx)
                        i++
                    }
                }
                8 -> {
                    val reader = ByteReader(wasmBytes, section.payloadStart, section.payloadEnd)
                    startFuncIndex = reader.readUleb32NonNegative("start function index")
                }
                9 -> elementSectionRanges.add(section.payloadStart until section.payloadEnd)
                10 -> codeSectionRange = section.payloadStart until section.payloadEnd
                11 -> {
                    val reader = ByteReader(wasmBytes, section.payloadStart, section.payloadEnd)
                    hasDataSection = true
                    dataSegmentCount = reader.readUleb32NonNegative("data segment count")
                    if (dataSegmentCount == 1 && reader.hasRemaining()) {
                        singleDataSegmentIsPassive = reader.readU8() == 0x01
                    }
                }
            }
        }

        fun unchanged(reason: String): WasmRewriteResult = WasmRewriteResult.Unchanged(wasmBytes.copyOf(), reason)

        val targetStartFunc = startFuncIndex ?: return unchanged("Module has no start section.")
        if (!hasDataSection || dataSegmentCount != 1 || !singleDataSegmentIsPassive) {
            return unchanged("Module does not have a single passive data segment.")
        }
        if (targetStartFunc < importedFuncCount) return unchanged("Start function is imported.")
        if (targetStartFunc in exportedFuncs) return unchanged("Start function is exported.")
        val codeRange = codeSectionRange ?: return unchanged("Module has no code section.")
        val codeStart = codeRange.first
        val codeEnd = codeRange.last + 1

        val codeInfo = WasmSectionScanner.scanCodeSection(wasmBytes, codeStart, codeEnd, scanFeatures = false)
        val bodyRanges = codeInfo.bodyRanges
        val startLocalIndex = targetStartFunc - importedFuncCount
        if (startLocalIndex !in bodyRanges.indices) return unchanged("Start function index out of code section bounds.")

        val startRange = bodyRanges[startLocalIndex]
        if (!isDeadArrayNewDataZeroDropBody(wasmBytes, startRange.first, startRange.last + 1)) {
            return unchanged("Start function body does not match dead array.new_data + drop pattern.")
        }

        for ([idx, range] in bodyRanges.withIndex()) {
            if (idx == startLocalIndex) continue
            if (containsDataSegmentOpcodePrefix(wasmBytes, range.first, range.last + 1)) {
                return unchanged("Another function body may reference a data segment.")
            }
        }
        for (range in globalSectionRanges) {
            if (containsDataSegmentOpcodePrefix(wasmBytes, range.first, range.last + 1)) {
                return unchanged("A global initializer may reference a data segment.")
            }
        }
        for (range in elementSectionRanges) {
            if (containsDataSegmentOpcodePrefix(wasmBytes, range.first, range.last + 1)) {
                return unchanged("An element segment may reference a data segment.")
            }
        }

        val newCodeBody = ByteArrayOutputStream((codeEnd - codeStart).coerceAtLeast(16))
        newCodeBody.writeUleb32(bodyRanges.size)
        for ([idx, range] in bodyRanges.withIndex()) {
            if (idx == startLocalIndex) {
                newCodeBody.writeUleb32(2)
                newCodeBody.write(0x00)
                newCodeBody.write(0x0B)
            } else {
                val len = range.last - range.first + 1
                newCodeBody.writeUleb32(len)
                newCodeBody.write(wasmBytes, range.first, len)
            }
        }
        val newCodeBytes = newCodeBody.toByteArray()

        val output = ByteArrayOutputStream(wasmBytes.size)
        output.write(wasmBytes, 0, 8)
        WasmSectionScanner.forEachSection(wasmBytes, WasmBinaryFormat.CORE_MODULE, readCustomName = false) { section ->
            when (section.id) {
                8, 11, 12 -> Unit // drop start, dead passive data, and dataCount sections
                10 -> {
                    output.write(10)
                    output.writeUleb32(newCodeBytes.size)
                    output.write(newCodeBytes)
                }
                else -> output.write(wasmBytes, section.sectionStart, section.totalSize)
            }
        }
        return WasmRewriteResult.Changed(output.toByteArray())
    }

    private fun isDeadArrayNewDataZeroDropBody(bytes: ByteArray, start: Int, end: Int): Boolean {
        return try {
            val r = ByteReader(bytes, start, end)
            if (r.readUleb32() != 0) return false // 0 local declarations
            if (r.readU8() != 0x41) return false // i32.const
            if (r.readSleb32() != 0) return false // offset == 0
            if (r.readU8() != 0x41) return false // i32.const
            val length = r.readSleb32()
            if (length < 0) return false
            if (r.readU8() != 0xFB || r.readUleb32() != 0x09) return false // array.new_data
            r.readUleb32() // type index
            if (r.readUleb32() != 0) return false // data segment 0
            if (r.readU8() != 0x1A) return false // drop
            if (r.readU8() != 0x0B) return false // end
            r.position == end
        } catch (_: MalformedWasmException) {
            false
        }
    }

    private fun containsDataSegmentOpcodePrefix(bytes: ByteArray, start: Int, end: Int): Boolean {
        var i = start
        while (i + 1 < end) {
            val b0 = bytes[i].toInt() and 0xFF
            val b1 = bytes[i + 1].toInt() and 0xFF
            if (b0 == 0xFB && (b1 == 0x09 || b1 == 0x12 || b1 == 0x13)) return true
            if (b0 == 0xFC && (b1 == 0x08 || b1 == 0x09)) return true
            i++
        }
        return false
    }

    /**
     * Converts the module's `start` section (id `8`) into an exported function named [exportName]
     * (default `"_initialize"`). Returns [wasmBytes] unchanged if the module has no `start` section
     * or already exports [exportName] (use [convertStartToInitializeWithResult] to observe why).
     */
    public fun convertStartToInitialize(wasmBytes: ByteArray, exportName: String = "_initialize"): ByteArray =
        convertStartToInitializeWithResult(wasmBytes, exportName).bytes

    /** Same as [convertStartToInitialize], returning a [WasmRewriteResult] explaining any no-op. */
    public fun convertStartToInitializeWithResult(wasmBytes: ByteArray, exportName: String = "_initialize"): WasmRewriteResult {
        var totalDefinedTypes = 0
        var existingVoidVoidType: Int? = null
        var standaloneVoidVoidTypes: Set<Int> = emptySet()
        var importedFuncCount = 0
        val definedFuncTypes = mutableListOf<Int>()
        var hasTypeSection = false
        var hasFuncSection = false
        var hasExportSection = false
        var hasCodeSection = false
        var startFuncIndex: Int? = null
        var alreadyExported = false

        WasmSectionScanner.forEachSection(wasmBytes, WasmBinaryFormat.CORE_MODULE, readCustomName = false) { section ->
            when (section.id) {
                1 -> {
                    hasTypeSection = true
                    val typeInfo = WasmSectionScanner.scanTypeSection(
                        wasmBytes,
                        section.payloadStart,
                        section.payloadEnd,
                        strictUnknown = true,
                    )
                    totalDefinedTypes = typeInfo.totalDefinedTypes
                    existingVoidVoidType = typeInfo.firstVoidVoidType
                    standaloneVoidVoidTypes = typeInfo.standaloneVoidVoidTypes
                }
                2 -> {
                    val info = WasmSectionScanner.scanImportSection(wasmBytes, section.payloadStart, section.payloadEnd, strict = true)
                    importedFuncCount += info.functionCount
                }
                3 -> {
                    hasFuncSection = true
                    val reader = ByteReader(wasmBytes, section.payloadStart, section.payloadEnd)
                    val count = reader.readUleb32NonNegative("function count")
                    var i = 0
                    while (i < count) {
                        definedFuncTypes.add(reader.readUleb32NonNegative("function type index"))
                        i++
                    }
                }
                7 -> {
                    hasExportSection = true
                    val reader = ByteReader(wasmBytes, section.payloadStart, section.payloadEnd)
                    val count = reader.readUleb32NonNegative("export count")
                    var i = 0
                    while (i < count) {
                        val name = reader.readUtf8Name(section.payloadEnd)
                        reader.readU8()
                        reader.readUleb32NonNegative("export index")
                        if (name == exportName) alreadyExported = true
                        i++
                    }
                }
                8 -> {
                    val reader = ByteReader(wasmBytes, section.payloadStart, section.payloadEnd)
                    startFuncIndex = reader.readUleb32NonNegative("start function index")
                }
                10 -> hasCodeSection = true
            }
        }
        val targetFuncIndex = startFuncIndex
            ?: return WasmRewriteResult.Unchanged(wasmBytes.copyOf(), "Module has no start section.")
        if (alreadyExported) {
            return WasmRewriteResult.Unchanged(
                wasmBytes.copyOf(),
                "Module already exports '$exportName'; start section was left intact.",
            )
        }

        // Under WasmGC iso-recursive typing (e.g. Binaryen --closed-world), the start function's
        // `() -> ()` type may have been placed inside a multi-type `rec` group, which Component
        // Model encoders (`wasm-tools component new`) reject for `_initialize`. Emit a minimal
        // trampoline with a standalone `() -> ()` type whenever the start function's type is not
        // already a standalone top-level `() -> ()`.
        val definedIdx = targetFuncIndex - importedFuncCount
        val startTypeIndex = if (definedIdx in definedFuncTypes.indices) definedFuncTypes[definedIdx] else null
        val needsStandaloneTrampoline = startTypeIndex != null && startTypeIndex !in standaloneVoidVoidTypes

        if (!needsStandaloneTrampoline) {
            val newEntry = encodeFuncExportEntry(exportName, targetFuncIndex)
            val output = ByteArrayOutputStream(wasmBytes.size + newEntry.size + 8)
            output.write(wasmBytes, 0, 8)
            var insertedExport = false

            WasmSectionScanner.forEachSection(wasmBytes, WasmBinaryFormat.CORE_MODULE, readCustomName = false) { section ->
                if (!hasExportSection && !insertedExport && section.id != 0 &&
                    canonicalSectionOrder(section.id) > canonicalSectionOrder(7)
                ) {
                    writeExportSection(output, listOf(newEntry))
                    insertedExport = true
                }
                when (section.id) {
                    7 -> {
                        appendVectorEntry(output, 7, wasmBytes, section.payloadStart, section.payloadEnd, newEntry)
                        insertedExport = true
                    }
                    8 -> Unit // drop start section
                    else -> output.write(wasmBytes, section.sectionStart, section.totalSize)
                }
            }
            if (!hasExportSection && !insertedExport) {
                writeExportSection(output, listOf(newEntry))
            }
            return WasmRewriteResult.Changed(output.toByteArray())
        }

        val voidTypeIndex = existingVoidVoidType ?: totalDefinedTypes
        val needNewType = existingVoidVoidType == null
        val newFuncIndexLong = importedFuncCount.toLong() + definedFuncTypes.size.toLong()
        if (newFuncIndexLong > Int.MAX_VALUE.toLong()) {
            throw MalformedWasmException(0, "Function index overflow when wrapping '$exportName'")
        }
        val exportEntry = encodeFuncExportEntry(exportName, newFuncIndexLong.toInt())
        val voidTypeBytes = byteArrayOf(0x60, 0x00, 0x00)
        val funcTypeBytes = ByteArrayOutputStream(5).apply { writeUleb32(voidTypeIndex) }.toByteArray()
        val trampolineInstr = ByteArrayOutputStream(8).apply {
            write(0x00) // 0 local declarations
            write(0x10) // call
            writeUleb32(targetFuncIndex)
            write(0x0B) // end
        }.toByteArray()
        val trampolineBody = ByteArrayOutputStream(trampolineInstr.size + 4).apply {
            writeUleb32(trampolineInstr.size)
            write(trampolineInstr)
        }.toByteArray()

        val output = ByteArrayOutputStream(wasmBytes.size + exportEntry.size + trampolineBody.size + 32)
        output.write(wasmBytes, 0, 8)
        var emittedType = !needNewType || hasTypeSection
        var emittedFunc = hasFuncSection
        var emittedExport = hasExportSection
        var emittedCode = hasCodeSection

        fun emitMissingBefore(nextSectionId: Int) {
            if (nextSectionId == 0) return
            val nextOrder = canonicalSectionOrder(nextSectionId)
            if (!emittedType && nextOrder > canonicalSectionOrder(1)) {
                val body = byteArrayOf(0x01, 0x60, 0x00, 0x00)
                output.write(1); output.writeUleb32(body.size); output.write(body)
                emittedType = true
            }
            if (!emittedFunc && nextOrder > canonicalSectionOrder(3)) {
                val body = ByteArrayOutputStream().apply { writeUleb32(1); writeUleb32(voidTypeIndex) }.toByteArray()
                output.write(3); output.writeUleb32(body.size); output.write(body)
                emittedFunc = true
            }
            if (!emittedExport && nextOrder > canonicalSectionOrder(7)) {
                writeExportSection(output, listOf(exportEntry))
                emittedExport = true
            }
            if (!emittedCode && nextOrder > canonicalSectionOrder(10)) {
                val body = ByteArrayOutputStream().apply { writeUleb32(1); write(trampolineBody) }.toByteArray()
                output.write(10); output.writeUleb32(body.size); output.write(body)
                emittedCode = true
            }
        }

        WasmSectionScanner.forEachSection(wasmBytes, WasmBinaryFormat.CORE_MODULE, readCustomName = false) { section ->
            emitMissingBefore(section.id)
            when (section.id) {
                1 -> if (needNewType) {
                    appendVectorEntry(output, 1, wasmBytes, section.payloadStart, section.payloadEnd, voidTypeBytes)
                } else {
                    output.write(wasmBytes, section.sectionStart, section.totalSize)
                }
                3 -> appendVectorEntry(output, 3, wasmBytes, section.payloadStart, section.payloadEnd, funcTypeBytes)
                7 -> appendVectorEntry(output, 7, wasmBytes, section.payloadStart, section.payloadEnd, exportEntry)
                8 -> Unit // drop start section
                10 -> appendVectorEntry(output, 10, wasmBytes, section.payloadStart, section.payloadEnd, trampolineBody)
                else -> output.write(wasmBytes, section.sectionStart, section.totalSize)
            }
        }
        emitMissingBefore(Int.MAX_VALUE)
        return WasmRewriteResult.Changed(output.toByteArray())
    }

    /**
     * Ensures the module exports a `() -> ()` function named [exportName] (default
     * `"_initialize"`). If an export with that name already exists, returns [wasmBytes] unchanged;
     * otherwise appends a minimal empty `() -> ()` function (reusing a top-level `() -> ()` type
     * when present, or appending one to the type section) and exports it.
     */
    public fun ensureExportedEmptyFunction(wasmBytes: ByteArray, exportName: String = "_initialize"): ByteArray =
        ensureExportedEmptyFunctionWithResult(wasmBytes, exportName).bytes

    /** Same as [ensureExportedEmptyFunction], returning a [WasmRewriteResult] explaining any no-op. */
    public fun ensureExportedEmptyFunctionWithResult(wasmBytes: ByteArray, exportName: String = "_initialize"): WasmRewriteResult {
        var totalDefinedTypes = 0
        var existingVoidVoidType: Int? = null
        var importedFuncCount = 0
        var definedFuncCount = 0
        var hasTypeSection = false
        var hasFuncSection = false
        var hasExportSection = false
        var hasCodeSection = false
        var alreadyExported = false

        WasmSectionScanner.forEachSection(wasmBytes, WasmBinaryFormat.CORE_MODULE, readCustomName = false) { section ->
            when (section.id) {
                1 -> {
                    hasTypeSection = true
                    val typeInfo = WasmSectionScanner.scanTypeSection(
                        wasmBytes,
                        section.payloadStart,
                        section.payloadEnd,
                        strictUnknown = true,
                    )
                    totalDefinedTypes = typeInfo.totalDefinedTypes
                    existingVoidVoidType = typeInfo.firstVoidVoidType
                }
                2 -> {
                    val info = WasmSectionScanner.scanImportSection(wasmBytes, section.payloadStart, section.payloadEnd, strict = true)
                    importedFuncCount += info.functionCount
                }
                3 -> {
                    hasFuncSection = true
                    val reader = ByteReader(wasmBytes, section.payloadStart, section.payloadEnd)
                    definedFuncCount = reader.readUleb32NonNegative("function count")
                }
                7 -> {
                    hasExportSection = true
                    val reader = ByteReader(wasmBytes, section.payloadStart, section.payloadEnd)
                    val count = reader.readUleb32NonNegative("export count")
                    var i = 0
                    while (i < count) {
                        val name = reader.readUtf8Name(section.payloadEnd)
                        reader.readU8()
                        reader.readUleb32NonNegative("export index")
                        if (name == exportName) alreadyExported = true
                        i++
                    }
                }
                10 -> hasCodeSection = true
            }
        }
        if (alreadyExported) {
            return WasmRewriteResult.Unchanged(wasmBytes.copyOf(), "Module already exports '$exportName'.")
        }

        val voidTypeIndex = existingVoidVoidType ?: totalDefinedTypes
        val needNewType = existingVoidVoidType == null
        val newFuncIndexLong = importedFuncCount.toLong() + definedFuncCount.toLong()
        if (newFuncIndexLong > Int.MAX_VALUE.toLong()) {
            throw MalformedWasmException(0, "Function index overflow when appending '$exportName'")
        }
        val exportEntry = encodeFuncExportEntry(exportName, newFuncIndexLong.toInt())

        val output = ByteArrayOutputStream(wasmBytes.size + exportEntry.size + 32)
        output.write(wasmBytes, 0, 8)
        var emittedType = !needNewType || hasTypeSection
        var emittedFunc = hasFuncSection
        var emittedExport = hasExportSection
        var emittedCode = hasCodeSection

        fun emitMissingBefore(nextSectionId: Int) {
            if (nextSectionId == 0) return
            val nextOrder = canonicalSectionOrder(nextSectionId)
            if (!emittedType && nextOrder > canonicalSectionOrder(1)) {
                val body = byteArrayOf(0x01, 0x60, 0x00, 0x00)
                output.write(1); output.writeUleb32(body.size); output.write(body)
                emittedType = true
            }
            if (!emittedFunc && nextOrder > canonicalSectionOrder(3)) {
                val body = ByteArrayOutputStream().apply { writeUleb32(1); writeUleb32(voidTypeIndex) }.toByteArray()
                output.write(3); output.writeUleb32(body.size); output.write(body)
                emittedFunc = true
            }
            if (!emittedExport && nextOrder > canonicalSectionOrder(7)) {
                writeExportSection(output, listOf(exportEntry))
                emittedExport = true
            }
            if (!emittedCode && nextOrder > canonicalSectionOrder(10)) {
                val body = byteArrayOf(0x01, 0x02, 0x00, 0x0B)
                output.write(10); output.writeUleb32(body.size); output.write(body)
                emittedCode = true
            }
        }

        val voidTypeBytes = byteArrayOf(0x60, 0x00, 0x00)
        val funcTypeBytes = ByteArrayOutputStream(5).apply { writeUleb32(voidTypeIndex) }.toByteArray()
        val emptyBodyBytes = byteArrayOf(0x02, 0x00, 0x0B)

        WasmSectionScanner.forEachSection(wasmBytes, WasmBinaryFormat.CORE_MODULE, readCustomName = false) { section ->
            emitMissingBefore(section.id)
            when (section.id) {
                1 -> if (needNewType) {
                    appendVectorEntry(output, 1, wasmBytes, section.payloadStart, section.payloadEnd, voidTypeBytes)
                } else {
                    output.write(wasmBytes, section.sectionStart, section.totalSize)
                }
                3 -> appendVectorEntry(output, 3, wasmBytes, section.payloadStart, section.payloadEnd, funcTypeBytes)
                7 -> appendVectorEntry(output, 7, wasmBytes, section.payloadStart, section.payloadEnd, exportEntry)
                10 -> appendVectorEntry(output, 10, wasmBytes, section.payloadStart, section.payloadEnd, emptyBodyBytes)
                else -> output.write(wasmBytes, section.sectionStart, section.totalSize)
            }
        }
        emitMissingBefore(Int.MAX_VALUE)
        return WasmRewriteResult.Changed(output.toByteArray())
    }

    private fun encodeFuncExportEntry(exportName: String, funcIndex: Int): ByteArray =
        ByteArrayOutputStream(exportName.length + 8).apply {
            val nameBytes = exportName.encodeToByteArray()
            writeUleb32(nameBytes.size)
            write(nameBytes)
            write(0x00) // func export kind
            writeUleb32(funcIndex)
        }.toByteArray()

    private fun appendVectorEntry(
        output: ByteArrayOutputStream,
        sectionId: Int,
        wasmBytes: ByteArray,
        payloadStart: Int,
        payloadEnd: Int,
        newEntry: ByteArray,
    ) {
        val reader = ByteReader(wasmBytes, payloadStart, payloadEnd)
        val count = reader.readUleb32NonNegative("section $sectionId entry count")
        if (count == Int.MAX_VALUE) {
            throw MalformedWasmException(payloadStart, "Section $sectionId entry count overflow")
        }
        val existingLen = payloadEnd - reader.position
        val body = ByteArrayOutputStream(existingLen + newEntry.size + 5).apply {
            writeUleb32(count + 1)
            write(wasmBytes, reader.position, existingLen)
            write(newEntry)
        }.toByteArray()
        output.write(sectionId)
        output.writeUleb32(body.size)
        output.write(body)
    }

    private fun writeExportSection(output: ByteArrayOutputStream, entries: List<ByteArray>) {
        val body = ByteArrayOutputStream()
        body.writeUleb32(entries.size)
        for (entry in entries) body.write(entry)
        val bytes = body.toByteArray()
        output.write(7)
        output.writeUleb32(bytes.size)
        output.write(bytes)
    }
}
