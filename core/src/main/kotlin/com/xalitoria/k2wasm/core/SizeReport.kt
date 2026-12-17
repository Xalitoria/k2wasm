package com.xalitoria.k2wasm.core

import java.io.File
import java.time.LocalDateTime
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** One entry parsed from Kotlin/Wasm's `-Xir-dump-declaration-ir-sizes-to-file` dump (when present). */
data class IrDeclarationSize(
    val name: String,
    val irBytes: Long,
)

/** Parsed snapshot of a previously generated `k2wasmReport` JSON file for baseline comparisons. */
data class ReportSnapshot(
    val moduleName: String,
    val profileName: String,
    val runtimeTargetName: String,
    val rawBytes: Int,
    val deflateBytes: Int,
    val gzipBytes: Int,
    val sha256: String,
    val definedFunctions: Int,
    val importedFunctions: Int,
    val tags: Int,
    val features: Set<String>,
    val sectionBytes: Map<String, Int>,
    val imports: Set<String>,
    val exports: Set<String>,
)

data class SectionDelta(
    val name: String,
    val beforeBytes: Int,
    val afterBytes: Int,
) {
    val deltaBytes: Int get() = afterBytes - beforeBytes
}

/** Structural size and ABI diff between a baseline and current [ReportSnapshot]. */
data class ReportDiff(
    val baseline: ReportSnapshot,
    val current: ReportSnapshot,
    val rawDelta: Int,
    val deflateDelta: Int,
    val gzipDelta: Int,
    val definedFunctionsDelta: Int,
    val tagsDelta: Int,
    val addedImports: List<String>,
    val removedImports: List<String>,
    val addedExports: List<String>,
    val removedExports: List<String>,
    val addedFeatures: List<String>,
    val removedFeatures: List<String>,
    val sectionDeltas: List<SectionDelta>,
)

/** Formats concise CLI tables, actionable bloat hints, diffs, and deterministic JSON build reports. */
object SizeReport {
    fun analyzeHints(
        stats: WasmModuleStats,
        profileName: String,
        capabilityAudit: CapabilityAudit? = null,
        componentMode: Boolean = false,
    ): List<String> = buildList {
        val isDebug = profileName.equals("debug", ignoreCase = true)
        if (!isDebug && !componentMode && stats.exports.any { it.name == "cabi_realloc" }) {
            add("Export 'cabi_realloc' is present; leave dropComponentModelExports = true unless targeting the Wasm Component Model.")
        }
        val dataBytes = stats.sections.firstOrNull { it.name == "data" }?.totalBytes ?: 0
        if (!isDebug && dataBytes >= 2_048) {
            add(
                "Data section is ${formatBytes(dataBytes)} (often Kotlin stdlib's ~5.3 KiB string pool rooted by withScratchBuffer, println, or dynamic integer division/remainder `/` `%` error paths).",
            )
        }
        if (!isDebug && stats.imports.any { it.qualifiedName == "wasi_snapshot_preview1.random_get" }) {
            add(
                "Imports 'wasi_snapshot_preview1.random_get' (usually rooted by FreeListAllocator/ArrayList or kotlin.random.Random). Try '-Pk2wasm.profile=ultra-tiny' if unused.",
            )
        }
        if (!isDebug && stats.tagCount > 0 && profileName.lowercase() !in setOf("tiny", "ultra-tiny")) {
            add("Contains ${stats.tagCount} exception tag(s). Switch to profile 'tiny' or 'ultra-tiny' to lower throws to traps.")
        }
        if (!isDebug && stats.hasStartSection) {
            add("Contains a Wasm 'start' section; set convertStartToInitialize = true (or strictReactor()) for strict WASI reactor hosts.")
        }
        if (capabilityAudit != null && capabilityAudit.unusedCapabilities.isNotEmpty()) {
            add("Declared @WasmCapability unused in final binary: ${capabilityAudit.unusedCapabilities.joinToString()}.")
        }
        if (capabilityAudit != null && capabilityAudit.undocumentedImports.isNotEmpty()) {
            add("Non-WASI imports missing @WasmCapability: ${capabilityAudit.undocumentedImports.joinToString()}.")
        }
    }

