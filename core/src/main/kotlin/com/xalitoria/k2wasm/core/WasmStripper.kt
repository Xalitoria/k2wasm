package com.xalitoria.k2wasm.core

import java.io.ByteArrayOutputStream

/**
 * Pure-Kotlin, deterministic WebAssembly binary rewriter for section-level transformations that
 * do not require re-encoding function bodies:
 *
 * - [stripCustomSections]: removes debug/metadata custom sections (`name`, `producers`,
 *   `target_features`, `sourceMappingURL`, `.debug_*`) unless explicitly preserved.
 * - [dropExports]: removes exact named exports from section `7` (useful for dropping unused
 *   Component Model `cabi_realloc` exports when not running Binaryen).
 * - [convertStartToInitialize]: turns a WebAssembly `start` section (id `8`) into a standard
 *   WASI Preview 1 reactor `_initialize` export (or a custom name) for hosts that forbid `start`
 *   and invoke `_initialize()` explicitly after instantiation.
 */
object WasmStripper {
    /** Matches exact custom-section names or trailing-`*` prefixes (such as `"component-type:*"`). */
    internal fun matchesCustomSectionPattern(sectionName: String, patterns: Set<String>): Boolean {
        for (pattern in patterns) {
            if (pattern == sectionName) return true
            if (pattern.endsWith('*') && sectionName.startsWith(pattern.dropLast(1))) return true
        }
        return false
    }

    fun stripCustomSections(
        wasmBytes: ByteArray,
        preserveNames: Set<String> = emptySet(),
        keepAllCustom: Boolean = false,
    ): ByteArray {
        if (keepAllCustom || wasmBytes.size < 8) return wasmBytes.copyOf()
        val output = ByteArrayOutputStream(wasmBytes.size)
        output.write(wasmBytes, 0, 8)
        val reader = ByteReader(wasmBytes, 8)
        while (reader.hasRemaining()) {
            val sectionStart = reader.position
            val sectionId = reader.readU8()
            val payloadSize = reader.readUleb32()
            val payloadStart = reader.position
            val payloadEnd = payloadStart + payloadSize
            if (sectionId == 0) {
                val customName = reader.readUtf8Name(payloadEnd)
                if (matchesCustomSectionPattern(customName, preserveNames)) {
                    output.write(wasmBytes, sectionStart, payloadEnd - sectionStart)
                }
            } else {
                output.write(wasmBytes, sectionStart, payloadEnd - sectionStart)
            }
            reader.position = payloadEnd
        }
        return output.toByteArray()
    }

    fun dropExports(wasmBytes: ByteArray, exportNames: Set<String>): ByteArray {
        if (exportNames.isEmpty() || wasmBytes.size < 8) return wasmBytes.copyOf()
        val output = ByteArrayOutputStream(wasmBytes.size)
        output.write(wasmBytes, 0, 8)
        val reader = ByteReader(wasmBytes, 8)
        while (reader.hasRemaining()) {
            val sectionStart = reader.position
            val sectionId = reader.readU8()
            val payloadSize = reader.readUleb32()
            val payloadStart = reader.position
            val payloadEnd = payloadStart + payloadSize
            if (sectionId == 7) {
                val count = reader.readUleb32()
                val kept = ArrayList<ByteArray>(count)
                repeat(count) {
                    val entryStart = reader.position
                    val name = reader.readUtf8Name(payloadEnd)
                    reader.readU8() // kind
                    reader.readUleb32() // index
                    if (name !in exportNames) {
                        kept.add(wasmBytes.copyOfRange(entryStart, reader.position))
                    }
                }
                if (kept.isNotEmpty()) {
                    writeExportSection(output, kept)
                }
            } else {
                output.write(wasmBytes, sectionStart, payloadEnd - sectionStart)
            }
            reader.position = payloadEnd
        }
        return output.toByteArray()
    }

