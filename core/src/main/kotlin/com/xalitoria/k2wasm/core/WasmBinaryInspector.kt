package com.xalitoria.k2wasm.core

import io.github.charlietap.chasm.embedding.module
import io.github.charlietap.chasm.embedding.shapes.ChasmResult
import io.github.charlietap.chasm.embedding.shapes.ExportDefinition
import io.github.charlietap.chasm.embedding.shapes.ImportDefinition
import io.github.charlietap.chasm.runtime.type.ExternalType
import io.github.charlietap.chasm.type.AbstractHeapType
import io.github.charlietap.chasm.type.AddressType
import io.github.charlietap.chasm.type.ConcreteHeapType
import io.github.charlietap.chasm.type.FunctionType
import io.github.charlietap.chasm.type.HeapType
import io.github.charlietap.chasm.type.Mutability
import io.github.charlietap.chasm.type.NumberType
import io.github.charlietap.chasm.type.ReferenceType
import io.github.charlietap.chasm.type.SharedStatus
import io.github.charlietap.chasm.type.ValueType
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.Deflater
import java.util.zip.GZIPOutputStream

public enum class WasmEntityKind(public val label: String) {
    FUNCTION("func"),
    TABLE("table"),
    MEMORY("memory"),
    GLOBAL("global"),
    TAG("tag"),
    ;

    public companion object {
        /** Parses a kind label or enum name (accepting `"*"` or `"any"` as `null` / wildcard). */
        public fun parseOrWildcard(raw: String): WasmEntityKind? = when (raw.trim().lowercase()) {
            "*", "any" -> null
            "func", "function" -> FUNCTION
            "table" -> TABLE
            "mem", "memory" -> MEMORY
            "global" -> GLOBAL
            "tag" -> TAG
            else -> throw IllegalArgumentException(
                "Unknown Wasm entity kind '$raw' (expected: func | table | memory | global | tag | *).",
            )
        }
    }
}

public data class WasmImportInfo(
    val moduleName: String,
    val name: String,
    val kind: WasmEntityKind,
    val signature: String,
) {
    val qualifiedName: String get() = "$moduleName.$name"
}

public data class WasmExportInfo(
    val name: String,
    val kind: WasmEntityKind,
    val signature: String,
)

public data class WasmMemoryInfo(
    val index: Int,
    val minPages: Long,
    val maxPages: Long?,
    val isMemory64: Boolean,
    val isShared: Boolean,
    val imported: Boolean = false,
)

public data class WasmSectionInfo(
    val id: Int,
    val name: String,
    val payloadBytes: Int,
    val totalBytes: Int,
)

public data class WasmFunctionSize(
    val functionIndex: Int,
    val name: String?,
    val bodyBytes: Int,
)

public data class WasmTargetFeature(
    val prefix: Char, // '+' used, '-' disallowed, '=' required
    val name: String,
)