    fun formatText(
        moduleName: String,
        profileName: String,
        runtimeTargetName: String,
        rawStats: WasmModuleStats?,
        optimizedStats: WasmModuleStats,
        topFunctionsLimit: Int = 12,
        topIrDeclarations: List<IrDeclarationSize> = emptyList(),
        capabilityAudit: CapabilityAudit? = null,
        hints: List<String> = emptyList(),
    ): String = buildString {
        appendLine("=== k2wasm report: $moduleName (profile=$profileName, target=$runtimeTargetName) ===")
        if (rawStats != null) {
            val savedBytes = rawStats.rawBytes - optimizedStats.rawBytes
            val savedPct = if (rawStats.rawBytes > 0) (savedBytes * 100.0) / rawStats.rawBytes else 0.0
            appendLine(
                String.format(
                    Locale.US,
                    "  Size (before -> after): %s -> %s (saved %s, %.1f%%)",
                    formatBytes(rawStats.rawBytes),
                    formatBytes(optimizedStats.rawBytes),
                    formatBytes(savedBytes),
                    savedPct,
                ),
            )
            appendLine(
                String.format(
                    Locale.US,
                    "  Compressed (DEFLATE):   %s -> %s  (gzip: %s)",
                    formatBytes(rawStats.deflateBytes),
                    formatBytes(optimizedStats.deflateBytes),
                    formatBytes(optimizedStats.gzipBytes),
                ),
            )
        } else {
            appendLine(
                String.format(
                    Locale.US,
                    "  Size (raw / deflate / gzip): %s / %s / %s",
                    formatBytes(optimizedStats.rawBytes),
                    formatBytes(optimizedStats.deflateBytes),
                    formatBytes(optimizedStats.gzipBytes),
                ),
            )
        }
        appendLine("  SHA-256:   ${optimizedStats.sha256Hex}")
        appendLine(
            "  Functions: ${optimizedStats.definedFunctionCount} defined, ${optimizedStats.importedFunctionCount} imported | " +
                "Tags: ${optimizedStats.tagCount} | Data segments: ${optimizedStats.dataSegmentCount}",
        )
        val memSummary = if (optimizedStats.memories.isEmpty()) {
            "none"
        } else {
            optimizedStats.memories.joinToString { mem ->
                val max = mem.maxPages?.let { "..$it" } ?: "+"
                "${mem.minPages}$max pages (${mem.minPages * 64} KiB initial)"
            }
        }
        appendLine("  Memory:    $memSummary")
        val features = optimizedStats.detectedFeatures().sorted()
        appendLine("  Features:  ${if (features.isEmpty()) "mvp" else features.joinToString()}")
        appendLine("  Sections:")
        for (section in optimizedStats.sections.sortedByDescending { it.totalBytes }) {
            val pct = if (optimizedStats.rawBytes > 0) (section.totalBytes * 100.0) / optimizedStats.rawBytes else 0.0
            appendLine(String.format(Locale.US, "    %-28s %10s  (%5.1f%%)", section.name, formatBytes(section.totalBytes), pct))
        }
        if (optimizedStats.imports.isNotEmpty()) {
            appendLine("  Imports (${optimizedStats.imports.size}):")
            for (imp in optimizedStats.imports.sortedBy { it.qualifiedName }) {
                appendLine("    ${imp.kind.label} ${imp.qualifiedName} : ${imp.signature}")
            }
        }
        if (optimizedStats.exports.isNotEmpty()) {
            appendLine("  Exports (${optimizedStats.exports.size}):")
            for (exp in optimizedStats.exports.sortedBy { it.name }) {
                appendLine("    ${exp.kind.label} ${exp.name} : ${exp.signature}")
            }
        }
        val largest = optimizedStats.largestFunctions(topFunctionsLimit)
        if (largest.isNotEmpty()) {
            appendLine("  Top ${largest.size} largest functions:")
            for (fn in largest) {
                val label = fn.name ?: "func[${fn.functionIndex}]"
                appendLine(String.format(Locale.US, "    %10s  %s", formatBytes(fn.bodyBytes), label))
            }
        }
        if (topIrDeclarations.isNotEmpty()) {
            appendLine("  Top ${topIrDeclarations.size} Kotlin IR declarations (pre-Wasm):")
            for (decl in topIrDeclarations) {
                appendLine(String.format(Locale.US, "    %10d IR  %s", decl.irBytes, decl.name))
            }
        }
        if (capabilityAudit != null && (capabilityAudit.usedCapabilities.isNotEmpty() || capabilityAudit.declaredCapabilities.isNotEmpty())) {
            val usedText = if (capabilityAudit.usedCapabilities.isEmpty()) "none" else capabilityAudit.usedCapabilities.joinToString()
            appendLine("  Capabilities (used): $usedText")
        }
        if (hints.isNotEmpty()) {
            appendLine("  Hints:")
            for (hint in hints) {
                appendLine("    - $hint")
            }
        }
    }