    /**
     * Removes a dead Kotlin/Wasm string-index-table loader left in the `start` function after
     * Binaryen eliminates all string literals (when `--ignore-implicit-traps` is disabled for
     * soundness).
     *
     * Matches **only** the exact pattern:
     * 1. A `start` section targeting a non-exported, non-referenced local function whose entire
     *    body is `0 locals; i32.const 0; i32.const <N>; array.new_data <T> 0; drop; end`.
     * 2. A `data` section containing a single passive segment (`flags == 0x01`) of index `0`.
     * 3. Conservative byte scan confirming no other function body or global initializer contains
     *    any data-segment instruction prefix (`0xFB 0x09` `array.new_data`, `0xFB 0x13`
     *    `array.init_data`, `0xFC 0x08` `memory.init`, `0xFC 0x09` `data.drop`).
     *
     * When all three hold, the `start` section, `data` section, and `dataCount` section are
     * removed and the dead `start` function body is replaced with `nop` (`0x00 0x0B`). Otherwise
     * [wasmBytes] is returned unchanged.
     */
    fun pruneDeadInitStringTable(wasmBytes: ByteArray): ByteArray {
        if (wasmBytes.size < 8) return wasmBytes.copyOf()

        var importedFuncCount = 0
        var startFuncIndex: Int? = null
        val exportedFuncs = mutableSetOf<Int>()
        val globalSectionRanges = mutableListOf<Pair<Int, Int>>()
        val elementSectionRanges = mutableListOf<Pair<Int, Int>>()
        var codeSectionPayload: Pair<Int, Int>? = null
        var dataSegmentCount = 0
        var singleDataSegmentIsPassive = false
        var hasDataSection = false

        val scan = ByteReader(wasmBytes, 8)
        while (scan.hasRemaining()) {
            val sid = scan.readU8()
            val sz = scan.readUleb32()
            val start = scan.position
            val end = start + sz
            when (sid) {
                2 -> {
                    val count = scan.readUleb32()
                    repeat(count) {
                        if (scan.position >= end) return@repeat
                        scan.skipName(end)
                        scan.skipName(end)
                        when (scan.readU8()) {
                            0x00 -> { importedFuncCount++; scan.readUleb32() }
                            0x01 -> { scan.skipRefType(); scan.skipLimits() }
                            0x02 -> scan.skipLimits()
                            0x03 -> { scan.skipValType(); scan.readU8() }
                            0x04 -> { scan.readU8(); scan.readUleb32() }
                            else -> scan.position = end
                        }
                    }
                }
                6 -> globalSectionRanges.add(start to end)
                7 -> {
                    val count = scan.readUleb32()
                    repeat(count) {
                        scan.skipName(end)
                        val kind = scan.readU8()
                        val idx = scan.readUleb32()
                        if (kind == 0x00) exportedFuncs.add(idx)
                    }
                }
                8 -> startFuncIndex = scan.readUleb32()
                9 -> elementSectionRanges.add(start to end)
                10 -> codeSectionPayload = start to end
                11 -> {
                    hasDataSection = true
                    dataSegmentCount = scan.readUleb32()
                    if (dataSegmentCount == 1 && scan.position < end) {
                        singleDataSegmentIsPassive = scan.readU8() == 0x01
                    }
                }
            }
            scan.position = end
        }

        val targetStartFunc = startFuncIndex ?: return wasmBytes.copyOf()
        if (!hasDataSection || dataSegmentCount != 1 || !singleDataSegmentIsPassive) return wasmBytes.copyOf()
        if (targetStartFunc < importedFuncCount || targetStartFunc in exportedFuncs) return wasmBytes.copyOf()
        val (codeStart, codeEnd) = codeSectionPayload ?: return wasmBytes.copyOf()

        val startLocalIndex = targetStartFunc - importedFuncCount
        val codeReader = ByteReader(wasmBytes, codeStart)
        val bodyCount = codeReader.readUleb32()
        if (startLocalIndex !in 0 until bodyCount) return wasmBytes.copyOf()

        val bodyRanges = ArrayList<Pair<Int, Int>>(bodyCount)
        repeat(bodyCount) {
            val bsz = codeReader.readUleb32()
            val bStart = codeReader.position
            val bEnd = bStart + bsz
            bodyRanges.add(bStart to bEnd)
            codeReader.position = bEnd
        }

        val (startBodyBegin, startBodyEnd) = bodyRanges[startLocalIndex]
        if (!isDeadArrayNewDataZeroDropBody(wasmBytes, startBodyBegin, startBodyEnd)) {
            return wasmBytes.copyOf()
        }

        // Conservatively ensure no other code body or global initializer contains a data-segment opcode.
        for ((idx, range) in bodyRanges.withIndex()) {
            if (idx == startLocalIndex) continue
            if (containsDataSegmentOpcodePrefix(wasmBytes, range.first, range.second)) {
                return wasmBytes.copyOf()
            }
        }
        for (range in globalSectionRanges) {
            if (containsDataSegmentOpcodePrefix(wasmBytes, range.first, range.second)) {
                return wasmBytes.copyOf()
            }
        }
        for (range in elementSectionRanges) {
            if (containsDataSegmentOpcodePrefix(wasmBytes, range.first, range.second)) {
                return wasmBytes.copyOf()
            }
        }

        // Rebuild code section with the dead start body replaced by `0x00 0x0B` (empty function).
        val newCodeBody = ByteArrayOutputStream(codeEnd - codeStart)
        newCodeBody.writeUleb32(bodyCount)
        for ((idx, range) in bodyRanges.withIndex()) {
            if (idx == startLocalIndex) {
                newCodeBody.writeUleb32(2)
                newCodeBody.write(0x00)
                newCodeBody.write(0x0B)
            } else {
                val len = range.second - range.first
                newCodeBody.writeUleb32(len)
                newCodeBody.write(wasmBytes, range.first, len)
            }
        }
        val newCodeBytes = newCodeBody.toByteArray()

        val output = ByteArrayOutputStream(wasmBytes.size)
        output.write(wasmBytes, 0, 8)
        val reader = ByteReader(wasmBytes, 8)
        while (reader.hasRemaining()) {
            val sectionStart = reader.position
            val sid = reader.readU8()
            val sz = reader.readUleb32()
            val payloadEnd = reader.position + sz
            when (sid) {
                8, 11, 12 -> Unit // drop start, dead passive data, and dataCount sections
                10 -> {
                    output.write(10)
                    output.writeUleb32(newCodeBytes.size)
                    output.write(newCodeBytes)
                }
                else -> output.write(wasmBytes, sectionStart, payloadEnd - sectionStart)
            }
            reader.position = payloadEnd
        }
        return output.toByteArray()
    }

