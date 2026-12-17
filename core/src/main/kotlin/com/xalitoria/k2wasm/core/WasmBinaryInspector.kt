package com.xalitoria.k2wasm.core

import io.github.charlietap.chasm.embedding.module
import io.github.charlietap.chasm.embedding.shapes.ChasmResult
import io.github.charlietap.chasm.embedding.shapes.ExportDefinition
import io.github.charlietap.chasm.embedding.shapes.ImportDefinition
import io.github.charlietap.chasm.runtime.type.ExternalType
import io.github.charlietap.chasm.type.AddressType
import io.github.charlietap.chasm.type.FunctionType
import io.github.charlietap.chasm.type.NumberType
import io.github.charlietap.chasm.type.SharedStatus
import io.github.charlietap.chasm.type.ValueType
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.Deflater
import java.util.zip.GZIPOutputStream

enum class WasmEntityKind(val label: String) {
    FUNCTION("func"),
    TABLE("table"),
    MEMORY("memory"),
    GLOBAL("global"),
    TAG("tag"),
}

data class WasmImportInfo(
    val moduleName: String,
    val name: String,
    val kind: WasmEntityKind,
    val signature: String,
) {
    val qualifiedName: String get() = "$moduleName.$name"
}

data class WasmExportInfo(
    val name: String,
    val kind: WasmEntityKind,
    val signature: String,
)

data class WasmMemoryInfo(
    val index: Int,
    val minPages: Long,
    val maxPages: Long?,
    val isMemory64: Boolean,
    val isShared: Boolean,
)

data class WasmSectionInfo(
    val id: Int,
    val name: String,
    val payloadBytes: Int,
    val totalBytes: Int,
)

data class WasmFunctionSize(
    val functionIndex: Int,
    val name: String?,
    val bodyBytes: Int,
)

data class WasmTargetFeature(
    val prefix: Char, // '+' used, '-' disallowed, '=' required
    val name: String,
)

data class WasmModuleStats(
    val rawBytes: Int,
    val deflateBytes: Int,
    val gzipBytes: Int,
    val sha256Hex: String,
    val sections: List<WasmSectionInfo>,
    val customSections: List<WasmSectionInfo>,
    val imports: List<WasmImportInfo>,
    val exports: List<WasmExportInfo>,
    val memories: List<WasmMemoryInfo>,
    val definedFunctionCount: Int,
    val importedFunctionCount: Int,
    val tagCount: Int,
    val dataSegmentCount: Int,
    val hasStartSection: Boolean,
    val hasDataCountSection: Boolean,
    val hasGcTypes: Boolean,
    val hasContinuationTypes: Boolean,
    val targetFeatures: List<WasmTargetFeature>,
    val functionSizes: List<WasmFunctionSize>,
) {
    fun largestFunctions(limit: Int = 15): List<WasmFunctionSize> =
        functionSizes.sortedByDescending { it.bodyBytes }.take(limit)

    fun detectedFeatures(): Set<String> = buildSet {
        for (feature in targetFeatures) {
            if (feature.prefix == '+' || feature.prefix == '=') add(feature.name)
        }
        if (hasGcTypes) add("gc")
        if (tagCount > 0) add("exception-handling")
        if (hasContinuationTypes) add("stack-switching")
        if (hasDataCountSection) add("bulk-memory")
        if (memories.any { it.isMemory64 }) add("memory64")
        if (memories.any { it.isShared }) add("threads")
    }
}

/** Distinguishes core WebAssembly modules (version `1`, layer `0`) from Component Model binaries (version `13`, layer `1`). */
enum class WasmBinaryFormat {
    CORE_MODULE,
    COMPONENT,
}

/** Section-level summary of a WebAssembly Component Model binary (`\0asm\x0d\x00\x01\x00`). */
data class WasmComponentStats(
    val version: Int,
    val layer: Int,
    val rawBytes: Int,
    val deflateBytes: Int,
    val gzipBytes: Int,
    val sha256Hex: String,
    val sections: List<WasmSectionInfo>,
    val customSections: List<WasmSectionInfo>,
    val coreModuleCount: Int,
    val coreInstanceCount: Int,
    val componentCount: Int,
)

/**
 * Pure-Kotlin WebAssembly 3.0 binary inspector combining exact byte-level section/function parsing
 * with Chasm 2.5.0's typed import/export decoding (avoiding heuristic opcode guessing).
 */