    fun formatJson(
        moduleName: String,
        profileName: String,
        runtimeTargetName: String,
        rawStats: WasmModuleStats?,
        optimizedStats: WasmModuleStats,
        capabilityAudit: CapabilityAudit? = null,
    ): String = buildString {
        val q = MiniJson::quote
        appendLine("{")
        appendLine("  \"module\": ${q(moduleName)},")
        appendLine("  \"profile\": ${q(profileName)},")
        appendLine("  \"runtimeTarget\": ${q(runtimeTargetName)},")
        if (rawStats != null) {
            appendLine("  \"rawBeforeBytes\": ${rawStats.rawBytes},")
            appendLine("  \"deflateBeforeBytes\": ${rawStats.deflateBytes},")
        }
        appendLine("  \"rawBytes\": ${optimizedStats.rawBytes},")
        appendLine("  \"deflateBytes\": ${optimizedStats.deflateBytes},")
        appendLine("  \"gzipBytes\": ${optimizedStats.gzipBytes},")
        appendLine("  \"sha256\": ${q(optimizedStats.sha256Hex)},")
        appendLine("  \"definedFunctions\": ${optimizedStats.definedFunctionCount},")
        appendLine("  \"importedFunctions\": ${optimizedStats.importedFunctionCount},")
        appendLine("  \"tags\": ${optimizedStats.tagCount},")
        appendLine("  \"features\": [${optimizedStats.detectedFeatures().sorted().joinToString { q(it) }}],")
        if (capabilityAudit != null) {
            appendLine("  \"capabilities\": [${capabilityAudit.usedCapabilities.sorted().joinToString { q(it) }}],")
        }
        appendLine("  \"sections\": [")
        optimizedStats.sections.forEachIndexed { i, sec ->
            val comma = if (i == optimizedStats.sections.lastIndex) "" else ","
            appendLine("    {\"name\": ${q(sec.name)}, \"totalBytes\": ${sec.totalBytes}, \"payloadBytes\": ${sec.payloadBytes}}$comma")
        }
        appendLine("  ],")
        appendLine("  \"imports\": [")
        optimizedStats.imports.forEachIndexed { i, imp ->
            val comma = if (i == optimizedStats.imports.lastIndex) "" else ","
            appendLine("    {\"module\": ${q(imp.moduleName)}, \"name\": ${q(imp.name)}, \"kind\": ${q(imp.kind.label)}, \"signature\": ${q(imp.signature)}}$comma")
        }
        appendLine("  ],")
        appendLine("  \"exports\": [")
        optimizedStats.exports.forEachIndexed { i, exp ->
            val comma = if (i == optimizedStats.exports.lastIndex) "" else ","
            appendLine("    {\"name\": ${q(exp.name)}, \"kind\": ${q(exp.kind.label)}, \"signature\": ${q(exp.signature)}}$comma")
        }
        appendLine("  ]")
        appendLine("}")
    }