    private fun isDeadArrayNewDataZeroDropBody(bytes: ByteArray, start: Int, end: Int): Boolean {
        return try {
            val r = ByteReader(bytes, start)
            if (r.readUleb32() != 0) return false // 0 local declarations
            if (r.readU8() != 0x41) return false // i32.const
            if (readSleb32(r) != 0) return false // offset == 0
            if (r.readU8() != 0x41) return false // i32.const
            val length = readSleb32(r)
            if (length < 0) return false
            if (r.readU8() != 0xFB || r.readUleb32() != 0x09) return false // array.new_data
            r.readUleb32() // type index
            if (r.readUleb32() != 0) return false // data segment 0
            if (r.readU8() != 0x1A) return false // drop
            if (r.readU8() != 0x0B) return false // end
            r.position == end
        } catch (_: RuntimeException) {
            false
        }
    }

    private fun readSleb32(r: ByteReader): Int {
        var result = 0
        var shift = 0
        var byte: Int
        do {
            byte = r.readU8()
            result = result or ((byte and 0x7F) shl shift)
            shift += 7
            require(shift <= 35)
        } while ((byte and 0x80) != 0)
        if (shift < 32 && (byte and 0x40) != 0) {
            result = result or (0.inv() shl shift)
        }
        return result
    }

