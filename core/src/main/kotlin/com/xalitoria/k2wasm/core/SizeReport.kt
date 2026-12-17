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

/** Formats concise CLI tables and deterministic JSON build reports (similar to `twiggy` / `cargo-bloat`). */
object SizeReport {
    fun formatText(
        moduleName: String,
        profileName: String,
        runtimeTargetName: String,
        rawStats: WasmModuleStats?,
        optimizedStats: WasmModuleStats,
        topFunctionsLimit: Int = 12,
        topIrDeclarations: List<IrDeclarationSize> = emptyList(),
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
    }

    fun formatJson(
        moduleName: String,
        profileName: String,
        runtimeTargetName: String,
        rawStats: WasmModuleStats?,
        optimizedStats: WasmModuleStats,
    ): String = buildString {
        fun q(s: String): String = buildString {
            append('"')
            for (ch in s) {
                when (ch) {
                    '"' -> append("\\\"")
                    '\\' -> append("\\\\")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> append(ch)
                }
            }
            append('"')
        }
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