public data class WasmModuleStats(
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
    /** Proposal features observed directly from types, globals, locals, and instruction opcodes. */
    val codeFeatures: Set<String> = emptySet(),
    /** Non-null when Chasm 2.5.0 could not decode the module (raw section-level imports/exports are still populated). */
    val decodeError: String? = null,
    /** `true` if any function body or global initializer contained an unrecognized opcode stopping local feature scan. */
    val hasUnknownOpcodes: Boolean = false,
) {
    public fun largestFunctions(limit: Int = 15): List<WasmFunctionSize> =
        functionSizes.sortedByDescending { it.bodyBytes }.take(limit)

    /**
     * Returns canonical detected WebAssembly feature names combining `target_features` custom
     * sections (normalized via [WasmFeatureNames.normalize]), structural metadata (types, tags,
     * dataCount, imported and defined memories), and opcode-level scanning ([codeFeatures]).
     */
    public fun detectedFeatures(): Set<String> = buildSet {
        for (feature in targetFeatures) {
            if (feature.prefix == '+' || feature.prefix == '=') {
                add(WasmFeatureNames.normalize(feature.name))
            }
        }
        for (feature in codeFeatures) {
            add(WasmFeatureNames.normalize(feature))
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
public enum class WasmBinaryFormat {
    CORE_MODULE,
    COMPONENT,
}

/** Section-level summary of a WebAssembly Component Model binary (`\0asm\x0d\x00\x01\x00`). */
public data class WasmComponentStats(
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
 * Pure-Kotlin WebAssembly 3.0 binary inspector combining strictly bounds-checked section, type,
 * import/export, and opcode-level feature scanning with Chasm 2.5.0 typed import/export decoding.
 *
 * If Chasm fails to decode a binary (for example, a module using an unsupported proposal or invalid
 * syntax), [WasmModuleStats.decodeError] is populated and pure-Kotlin section-level imports and
 * exports remain available so downstream contracts never fail open.
 */
public object WasmBinaryInspector {
    public const val CORE_MODULE_VERSION: Int = WasmSectionScanner.CORE_MODULE_VERSION
    public const val COMPONENT_VERSION: Int = WasmSectionScanner.COMPONENT_VERSION
    public const val COMPONENT_LAYER: Int = WasmSectionScanner.COMPONENT_LAYER

    public fun parseSymbolMap(file: File): Map<Int, String> {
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
    public fun detectFormat(wasmBytes: ByteArray): WasmBinaryFormat = WasmSectionScanner.detectFormat(wasmBytes)

    /** Inspects section framing and sizes of a WebAssembly Component Model binary without external tools. */
    public fun inspectComponent(componentBytes: ByteArray): WasmComponentStats {
        val sections = mutableListOf<WasmSectionInfo>()
        val customSections = mutableListOf<WasmSectionInfo>()
        var coreModuleCount = 0
        var coreInstanceCount = 0
        var componentCount = 0
        WasmSectionScanner.forEachSection(componentBytes, WasmBinaryFormat.COMPONENT) { section ->
            if (section.id == 0) {
                val info = WasmSectionInfo(0, "custom:${section.customName.orEmpty()}", section.payloadSize, section.totalSize)
                sections.add(info)
                customSections.add(info)
            } else {
                when (section.id) {
                    1 -> coreModuleCount++
                    2 -> coreInstanceCount++
                    4 -> componentCount++
                }
                sections.add(WasmSectionInfo(section.id, componentSectionName(section.id), section.payloadSize, section.totalSize))
            }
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

    public fun inspect(wasmBytes: ByteArray, symbolMap: Map<Int, String> = emptyMap()): WasmModuleStats {
        val sections = mutableListOf<WasmSectionInfo>()
        val customSections = mutableListOf<WasmSectionInfo>()
        val functionNames = mutableMapOf<Int, String>()
        val exportedFuncNames = mutableMapOf<Int, String>()
        val targetFeatures = mutableListOf<WasmTargetFeature>()
        val codeFeatures = LinkedHashSet<String>()
        var funcTypeSignatures: Map<Int, String> = emptyMap()
        var simdAggregateTypes: Set<Int> = emptySet()
        val rawImports = mutableListOf<WasmImportInfo>()
        val allFuncSignatures = mutableListOf<String>()
        val allTableSignatures = mutableListOf<String>()
        val allGlobalSignatures = mutableListOf<String>()
        val allGlobalMutable = mutableListOf<Boolean>()
        val allTagSignatures = mutableListOf<String>()
        val rawExports = mutableListOf<WasmExportInfo>()
        var importedFunctionCount = 0
        var definedFunctionCount = 0
        var tagCount = 0
        var dataSegmentCount = 0
        var hasStartSection = false
        var hasDataCountSection = false
        var hasGcTypes = false
        var hasContinuationTypes = false
        var hasUnknownOpcodes = false
        var structuralError: String? = null
        val allMemories = mutableListOf<WasmMemoryInfo>()
        val rawBodySizes = mutableListOf<Int>()

        WasmSectionScanner.validateCoreModuleFraming(wasmBytes)
        WasmSectionScanner.forEachSection(wasmBytes, WasmBinaryFormat.CORE_MODULE) { section ->
            if (section.id == 0) {
                val customName = section.customName.orEmpty()
                val info = WasmSectionInfo(0, "custom:$customName", section.payloadSize, section.totalSize)
                sections.add(info)
                customSections.add(info)
                when (customName) {
                    "name" -> parseNameSection(wasmBytes, section.customPayloadStart, section.payloadEnd, functionNames)
                    "target_features" -> parseTargetFeatures(wasmBytes, section.customPayloadStart, section.payloadEnd, targetFeatures)
                }
            } else {
                sections.add(
                    WasmSectionInfo(
                        id = section.id,
                        name = standardSectionName(section.id),
                        payloadBytes = section.payloadSize,
                        totalBytes = section.totalSize,
                    ),
                )
                val reader = ByteReader(wasmBytes, section.payloadStart, section.payloadEnd)
                when (section.id) {
                    1 -> {
                        val typeInfo = WasmSectionScanner.scanTypeSection(
                            wasmBytes,
                            section.payloadStart,
                            section.payloadEnd,
                            strictUnknown = false,
                        )
                        hasGcTypes = hasGcTypes || typeInfo.hasGc
                        hasContinuationTypes = hasContinuationTypes || typeInfo.hasContinuation
                        if (typeInfo.hasSimd) codeFeatures.add("simd")
                        codeFeatures.addAll(typeInfo.detectedFeatures)
                        funcTypeSignatures = typeInfo.functionSignatures
                        simdAggregateTypes = typeInfo.simdAggregateTypes
                        if (typeInfo.incomplete && structuralError == null) {
                            structuralError = "Type section contains an unrecognized type form"
                        }
                    }
                    2 -> {
                        val impInfo = try {
                            WasmSectionScanner.scanImportSection(
                                wasmBytes,
                                section.payloadStart,
                                section.payloadEnd,
                                funcTypeSignatures = funcTypeSignatures,
                                strict = false,
                                simdAggregateTypes = simdAggregateTypes,
                            )
                        } catch (e: MalformedWasmException) {
                            if (structuralError == null) structuralError = e.message
                            null
                        }
                        if (impInfo != null) {
                            rawImports.addAll(impInfo.imports)
                            importedFunctionCount += impInfo.functionCount
                            tagCount += impInfo.tagCount
                            allMemories.addAll(impInfo.importedMemories)
                            allFuncSignatures.addAll(impInfo.importedFuncSignatures)
                            allTableSignatures.addAll(impInfo.importedTableSignatures)
                            allGlobalSignatures.addAll(impInfo.importedGlobalSignatures)
                            allGlobalMutable.addAll(impInfo.importedGlobalMutable)
                            allTagSignatures.addAll(impInfo.importedTagSignatures)
                            if (impInfo.hasSimd) codeFeatures.add("simd")
                            codeFeatures.addAll(impInfo.detectedFeatures)
                        }
                    }
                    3 -> {
                        val typeIndices = WasmSectionScanner.scanFunctionSection(wasmBytes, section.payloadStart, section.payloadEnd)
                        definedFunctionCount = typeIndices.size
                        for (idx in typeIndices) {
                            allFuncSignatures.add(funcTypeSignatures[idx] ?: "type#$idx")
                        }
                    }
                    4 -> {
                        try {
                            allTableSignatures.addAll(
                                WasmSectionScanner.scanTableSection(
                                    wasmBytes,
                                    section.payloadStart,
                                    section.payloadEnd,
                                    features = codeFeatures,
                                    simdAggregateTypes = simdAggregateTypes,
                                    onUnknownOpcode = { hasUnknownOpcodes = true },
                                ),
                            )
                        } catch (e: MalformedWasmException) {
                            if (structuralError == null) structuralError = e.message
                        }
                    }
                    5 -> {
                        allMemories.addAll(
                            WasmSectionScanner.scanMemorySection(
                                wasmBytes,
                                section.payloadStart,
                                section.payloadEnd,
                                startIndex = allMemories.size,
                            ),
                        )
                    }
                    6 -> {
                        try {
                            allGlobalSignatures.addAll(
                                WasmSectionScanner.scanGlobalSection(
                                    wasmBytes,
                                    section.payloadStart,
                                    section.payloadEnd,
                                    features = codeFeatures,
                                    simdAggregateTypes = simdAggregateTypes,
                                    outMutable = allGlobalMutable,
                                    onUnknownOpcode = { hasUnknownOpcodes = true },
                                ),
                            )
                        } catch (e: MalformedWasmException) {
                            if (structuralError == null) structuralError = e.message
                        }
                    }
                    7 -> {
                        parseExportSection(
                            bytes = wasmBytes,
                            start = section.payloadStart,
                            end = section.payloadEnd,
                            exportedFuncNames = exportedFuncNames,
                            outExports = rawExports,
                            resolveSignature = { kind, index ->
                                if (kind == WasmEntityKind.GLOBAL && allGlobalMutable.getOrNull(index) == true) {
                                    codeFeatures.add("mutable-globals")
                                }
                                when (kind) {
                                    WasmEntityKind.FUNCTION -> allFuncSignatures.getOrNull(index) ?: "func#$index"
                                    WasmEntityKind.TABLE -> allTableSignatures.getOrNull(index) ?: "table#$index"
                                    WasmEntityKind.MEMORY -> allMemories.getOrNull(index)?.let { mem ->
                                        WasmSectionScanner.formatMemorySignature(
                                            ParsedLimits(mem.minPages, mem.maxPages, mem.isMemory64, mem.isShared, false),
                                        )
                                    } ?: "memory#$index"
                                    WasmEntityKind.GLOBAL -> allGlobalSignatures.getOrNull(index) ?: "global#$index"
                                    WasmEntityKind.TAG -> allTagSignatures.getOrNull(index) ?: "tag#$index"
                                }
                            },
                        )
                    }
                    8 -> {
                        reader.readUleb32NonNegative("start function index")
                        hasStartSection = true
                    }
                    9 -> {
                        try {
                            WasmSectionScanner.scanElementSection(
                                wasmBytes,
                                section.payloadStart,
                                section.payloadEnd,
                                features = codeFeatures,
                                strict = false,
                                simdAggregateTypes = simdAggregateTypes,
                                onUnknownOpcode = { hasUnknownOpcodes = true },
                            )
                        } catch (e: MalformedWasmException) {
                            if (structuralError == null) structuralError = e.message
                        }
                    }
                    10 -> {
                        val codeInfo = WasmSectionScanner.scanCodeSection(
                            wasmBytes,
                            section.payloadStart,
                            section.payloadEnd,
                            scanFeatures = true,
                            simdAggregateTypes = simdAggregateTypes,
                        )
                        for (range in codeInfo.bodyRanges) {
                            rawBodySizes.add(range.last - range.first + 1)
                        }
                        codeFeatures.addAll(codeInfo.detectedFeatures)
                        if (codeInfo.hasUnknownOpcodes) hasUnknownOpcodes = true
                    }
                    11 -> {
                        dataSegmentCount = WasmSectionScanner.scanDataSection(
                            wasmBytes,
                            section.payloadStart,
                            section.payloadEnd,
                            features = codeFeatures,
                            simdAggregateTypes = simdAggregateTypes,
                            onUnknownOpcode = { hasUnknownOpcodes = true },
                        )
                    }
                    12 -> {
                        reader.readUleb32NonNegative("data count")
                        hasDataCountSection = true
                    }
                    13 -> {
                        val tagSigs = WasmSectionScanner.scanTagSection(
                            wasmBytes,
                            section.payloadStart,
                            section.payloadEnd,
                            funcTypeSignatures = funcTypeSignatures,
                        )
                        tagCount += tagSigs.size
                        allTagSignatures.addAll(tagSigs)
                    }
                }
            }
        }

        if (allTableSignatures.size > 1) codeFeatures.add("reference-types")
        if (allMemories.size > 1) codeFeatures.add("multi-memory")

        // Decode typed imports/exports via Chasm 2.5.0; retain raw section-level entries and expose
        // `decodeError` on failure so contracts never silently pass on an empty import list.
        val imports: List<WasmImportInfo>
        val exports: List<WasmExportInfo>
        val decodeError: String?
        val decodedTuple: Triple<List<WasmImportInfo>, List<WasmExportInfo>, String?> = try {
            when (val decoded = module(wasmBytes)) {
                is ChasmResult.Success -> {
                    val mod = decoded.result
                    Triple(mod.imports.map(::toImportInfo), mod.exports.map(::toExportInfo), structuralError)
                }
                is ChasmResult.Error -> Triple(rawImports, rawExports, decoded.error.error)
            }
        } catch (e: RuntimeException) {
            Triple(rawImports, rawExports, "Chasm decode failed (${e::class.simpleName}): ${e.message ?: "no message"}")
        }
        imports = decodedTuple.first
        exports = decodedTuple.second
        decodeError = decodedTuple.third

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
            memories = allMemories,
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
            codeFeatures = codeFeatures,
            decodeError = decodeError,
            hasUnknownOpcodes = hasUnknownOpcodes,
        )
    }

    public fun sha256Hex(bytes: ByteArray): String =
        WasmSectionScanner.bytesToHexLower(MessageDigest.getInstance("SHA-256").digest(bytes))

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
        val reader = ByteReader(bytes, start, end)
        try {
            while (reader.hasRemaining()) {
                val subsectionId = reader.readU8()
                val subsectionSize = reader.readUleb32Size(reader.remaining, "name subsection")
                val subEnd = reader.position + subsectionSize
                if (subsectionId == 1) {
                    val count = reader.readUleb32NonNegative("function name count")
                    var i = 0
                    while (i < count && reader.position < subEnd) {
                        val funcIndex = reader.readUleb32NonNegative("function index")
                        val funcName = reader.readUtf8Name(subEnd)
                        out[funcIndex] = funcName
                        i++
                    }
                }
                reader.position = subEnd
            }
        } catch (_: MalformedWasmException) {
            // Malformed custom name sections are non-fatal; keep names parsed so far.
        }
    }

    private fun parseTargetFeatures(bytes: ByteArray, start: Int, end: Int, out: MutableList<WasmTargetFeature>) {
        val reader = ByteReader(bytes, start, end)
        try {
            val count = reader.readUleb32NonNegative("target_features count")
            var i = 0
            while (i < count && reader.hasRemaining()) {
                val prefix = reader.readU8().toChar()
                val name = reader.readUtf8Name(end)
                out.add(WasmTargetFeature(prefix = prefix, name = name))
                i++
            }
        } catch (_: MalformedWasmException) {
            // Malformed custom target_features sections are non-fatal.
        }
    }

    private fun parseExportSection(
        bytes: ByteArray,
        start: Int,
        end: Int,
        exportedFuncNames: MutableMap<Int, String>,
        outExports: MutableList<WasmExportInfo>,
        resolveSignature: (WasmEntityKind, Int) -> String,
    ) {
        val reader = ByteReader(bytes, start, end)
        val count = reader.readUleb32Size(reader.remaining / 3, "export count")
        var i = 0
        while (i < count && reader.hasRemaining()) {
            val name = reader.readUtf8Name(end)
            val kindByte = reader.readU8()
            val index = reader.readUleb32NonNegative("export index")
            val kind = when (kindByte) {
                0x00 -> WasmEntityKind.FUNCTION
                0x01 -> WasmEntityKind.TABLE
                0x02 -> WasmEntityKind.MEMORY
                0x03 -> WasmEntityKind.GLOBAL
                0x04 -> WasmEntityKind.TAG
                else -> throw MalformedWasmException(reader.position - 1, "Unknown export kind 0x${kindByte.toString(16)}")
            }
            if (kind == WasmEntityKind.FUNCTION) {
                exportedFuncNames.putIfAbsent(index, name)
            }
            outExports.add(WasmExportInfo(name = name, kind = kind, signature = resolveSignature(kind, index)))
            i++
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
        is ExternalType.Table -> {
            val addr = if (tableType.addressType == AddressType.I64) "i64 " else ""
            val max = tableType.limits.max?.let { "..$it" } ?: ""
            "table($addr${tableType.limits.min}$max ${tableType.referenceType.format()})"
        }
        is ExternalType.Global -> {
            val mut = if (globalType.mutability == Mutability.Var) "mut " else ""
            "global($mut${globalType.valueType.format()})"
        }
        is ExternalType.Tag -> "tag(${tagType.functionType.format()})"
    }

    internal fun formatFunctionType(type: FunctionType): String = type.format()

    private fun FunctionType.format(): String = WasmSectionScanner.formatFuncSignature(
        params = params.types.map { it.format() },
        results = results.types.map { it.format() },
    )

    private fun ValueType.format(): String = when (this) {
        is ValueType.Number -> when (numberType) {
            NumberType.I32 -> "i32"
            NumberType.I64 -> "i64"
            NumberType.F32 -> "f32"
            NumberType.F64 -> "f64"
        }
        is ValueType.Vector -> "v128"
        is ValueType.Reference -> referenceType.format()
        is ValueType.Bottom -> "bot"
    }

    private fun ReferenceType.format(): String = when (this) {
        is ReferenceType.RefNull -> when (val ht = heapType) {
            AbstractHeapType.Func -> "funcref"
            AbstractHeapType.Extern -> "externref"
            AbstractHeapType.Any -> "anyref"
            AbstractHeapType.Eq -> "eqref"
            AbstractHeapType.Struct -> "structref"
            AbstractHeapType.Array -> "arrayref"
            AbstractHeapType.I31 -> "i31ref"
            AbstractHeapType.Exception -> "exnref"
            AbstractHeapType.None -> "nullref"
            AbstractHeapType.NoExtern -> "nullexternref"
            AbstractHeapType.NoFunc -> "nullfuncref"
            AbstractHeapType.NoException -> "nullexnref"
            else -> "(ref null ${ht.format()})"
        }
        is ReferenceType.Ref -> "(ref ${heapType.format()})"
    }

    private fun HeapType.format(): String = when (this) {
        AbstractHeapType.Func -> "func"
        AbstractHeapType.NoFunc -> "nofunc"
        AbstractHeapType.Extern -> "extern"
        AbstractHeapType.NoExtern -> "noextern"
        AbstractHeapType.Exception -> "exn"
        AbstractHeapType.NoException -> "noexn"
        AbstractHeapType.Any -> "any"
        AbstractHeapType.Eq -> "eq"
        AbstractHeapType.Struct -> "struct"
        AbstractHeapType.Array -> "array"
        AbstractHeapType.I31 -> "i31"
        AbstractHeapType.None -> "none"
        is AbstractHeapType.Bottom -> "bot"
        is ConcreteHeapType.TypeIndex -> "\$$index"
        is ConcreteHeapType.RecursiveTypeIndex -> "rec.\$$index"
        is ConcreteHeapType.Defined -> "defined"
    }
}