    private fun containsDataSegmentOpcodePrefix(bytes: ByteArray, start: Int, end: Int): Boolean {
        var i = start
        while (i + 1 < end) {
            val b0 = bytes[i].toInt() and 0xFF
            val b1 = bytes[i + 1].toInt() and 0xFF
            if (b0 == 0xFB && (b1 == 0x09 || b1 == 0x13)) return true
            if (b0 == 0xFC && (b1 == 0x08 || b1 == 0x09)) return true
            i++
        }
        return false
    }

    /**
     * Converts the module's `start` section (id `8`) into an exported function named [exportName]
     * (default `"_initialize"`). Returns [wasmBytes] unchanged if the module has no `start` section
     * or already exports [exportName].
     */
    fun convertStartToInitialize(wasmBytes: ByteArray, exportName: String = "_initialize"): ByteArray {
        if (wasmBytes.size < 8) return wasmBytes.copyOf()
        // Pass 1: locate `start` function index and verify `exportName` isn't already exported.
        var startFuncIndex: Int? = null
        var hasExportSection = false
        val scan = ByteReader(wasmBytes, 8)
        while (scan.hasRemaining()) {
            val sectionId = scan.readU8()
            val payloadSize = scan.readUleb32()
            val payloadEnd = scan.position + payloadSize
            when (sectionId) {
                7 -> {
                    hasExportSection = true
                    val count = scan.readUleb32()
                    repeat(count) {
                        val name = scan.readUtf8Name(payloadEnd)
                        scan.readU8()
                        scan.readUleb32()
                        if (name == exportName) return wasmBytes.copyOf()
                    }
                }
                8 -> startFuncIndex = scan.readUleb32()
            }
            scan.position = payloadEnd
        }
        val targetFuncIndex = startFuncIndex ?: return wasmBytes.copyOf()

        val newEntry = ByteArrayOutputStream(exportName.length + 8).apply {
            val nameBytes = exportName.encodeToByteArray()
            writeUleb32(nameBytes.size)
            write(nameBytes)
            write(0x00) // func export kind
            writeUleb32(targetFuncIndex)
        }.toByteArray()

        // Pass 2: rewrite export section (or insert it in canonical order before id > 7) and drop section 8.
        val output = ByteArrayOutputStream(wasmBytes.size + newEntry.size + 8)
        output.write(wasmBytes, 0, 8)
        var insertedExport = false
        val reader = ByteReader(wasmBytes, 8)
        while (reader.hasRemaining()) {
            val sectionStart = reader.position
            val sectionId = reader.readU8()
            val payloadSize = reader.readUleb32()
            val payloadStart = reader.position
            val payloadEnd = payloadStart + payloadSize

            if (!hasExportSection && !insertedExport && sectionId != 0 &&
                canonicalSectionOrder(sectionId) > canonicalSectionOrder(7)
            ) {
                writeExportSection(output, listOf(newEntry))
                insertedExport = true
            }

            when (sectionId) {
                7 -> {
                    val count = reader.readUleb32()
                    val existing = wasmBytes.copyOfRange(reader.position, payloadEnd)
                    val body = ByteArrayOutputStream(existing.size + newEntry.size + 4)
                    body.writeUleb32(count + 1)
                    body.write(existing)
                    body.write(newEntry)
                    val bytes = body.toByteArray()
                    output.write(7)
                    output.writeUleb32(bytes.size)
                    output.write(bytes)
                    insertedExport = true
                }
                8 -> Unit // drop start section
                else -> output.write(wasmBytes, sectionStart, payloadEnd - sectionStart)
            }
            reader.position = payloadEnd
        }
        if (!hasExportSection && !insertedExport) {
            writeExportSection(output, listOf(newEntry))
        }
        return output.toByteArray()
    }