object WasmBinaryInspector {
    private val WASM_MAGIC: ByteArray = byteArrayOf(0x00, 0x61, 0x73, 0x6D)
    const val CORE_MODULE_VERSION: Int = 1
    const val COMPONENT_VERSION: Int = 0x0D
    const val COMPONENT_LAYER: Int = 1

    fun parseSymbolMap(file: File): Map<Int, String> {
        if (!file.isFile) return emptyMap()
        val result = LinkedHashMap<Int, String>()
        file.forEachLine { line ->
            val colon = line.indexOf(':')
            if (colon <= 0 || colon >= line.lastIndex) return@forEachLine
            val index = line.substring(0, colon).trim().toIntOrNull() ?: return@forEachLine
            val name = line.substring(colon + 1).trim()
            if (name.isNotEmpty()) result[index] = name
        }
        return result
    }

    /** Reads the 8-byte `\0asm` header and classifies [wasmBytes] as a core module or a WebAssembly Component. */
    fun detectFormat(wasmBytes: ByteArray): WasmBinaryFormat {
        val versionWord = readHeaderVersionWord(wasmBytes)
        val version = versionWord and 0xFFFF
        val layer = (versionWord ushr 16) and 0xFFFF
        return when {
            layer == 0 && version == CORE_MODULE_VERSION -> WasmBinaryFormat.CORE_MODULE
            layer == COMPONENT_LAYER && version == COMPONENT_VERSION -> WasmBinaryFormat.COMPONENT
            else -> throw IllegalArgumentException("Unsupported Wasm binary version $versionWord (expected 1)")
        }
    }

    private fun readHeaderVersionWord(wasmBytes: ByteArray): Int {
        require(wasmBytes.size >= 8) { "Wasm binary too short (${wasmBytes.size} bytes)" }
        for (i in 0 until 4) {
            require(wasmBytes[i] == WASM_MAGIC[i]) { "Invalid Wasm magic header (expected \\0asm)" }
        }
        return (wasmBytes[4].toInt() and 0xFF) or
            ((wasmBytes[5].toInt() and 0xFF) shl 8) or
            ((wasmBytes[6].toInt() and 0xFF) shl 16) or
            ((wasmBytes[7].toInt() and 0xFF) shl 24)
    }

    /** Inspects section framing and sizes of a WebAssembly Component Model binary without external tools. */
    fun inspectComponent(componentBytes: ByteArray): WasmComponentStats {
        val format = detectFormat(componentBytes)
        require(format == WasmBinaryFormat.COMPONENT) {
            "Expected a WebAssembly Component (version 0x0001000d, layer 1), but got a core Wasm module (version 1)."
        }
        val sections = mutableListOf<WasmSectionInfo>()
        val customSections = mutableListOf<WasmSectionInfo>()
        var coreModuleCount = 0
        var coreInstanceCount = 0
        var componentCount = 0
        val reader = ByteReader(componentBytes, 8)
        while (reader.hasRemaining()) {
            val sectionStart = reader.position
            val sectionId = reader.readU8()
            val payloadSize = reader.readUleb32()
            val payloadStart = reader.position
            val payloadEnd = payloadStart + payloadSize
            require(payloadEnd <= componentBytes.size) {
                "Truncated Wasm component section id=$sectionId (needs $payloadSize bytes at $payloadStart, file size ${componentBytes.size})"
            }
            val totalSize = payloadEnd - sectionStart
            if (sectionId == 0) {
                val customName = reader.readUtf8Name(payloadEnd)
                val info = WasmSectionInfo(0, "custom:$customName", payloadSize, totalSize)
                sections.add(info)
                customSections.add(info)
            } else {
                when (sectionId) {
                    1 -> coreModuleCount++
                    2 -> coreInstanceCount++
                    4 -> componentCount++
                }
                sections.add(WasmSectionInfo(sectionId, componentSectionName(sectionId), payloadSize, totalSize))
            }
            reader.position = payloadEnd
        }
        return WasmComponentStats(
            version = COMPONENT_VERSION,
            layer = COMPONENT_LAYER,
            rawBytes = componentBytes.size,
            deflateBytes = deflateSize(componentBytes),
            gzipBytes = gzipSize(componentBytes),
            sha256Hex = sha256Hex(componentBytes),
            sections = sections,
            customSections = customSections,
            coreModuleCount = coreModuleCount,
            coreInstanceCount = coreInstanceCount,
            componentCount = componentCount,
        )
    }