    @Suppress("UNCHECKED_CAST")
    fun parseReportJson(text: String): ReportSnapshot {
        val root = MiniJson.parseObject(text)
        val sections = LinkedHashMap<String, Int>()
        for (entry in (root["sections"] as? List<Any?>).orEmpty()) {
            val obj = entry as? Map<String, Any?> ?: continue
            val name = obj["name"]?.toString() ?: continue
            val total = (obj["totalBytes"] as? Number)?.toInt() ?: 0
            sections[name] = total
        }
        val imports = (root["imports"] as? List<Any?>).orEmpty().mapNotNullTo(sortedSetOf()) { entry ->
            val obj = entry as? Map<String, Any?> ?: return@mapNotNullTo null
            val mod = obj["module"]?.toString() ?: return@mapNotNullTo null
            val name = obj["name"]?.toString() ?: return@mapNotNullTo null
            "$mod.$name"
        }
        val exports = (root["exports"] as? List<Any?>).orEmpty().mapNotNullTo(sortedSetOf()) { entry ->
            val obj = entry as? Map<String, Any?> ?: return@mapNotNullTo null
            obj["name"]?.toString()
        }
        return ReportSnapshot(
            moduleName = root["module"]?.toString().orEmpty(),
            profileName = root["profile"]?.toString().orEmpty(),
            runtimeTargetName = root["runtimeTarget"]?.toString().orEmpty(),
            rawBytes = (root["rawBytes"] as? Number)?.toInt() ?: 0,
            deflateBytes = (root["deflateBytes"] as? Number)?.toInt() ?: 0,
            gzipBytes = (root["gzipBytes"] as? Number)?.toInt() ?: 0,
            sha256 = root["sha256"]?.toString().orEmpty(),
            definedFunctions = (root["definedFunctions"] as? Number)?.toInt() ?: 0,
            importedFunctions = (root["importedFunctions"] as? Number)?.toInt() ?: 0,
            tags = (root["tags"] as? Number)?.toInt() ?: 0,
            features = (root["features"] as? List<Any?>).orEmpty().mapTo(sortedSetOf()) { it.toString() },
            sectionBytes = sections,
            imports = imports,
            exports = exports,
        )
    }

    fun diff(baseline: ReportSnapshot, current: ReportSnapshot): ReportDiff {
        val allSections = (baseline.sectionBytes.keys + current.sectionBytes.keys).sorted()
        val deltas = allSections.map { name ->
            SectionDelta(
                name = name,
                beforeBytes = baseline.sectionBytes[name] ?: 0,
                afterBytes = current.sectionBytes[name] ?: 0,
            )
        }.filter { it.deltaBytes != 0 }.sortedByDescending { kotlin.math.abs(it.deltaBytes) }

        return ReportDiff(
            baseline = baseline,
            current = current,
            rawDelta = current.rawBytes - baseline.rawBytes,
            deflateDelta = current.deflateBytes - baseline.deflateBytes,
            gzipDelta = current.gzipBytes - baseline.gzipBytes,
            definedFunctionsDelta = current.definedFunctions - baseline.definedFunctions,
            tagsDelta = current.tags - baseline.tags,
            addedImports = (current.imports - baseline.imports).sorted(),
            removedImports = (baseline.imports - current.imports).sorted(),
            addedExports = (current.exports - baseline.exports).sorted(),
            removedExports = (baseline.exports - current.exports).sorted(),
            addedFeatures = (current.features - baseline.features).sorted(),
            removedFeatures = (baseline.features - current.features).sorted(),
            sectionDeltas = deltas,
        )
    }