    /**
     * Ensures the module exports a `() -> ()` function named [exportName] (default
     * `"_initialize"`). If an export with that name already exists, returns [wasmBytes] unchanged;
     * otherwise appends a minimal empty `() -> ()` function (reusing a top-level `() -> ()` type
     * when present, or appending one to the type section) and exports it.
     */
    fun ensureExportedEmptyFunction(wasmBytes: ByteArray, exportName: String = "_initialize"): ByteArray {
        if (wasmBytes.size < 8) return wasmBytes.copyOf()
        var totalDefinedTypes = 0
        var existingVoidVoidType: Int? = null
        var importedFuncCount = 0
        var definedFuncCount = 0
        var hasTypeSection = false
        var hasFuncSection = false
        var hasExportSection = false
        var hasCodeSection = false

        val scan = ByteReader(wasmBytes, 8)
        while (scan.hasRemaining()) {
            val sid = scan.readU8()
            val sz = scan.readUleb32()
            val payloadStart = scan.position
            val payloadEnd = payloadStart + sz
            when (sid) {
                1 -> {
                    hasTypeSection = true
                    val found = scanTypesForVoidVoid(wasmBytes, payloadStart, payloadEnd)
                    totalDefinedTypes = found.first
                    existingVoidVoidType = found.second
                }
                2 -> {
                    val count = scan.readUleb32()
                    repeat(count) {
                        if (scan.position >= payloadEnd) return@repeat
                        scan.skipName(payloadEnd)
                        scan.skipName(payloadEnd)
                        when (scan.readU8()) {
                            0x00 -> { importedFuncCount++; scan.readUleb32() }
                            0x01 -> { scan.skipRefType(); scan.skipLimits() }
                            0x02 -> scan.skipLimits()
                            0x03 -> { scan.skipValType(); scan.readU8() }
                            0x04 -> { scan.readU8(); scan.readUleb32() }
                            else -> scan.position = payloadEnd
                        }
                    }
                }
                3 -> {
                    hasFuncSection = true
                    definedFuncCount = scan.readUleb32()
                }
                7 -> {
                    hasExportSection = true
                    val count = scan.readUleb32()
                    repeat(count) {
                        val name = scan.readUtf8Name(payloadEnd)
                        scan.readU8()
                        scan.readUleb32()
                        if (name == exportName) return wasmBytes.copyOf()
                    }
                }
                10 -> hasCodeSection = true
            }
            scan.position = payloadEnd
        }

        val voidTypeIndex = existingVoidVoidType ?: totalDefinedTypes
        val needNewType = existingVoidVoidType == null
        val newFuncIndex = importedFuncCount + definedFuncCount
        val exportEntry = ByteArrayOutputStream(exportName.length + 8).apply {
            val nameBytes = exportName.encodeToByteArray()
            writeUleb32(nameBytes.size)
            write(nameBytes)
            write(0x00)
            writeUleb32(newFuncIndex)
        }.toByteArray()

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

        val reader = ByteReader(wasmBytes, 8)
        while (reader.hasRemaining()) {
            val sectionStart = reader.position
            val sid = reader.readU8()
            val sz = reader.readUleb32()
            val payloadEnd = reader.position + sz
            emitMissingBefore(sid)
            when (sid) {
                1 -> if (needNewType) {
                    val count = reader.readUleb32()
                    val existing = wasmBytes.copyOfRange(reader.position, payloadEnd)
                    val body = ByteArrayOutputStream(existing.size + 8).apply {
                        writeUleb32(count + 1)
                        write(existing)
                        write(0x60); write(0x00); write(0x00)
                    }.toByteArray()
                    output.write(1); output.writeUleb32(body.size); output.write(body)
                } else {
                    output.write(wasmBytes, sectionStart, payloadEnd - sectionStart)
                }
                3 -> {
                    val count = reader.readUleb32()
                    val existing = wasmBytes.copyOfRange(reader.position, payloadEnd)
                    val body = ByteArrayOutputStream(existing.size + 8).apply {
                        writeUleb32(count + 1)
                        write(existing)
                        writeUleb32(voidTypeIndex)
                    }.toByteArray()
                    output.write(3); output.writeUleb32(body.size); output.write(body)
                }
                7 -> {
                    val count = reader.readUleb32()
                    val existing = wasmBytes.copyOfRange(reader.position, payloadEnd)
                    val body = ByteArrayOutputStream(existing.size + exportEntry.size + 4).apply {
                        writeUleb32(count + 1)
                        write(existing)
                        write(exportEntry)
                    }.toByteArray()
                    output.write(7); output.writeUleb32(body.size); output.write(body)
                }
                10 -> {
                    val count = reader.readUleb32()
                    val existing = wasmBytes.copyOfRange(reader.position, payloadEnd)
                    val body = ByteArrayOutputStream(existing.size + 8).apply {
                        writeUleb32(count + 1)
                        write(existing)
                        write(0x02); write(0x00); write(0x0B)
                    }.toByteArray()
                    output.write(10); output.writeUleb32(body.size); output.write(body)
                }
                else -> output.write(wasmBytes, sectionStart, payloadEnd - sectionStart)
            }
            reader.position = payloadEnd
        }
        emitMissingBefore(Int.MAX_VALUE)
        return output.toByteArray()
    }