    fun inspect(wasmBytes: ByteArray, symbolMap: Map<Int, String> = emptyMap()): WasmModuleStats {
        val format = detectFormat(wasmBytes)
        require(format == WasmBinaryFormat.CORE_MODULE) {
            "Binary is a WebAssembly Component (version 0x0001000d, layer 1), not a core Wasm module (version 1). " +
                "Use inspectComponent() for components, or inspect/verify the core module before componentization."
        }

        val sections = mutableListOf<WasmSectionInfo>()
        val customSections = mutableListOf<WasmSectionInfo>()
        val functionNames = mutableMapOf<Int, String>()
        val exportedFuncNames = mutableMapOf<Int, String>()
        val targetFeatures = mutableListOf<WasmTargetFeature>()
        var importedFunctionCount = 0
        var definedFunctionCount = 0
        var tagCount = 0
        var dataSegmentCount = 0
        var hasStartSection = false
        var hasDataCountSection = false
        var hasGcTypes = false
        var hasContinuationTypes = false
        val rawMemories = mutableListOf<WasmMemoryInfo>()
        val rawBodySizes = mutableListOf<Int>()

        val reader = ByteReader(wasmBytes, 8)
        while (reader.hasRemaining()) {
            val sectionStart = reader.position
            val sectionId = reader.readU8()
            val payloadSize = reader.readUleb32()
            val payloadStart = reader.position
            val payloadEnd = payloadStart + payloadSize
            require(payloadEnd <= wasmBytes.size) {
                "Truncated Wasm section id=$sectionId (needs $payloadSize bytes at $payloadStart, file size ${wasmBytes.size})"
            }
            val totalSize = payloadEnd - sectionStart

            if (sectionId == 0) {
                val customName = reader.readUtf8Name(payloadEnd)
                val info = WasmSectionInfo(
                    id = 0,
                    name = "custom:$customName",
                    payloadBytes = payloadSize,
                    totalBytes = totalSize,
                )
                sections.add(info)
                customSections.add(info)
                when (customName) {
                    "name" -> parseNameSection(wasmBytes, reader.position, payloadEnd, functionNames)
                    "target_features" -> parseTargetFeatures(wasmBytes, reader.position, payloadEnd, targetFeatures)
                }
            } else {
                sections.add(
                    WasmSectionInfo(
                        id = sectionId,
                        name = standardSectionName(sectionId),
                        payloadBytes = payloadSize,
                        totalBytes = totalSize,
                    ),
                )
                when (sectionId) {
                    1 -> {
                        val flags = inspectTypeSection(wasmBytes, payloadStart, payloadEnd)
                        hasGcTypes = hasGcTypes || flags.hasGc
                        hasContinuationTypes = hasContinuationTypes || flags.hasContinuation
                    }
                    2 -> {
                        val importCounts = countImportsAndTags(wasmBytes, payloadStart, payloadEnd)
                        importedFunctionCount += importCounts.functions
                        tagCount += importCounts.tags
                    }
                    3 -> definedFunctionCount = reader.readUleb32()
                    5 -> parseMemorySection(wasmBytes, payloadStart, payloadEnd, rawMemories)
                    7 -> parseExportedFuncNames(wasmBytes, payloadStart, payloadEnd, exportedFuncNames)
                    8 -> hasStartSection = true
                    10 -> parseCodeSectionSizes(wasmBytes, payloadStart, payloadEnd, rawBodySizes)
                    11 -> dataSegmentCount = reader.readUleb32()
                    12 -> hasDataCountSection = true
                    13 -> tagCount += reader.readUleb32()
                }
            }
            reader.position = payloadEnd
        }

        // Decode typed imports/exports via Chasm 2.5.0 for accurate Wasm 3.0 signatures.
        val (imports, exports) = when (val decoded = module(wasmBytes)) {
            is ChasmResult.Success -> {
                val mod = decoded.result
                mod.imports.map(::toImportInfo) to mod.exports.map(::toExportInfo)
            }
            is ChasmResult.Error -> emptyList<WasmImportInfo>() to emptyList()
        }

        val functionSizes = rawBodySizes.mapIndexed { localIndex, bodyBytes ->
            val funcIndex = importedFunctionCount + localIndex
            val resolvedName = functionNames[funcIndex]
                ?: symbolMap[funcIndex]?.takeUnless { it.all(Char::isDigit) }
                ?: exportedFuncNames[funcIndex]?.let { "export:$it" }
            WasmFunctionSize(
                functionIndex = funcIndex,
                name = resolvedName,
                bodyBytes = bodyBytes,
            )
        }

        return WasmModuleStats(
            rawBytes = wasmBytes.size,
            deflateBytes = deflateSize(wasmBytes),
            gzipBytes = gzipSize(wasmBytes),
            sha256Hex = sha256Hex(wasmBytes),
            sections = sections,
            customSections = customSections,
            imports = imports,
            exports = exports,
            memories = rawMemories,
            definedFunctionCount = definedFunctionCount,
            importedFunctionCount = importedFunctionCount,
            tagCount = tagCount,
            dataSegmentCount = dataSegmentCount,
            hasStartSection = hasStartSection,
            hasDataCountSection = hasDataCountSection,
            hasGcTypes = hasGcTypes,
            hasContinuationTypes = hasContinuationTypes,
            targetFeatures = targetFeatures,
            functionSizes = functionSizes,
        )
    }

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val chars = CharArray(digest.size * 2)
        val hex = "0123456789abcdef"
        for (i in digest.indices) {
            val value = digest[i].toInt() and 0xFF
            chars[i * 2] = hex[value ushr 4]
            chars[i * 2 + 1] = hex[value and 0x0F]
        }
        return String(chars)
    }

    private fun deflateSize(bytes: ByteArray): Int {
        val deflater = Deflater(Deflater.BEST_COMPRESSION, /* nowrap = */ true)
        val buffer = ByteArray(8192)
        var total = 0
        try {
            deflater.setInput(bytes)
            deflater.finish()
            while (!deflater.finished()) {
                total += deflater.deflate(buffer)
            }
        } finally {
            deflater.end()
        }
        return total
    }

    private fun gzipSize(bytes: ByteArray): Int {
        val out = ByteArrayOutputStream(bytes.size / 2 + 64)
        GZIPOutputStream(out).use { it.write(bytes) }
        return out.size()
    }

    private fun standardSectionName(id: Int): String = when (id) {
        1 -> "type"
        2 -> "import"
        3 -> "function"
        4 -> "table"
        5 -> "memory"
        6 -> "global"
        7 -> "export"
        8 -> "start"
        9 -> "element"
        10 -> "code"
        11 -> "data"
        12 -> "dataCount"
        13 -> "tag"
        else -> "section#$id"
    }

    private fun componentSectionName(id: Int): String = when (id) {
        1 -> "core:module"
        2 -> "core:instance"
        3 -> "core:type"
        4 -> "component"
        5 -> "instance"
        6 -> "alias"
        7 -> "type"
        8 -> "canon"
        9 -> "start"
        10 -> "import"
        11 -> "export"
        12 -> "value"
        else -> "section#$id"
    }

    private fun parseNameSection(bytes: ByteArray, start: Int, end: Int, out: MutableMap<Int, String>) {
        val reader = ByteReader(bytes, start)
        try {
            while (reader.position < end) {
                val subsectionId = reader.readU8()
                val subsectionSize = reader.readUleb32()
                val subEnd = (reader.position + subsectionSize).coerceAtMost(end)
                if (subsectionId == 1) {
                    val count = reader.readUleb32()
                    repeat(count) {
                        if (reader.position >= subEnd) return@repeat
                        val funcIndex = reader.readUleb32()
                        val funcName = reader.readUtf8Name(subEnd)
                        out[funcIndex] = funcName
                    }
                }
                reader.position = subEnd
            }
        } catch (_: RuntimeException) {
            // Malformed custom name sections are non-fatal; keep names parsed so far.
        }
    }

    private fun parseTargetFeatures(bytes: ByteArray, start: Int, end: Int, out: MutableList<WasmTargetFeature>) {
        val reader = ByteReader(bytes, start)
        try {
            val count = reader.readUleb32()
            repeat(count) {
                if (reader.position >= end) return@repeat
                val prefix = reader.readU8().toChar()
                val name = reader.readUtf8Name(end)
                out.add(WasmTargetFeature(prefix = prefix, name = name))
            }
        } catch (_: RuntimeException) {
            // Non-fatal custom section parse.
        }
    }

    private data class TypeFlags(val hasGc: Boolean, val hasContinuation: Boolean)

    private fun inspectTypeSection(bytes: ByteArray, start: Int, end: Int): TypeFlags {
        val reader = ByteReader(bytes, start)
        var hasGc = false
        var hasCont = false
        fun scanSubType() {
            val form = reader.readU8()
            val compForm = if (form == 0x50 || form == 0x4F) {
                hasGc = true
                val superCount = reader.readUleb32()
                repeat(superCount) { reader.readUleb32() }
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
                }
                0x5F -> {
                    hasGc = true
                    val fieldCount = reader.readUleb32()
                    repeat(fieldCount) {
                        reader.skipStorageType()
                        reader.readU8() // mutability
                    }
                }
                0x5E -> {
                    hasGc = true
                    reader.skipStorageType()
                    reader.readU8() // mutability
                }
                0x5D -> {
                    hasCont = true
                    reader.skipHeapType()
                }
                else -> reader.position = end
            }
        }
        try {
            val count = reader.readUleb32()
            repeat(count) {
                if (reader.position >= end) return@repeat
                val peek = bytes[reader.position].toInt() and 0xFF
                if (peek == 0x4E) {
                    hasGc = true
                    reader.readU8()
                    val recCount = reader.readUleb32()
                    repeat(recCount) {
                        if (reader.position < end) scanSubType()
                    }
                } else {
                    scanSubType()
                }
            }
        } catch (_: RuntimeException) {
            // Non-fatal: Chasm validates the full type section separately.
        }
        return TypeFlags(hasGc = hasGc, hasContinuation = hasCont)
    }

    private data class ImportCounts(val functions: Int, val tags: Int)

    private fun countImportsAndTags(bytes: ByteArray, start: Int, end: Int): ImportCounts {
        val reader = ByteReader(bytes, start)
        var functions = 0
        var tags = 0
        try {
            val count = reader.readUleb32()
            repeat(count) {
                if (reader.position >= end) return@repeat
                reader.skipName(end)
                reader.skipName(end)
                when (reader.readU8()) {
                    0x00 -> {
                        functions++
                        reader.readUleb32()
                    }
                    0x01 -> {
                        reader.skipRefType()
                        reader.skipLimits()
                    }
                    0x02 -> reader.skipLimits()
                    0x03 -> {
                        reader.skipValType()
                        reader.readU8()
                    }
                    0x04 -> {
                        tags++
                        reader.readU8() // attribute
                        reader.readUleb32() // type index
                    }
                    else -> reader.position = end
                }
            }
        } catch (_: RuntimeException) {
            // Chasm provides full validated imports.
        }
        return ImportCounts(functions = functions, tags = tags)
    }

    private fun parseMemorySection(bytes: ByteArray, start: Int, end: Int, out: MutableList<WasmMemoryInfo>) {
        val reader = ByteReader(bytes, start)
        try {
            val count = reader.readUleb32()
            repeat(count) { index ->
                if (reader.position >= end) return@repeat
                val flags = reader.readU8()
                val hasMax = (flags and 0x01) != 0
                val isShared = (flags and 0x02) != 0
                val isMemory64 = (flags and 0x04) != 0
                val hasCustomPageSize = (flags and 0x08) != 0
                val minPages = reader.readUleb64()
                val maxPages = if (hasMax) reader.readUleb64() else null
                if (hasCustomPageSize) reader.readUleb32()
                out.add(
                    WasmMemoryInfo(
                        index = index,
                        minPages = minPages,
                        maxPages = maxPages,
                        isMemory64 = isMemory64,
                        isShared = isShared,
                    ),
                )
            }
        } catch (_: RuntimeException) {
            // Non-fatal.
        }
    }

    private fun parseExportedFuncNames(bytes: ByteArray, start: Int, end: Int, out: MutableMap<Int, String>) {
        val reader = ByteReader(bytes, start)
        try {
            val count = reader.readUleb32()
            repeat(count) {
                if (reader.position >= end) return@repeat
                val name = reader.readUtf8Name(end)
                val kind = reader.readU8()
                val index = reader.readUleb32()
                if (kind == 0x00) out.putIfAbsent(index, name)
            }
        } catch (_: RuntimeException) {
            // Non-fatal; Chasm decodes exports separately.
        }
    }

    private fun parseCodeSectionSizes(bytes: ByteArray, start: Int, end: Int, out: MutableList<Int>) {
        val reader = ByteReader(bytes, start)
        val count = reader.readUleb32()
        repeat(count) {
            if (reader.position >= end) return@repeat
            val bodySize = reader.readUleb32()
            out.add(bodySize)
            reader.position = (reader.position + bodySize).coerceAtMost(end)
        }
    }

    private fun toImportInfo(definition: ImportDefinition): WasmImportInfo = WasmImportInfo(
        moduleName = definition.moduleName,
        name = definition.entityName,
        kind = definition.type.toKind(),
        signature = definition.type.format(),
    )

    private fun toExportInfo(definition: ExportDefinition): WasmExportInfo = WasmExportInfo(
        name = definition.name,
        kind = definition.type.toKind(),
        signature = definition.type.format(),
    )

    private fun ExternalType.toKind(): WasmEntityKind = when (this) {
        is ExternalType.Function -> WasmEntityKind.FUNCTION
        is ExternalType.Table -> WasmEntityKind.TABLE
        is ExternalType.Memory -> WasmEntityKind.MEMORY
        is ExternalType.Global -> WasmEntityKind.GLOBAL
        is ExternalType.Tag -> WasmEntityKind.TAG
    }

    private fun ExternalType.format(): String = when (this) {
        is ExternalType.Function -> functionType.format()
        is ExternalType.Memory -> {
            val addr = if (memoryType.addressType == AddressType.I64) "i64" else "i32"
            val shared = if (memoryType.shared == SharedStatus.Shared) " shared" else ""
            val max = memoryType.limits.max?.let { " $it" } ?: ""
            "memory($addr ${memoryType.limits.min}$max$shared)"
        }
        is ExternalType.Table -> "table(${tableType.limits.min})"
        is ExternalType.Global -> "global(${globalType.valueType.format()})"
        is ExternalType.Tag -> "tag(${tagType.functionType.format()})"
    }

    internal fun formatFunctionType(type: FunctionType): String = type.format()

    private fun FunctionType.format(): String {
        val paramsText = params.types.joinToString(", ") { it.format() }
        val resultsText = when (results.types.size) {
            0 -> "()"
            1 -> results.types[0].format()
            else -> results.types.joinToString(", ", "(", ")") { it.format() }
        }
        return "($paramsText) -> $resultsText"
    }

    private fun ValueType.format(): String = when (this) {
        is ValueType.Number -> when (numberType) {
            NumberType.I32 -> "i32"
            NumberType.I64 -> "i64"
            NumberType.F32 -> "f32"
            NumberType.F64 -> "f64"
        }
        is ValueType.Vector -> "v128"
        is ValueType.Reference -> "ref"
        is ValueType.Bottom -> "bot"
    }
}