    fun formatDiffText(diff: ReportDiff): String = buildString {
        fun fmtSigned(delta: Int): String = if (delta >= 0) "+$delta B" else "$delta B"
        fun fmtPct(delta: Int, before: Int): String = if (before <= 0) "n/a" else String.format(Locale.US, "%+.2f%%", delta * 100.0 / before)

        appendLine("=== k2wasm diff: ${diff.current.moduleName} (${diff.baseline.profileName} -> ${diff.current.profileName}) ===")
        appendLine("  Raw:       ${formatBytes(diff.baseline.rawBytes)} -> ${formatBytes(diff.current.rawBytes)} (${fmtSigned(diff.rawDelta)}, ${fmtPct(diff.rawDelta, diff.baseline.rawBytes)})")
        appendLine("  DEFLATE:   ${formatBytes(diff.baseline.deflateBytes)} -> ${formatBytes(diff.current.deflateBytes)} (${fmtSigned(diff.deflateDelta)}, ${fmtPct(diff.deflateDelta, diff.baseline.deflateBytes)})")
        appendLine("  Functions: ${diff.baseline.definedFunctions} -> ${diff.current.definedFunctions} (${if (diff.definedFunctionsDelta >= 0) "+${diff.definedFunctionsDelta}" else "${diff.definedFunctionsDelta}"})")
        appendLine("  Tags:      ${diff.baseline.tags} -> ${diff.current.tags} (${if (diff.tagsDelta >= 0) "+${diff.tagsDelta}" else "${diff.tagsDelta}"})")
        if (diff.sectionDeltas.isNotEmpty()) {
            appendLine("  Section deltas:")
            for (sec in diff.sectionDeltas) {
                appendLine(String.format(Locale.US, "    %-28s %8d B -> %8d B  (%s)", sec.name, sec.beforeBytes, sec.afterBytes, fmtSigned(sec.deltaBytes)))
            }
        }
        if (diff.addedImports.isNotEmpty()) appendLine("  + Imports:  ${diff.addedImports.joinToString()}")
        if (diff.removedImports.isNotEmpty()) appendLine("  - Imports:  ${diff.removedImports.joinToString()}")
        if (diff.addedExports.isNotEmpty()) appendLine("  + Exports:  ${diff.addedExports.joinToString()}")
        if (diff.removedExports.isNotEmpty()) appendLine("  - Exports:  ${diff.removedExports.joinToString()}")
        if (diff.addedFeatures.isNotEmpty()) appendLine("  + Features: ${diff.addedFeatures.joinToString()}")
        if (diff.removedFeatures.isNotEmpty()) appendLine("  - Features: ${diff.removedFeatures.joinToString()}")
    }

    fun parseIrDeclarationSizes(file: File, limit: Int = 15): List<IrDeclarationSize> {
        if (!file.isFile) return emptyList()
        val parsed = mutableListOf<IrDeclarationSize>()
        file.forEachLine { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) return@forEachLine
            val colonIdx = trimmed.lastIndexOf(':')
            val sepIdx = if (colonIdx > 0) colonIdx else trimmed.lastIndexOf('\t')
            if (sepIdx <= 0) return@forEachLine
            val name = trimmed.substring(0, sepIdx).trim()
            val num = trimmed.substring(sepIdx + 1).trim().removeSuffix("bytes").trim().toLongOrNull()
            if (name.isNotEmpty() && num != null) {
                parsed.add(IrDeclarationSize(name = name, irBytes = num))
            }
        }
        return parsed.sortedByDescending { it.irBytes }.take(limit)
    }

    fun formatBytes(bytes: Int): String {
        val abs = kotlin.math.abs(bytes)
        return when {
            abs >= 1_048_576 -> String.format(Locale.US, "%.2f MiB (%d B)", bytes / 1_048_576.0, bytes)
            abs >= 1_024 -> String.format(Locale.US, "%.2f KiB (%d B)", bytes / 1_024.0, bytes)
            else -> "$bytes B"
        }
    }
}

/**
 * Writes reproducible, sorted ZIP archives with fixed timestamps (DOS epoch `1980-01-01`) so two
 * identical builds always produce the exact same SHA-256 fingerprint (usable for `.mkmp` bundles
 * or any other distribution archive).
 */
object DeterministicZipPacker {
    private val FIXED_TIMESTAMP_LOCAL: LocalDateTime = LocalDateTime.of(1980, 1, 1, 0, 0, 0)

    fun pack(outputFile: File, entries: Map<String, ByteArray>, compressionLevel: Int = 9): String {
        outputFile.parentFile?.mkdirs()
        ZipOutputStream(outputFile.outputStream().buffered()).use { zip ->
            zip.setLevel(compressionLevel.coerceIn(0, 9))
            for (path in entries.keys.sorted()) {
                val normalized = path.replace('\\', '/').trimStart('/')
                require(normalized.isNotEmpty() && !normalized.split('/').contains("..")) {
                    "Unsafe archive entry path: '$path'"
                }
                val entry = ZipEntry(normalized).apply {
                    timeLocal = FIXED_TIMESTAMP_LOCAL
                }
                zip.putNextEntry(entry)
                zip.write(entries.getValue(path))
                zip.closeEntry()
            }
        }
        return WasmBinaryInspector.sha256Hex(outputFile.readBytes())
    }
}