    private fun scanTypesForVoidVoid(bytes: ByteArray, start: Int, end: Int): Pair<Int, Int?> {
        val reader = ByteReader(bytes, start)
        var typeIndex = 0
        var voidVoid: Int? = null
        fun scanSubType(inRecGroup: Boolean) {
            val form = reader.readU8()
            val compForm = if (form == 0x50 || form == 0x4F) {
                repeat(reader.readUleb32()) { reader.readUleb32() }
                reader.readU8()
            } else {
                form
            }
            when (compForm) {
                0x60 -> {
                    val pCount = reader.readUleb32()
                    repeat(pCount) { reader.skipValType() }
                    val rCount = reader.readUleb32()
                    repeat(rCount) { reader.skipValType() }
                    if (!inRecGroup && form == 0x60 && pCount == 0 && rCount == 0 && voidVoid == null) {
                        voidVoid = typeIndex
                    }
                }
                0x5F -> {
                    repeat(reader.readUleb32()) {
                        reader.skipStorageType()
                        reader.readU8()
                    }
                }
                0x5E -> {
                    reader.skipStorageType()
                    reader.readU8()
                }
                0x5D -> reader.skipHeapType()
                else -> reader.position = end
            }
            typeIndex++
        }
        val count = reader.readUleb32()
        repeat(count) {
            if (reader.position >= end) return@repeat
            val peek = bytes[reader.position].toInt() and 0xFF
            if (peek == 0x4E) {
                reader.readU8()
                val recCount = reader.readUleb32()
                repeat(recCount) { if (reader.position < end) scanSubType(inRecGroup = true) }
            } else {
                scanSubType(inRecGroup = false)
            }
        }
        return typeIndex to voidVoid
    }

    /** WebAssembly binary spec section ordering (note `tag` 13 precedes `global` 6, `dataCount` 12 precedes `code` 10). */
    private fun canonicalSectionOrder(sectionId: Int): Int = when (sectionId) {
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

    private fun writeExportSection(output: ByteArrayOutputStream, entries: List<ByteArray>) {
        val body = ByteArrayOutputStream()
        body.writeUleb32(entries.size)
        for (entry in entries) body.write(entry)
        val bytes = body.toByteArray()
        output.write(7)
        output.writeUleb32(bytes.size)
        output.write(bytes)
    }

    private fun ByteArrayOutputStream.writeUleb32(rawValue: Int) {
        var remaining = rawValue
        do {
            var byte = remaining and 0x7F
            remaining = remaining ushr 7
            if (remaining != 0) byte = byte or 0x80
            write(byte)
        } while (remaining != 0)
    }
}