internal class ByteReader(
    private val bytes: ByteArray,
    var position: Int = 0,
) {
    fun hasRemaining(): Boolean = position < bytes.size

    fun readU8(): Int = bytes[position++].toInt() and 0xFF

    fun readUleb32(): Int {
        var result = 0
        var shift = 0
        while (true) {
            val byte = readU8()
            result = result or ((byte and 0x7F) shl shift)
            if ((byte and 0x80) == 0) return result
            shift += 7
            require(shift <= 35) { "Invalid ULEB128-32" }
        }
    }

    fun readUleb64(): Long {
        var result = 0L
        var shift = 0
        while (true) {
            val byte = readU8().toLong()
            result = result or ((byte and 0x7FL) shl shift)
            if ((byte and 0x80L) == 0L) return result
            shift += 7
            require(shift <= 70) { "Invalid ULEB128-64" }
        }
    }

    fun skipSleb33() {
        var shift = 0
        while (true) {
            val byte = readU8()
            if ((byte and 0x80) == 0) return
            shift += 7
            require(shift <= 42) { "Invalid SLEB128-33" }
        }
    }

    fun readUtf8Name(limit: Int): String {
        val len = readUleb32()
        require(position + len <= limit) { "Truncated UTF-8 name" }
        val text = String(bytes, position, len, Charsets.UTF_8)
        position += len
        return text
    }

    fun skipName(limit: Int) {
        val len = readUleb32()
        position = (position + len).coerceAtMost(limit)
    }

    fun skipHeapType() {
        skipSleb33()
    }

    fun skipRefType() {
        val tag = readU8()
        if (tag == 0x63 || tag == 0x64) {
            skipHeapType()
        }
    }

    fun skipValType() {
        val tag = readU8()
        if (tag == 0x63 || tag == 0x64) {
            skipHeapType()
        }
    }

    fun skipStorageType() {
        val tag = readU8()
        if (tag == 0x63 || tag == 0x64) {
            skipHeapType()
        }
    }

    fun skipLimits() {
        val flags = readU8()
        readUleb64()
        if ((flags and 0x01) != 0) readUleb64()
        if ((flags and 0x08) != 0) readUleb32()
    }
}
