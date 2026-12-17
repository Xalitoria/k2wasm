package com.xalitoria.k2wasm.core

import java.io.File
import java.util.Locale

/** One entry parsed from Kotlin/Wasm's `-Xir-dump-declaration-ir-sizes-to-file` dump (when present). */
public data class IrDeclarationSize(
    val name: String,
    val irBytes: Long,
)

/** Extension seam for adding custom bloat/diagnostic hints to [SizeReport.analyzeHints]. */
public fun interface BloatHintRule {
    public fun evaluate(
        stats: WasmModuleStats,
        profileName: String,
        capabilityAudit: CapabilityAudit?,
        componentMode: Boolean,
    ): List<String>
}

/** Parsed snapshot of a previously generated `k2wasmReport` JSON file for baseline comparisons. */
public data class ReportSnapshot(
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
    val importSignatures: Map<String, String> = emptyMap(),
    val exportSignatures: Map<String, String> = emptyMap(),
)

public data class SectionDelta(
    val name: String,
    val beforeBytes: Int,
    val afterBytes: Int,
) {
    val deltaBytes: Int get() = afterBytes - beforeBytes
}

/** Structural size and ABI diff between a baseline and current [ReportSnapshot]. */
public data class ReportDiff(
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
    val changedImports: List<String> = emptyList(),
    val changedExports: List<String> = emptyList(),
    val warnings: List<String> = emptyList(),
)

/** Formats concise CLI tables, actionable bloat hints, diffs, and deterministic JSON build reports. */
public object SizeReport {
    public const val CURRENT_SCHEMA_VERSION: Int = 1

    public fun analyzeHints(
        stats: WasmModuleStats,
        profileName: String,
        capabilityAudit: CapabilityAudit? = null,
        componentMode: Boolean = false,
        extraRules: List<BloatHintRule> = emptyList(),
        isDebug: Boolean = profileName.equals("debug", ignoreCase = true),
        useTrapsInsteadOfExceptions: Boolean = profileName.lowercase() in setOf("tiny", "ultra-tiny"),
    ): List<String> = buildList {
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
        if (!isDebug && stats.tagCount > 0 && !useTrapsInsteadOfExceptions) {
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
        if (stats.decodeError != null) {
            add("Chasm decode failed (${stats.decodeError}); imports/exports shown were parsed from raw sections.")
        }
        for (rule in extraRules) {
            addAll(rule.evaluate(stats, profileName, capabilityAudit, componentMode))
        }
    }

    public fun formatText(
        moduleName: String,
        profileName: String,
        runtimeTargetName: String,
        rawStats: WasmModuleStats?,
        optimizedStats: WasmModuleStats,
        topFunctionsLimit: Int = 12,
        topIrDeclarations: List<IrDeclarationSize> = emptyList(),
        capabilityAudit: CapabilityAudit? = null,
        hints: List<String> = emptyList(),
        componentStats: WasmComponentStats? = null,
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
        if (componentStats != null) {
            appendLine(
                String.format(
                    Locale.US,
                    "  Component: %s raw / %s deflate (%d core module(s), sha256=%s)",
                    formatBytes(componentStats.rawBytes),
                    formatBytes(componentStats.deflateBytes),
                    componentStats.coreModuleCount,
                    componentStats.sha256Hex,
                ),
            )
        }
        appendLine(
            "  Functions: ${optimizedStats.definedFunctionCount} defined, ${optimizedStats.importedFunctionCount} imported | " +
                "Tags: ${optimizedStats.tagCount} | Data segments: ${optimizedStats.dataSegmentCount}",
        )
        val memSummary = if (optimizedStats.memories.isEmpty()) {
            "none"
        } else {
            optimizedStats.memories.joinToString { mem ->
                val max = mem.maxPages?.let { "..$it" } ?: "+"
                val origin = if (mem.imported) " [imported]" else ""
                "${mem.minPages}$max pages (${mem.minPages * 64} KiB initial)$origin"
            }
        }
        appendLine("  Memory:    $memSummary")
        val features = optimizedStats.detectedFeatures().sorted()
        appendLine("  Features:  ${if (features.isEmpty()) "mvp" else features.joinToString()}")
        if (optimizedStats.decodeError != null) {
            appendLine("  WARNING:   Chasm decode error: ${optimizedStats.decodeError}")
        }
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

    public fun formatJson(
        moduleName: String,
        profileName: String,
        runtimeTargetName: String,
        rawStats: WasmModuleStats?,
        optimizedStats: WasmModuleStats,
        capabilityAudit: CapabilityAudit? = null,
        componentStats: WasmComponentStats? = null,
    ): String = buildString {
        val q = MiniJson::quote
        appendLine("{")
        appendLine("  \"schemaVersion\": $CURRENT_SCHEMA_VERSION,")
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
        if (componentStats != null) {
            appendLine(
                "  \"component\": {\"version\": ${componentStats.version}, \"layer\": ${componentStats.layer}, " +
                    "\"rawBytes\": ${componentStats.rawBytes}, \"deflateBytes\": ${componentStats.deflateBytes}, " +
                    "\"gzipBytes\": ${componentStats.gzipBytes}, \"sha256\": ${q(componentStats.sha256Hex)}, " +
                    "\"coreModuleCount\": ${componentStats.coreModuleCount}},",
            )
        }
        if (optimizedStats.decodeError != null) {
            appendLine("  \"decodeError\": ${q(optimizedStats.decodeError)},")
        }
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
    public fun parseReportJson(text: String): ReportSnapshot {
        val root = MiniJson.parseObject(text)
        root["schemaVersion"]?.let { raw ->
            val version = raw as? Long
                ?: throw IllegalArgumentException("Report JSON field 'schemaVersion' must be an integer.")
            require(version == CURRENT_SCHEMA_VERSION.toLong()) {
                "Unsupported report JSON schemaVersion $version (expected $CURRENT_SCHEMA_VERSION)."
            }
        }
        val moduleName = root["module"] as? String
            ?: throw IllegalArgumentException("Report JSON is missing required string field 'module'.")
        val rawBytes = (root["rawBytes"] as? Number)?.toInt()
            ?: throw IllegalArgumentException("Report JSON is missing required numeric field 'rawBytes'.")
        val deflateBytes = (root["deflateBytes"] as? Number)?.toInt()
            ?: throw IllegalArgumentException("Report JSON is missing required numeric field 'deflateBytes'.")

        val sections = LinkedHashMap<String, Int>()
        for (entry in (root["sections"] as? List<Any?>).orEmpty()) {
            val obj = entry as? Map<String, Any?> ?: continue
            val name = obj["name"]?.toString() ?: continue
            val total = (obj["totalBytes"] as? Number)?.toInt() ?: 0
            // Sum duplicate custom-section names (valid in WebAssembly) instead of overwriting.
            sections[name] = (sections[name] ?: 0) + total
        }
        val imports = sortedSetOf<String>()
        val importSignatures = LinkedHashMap<String, String>()
        for (entry in (root["imports"] as? List<Any?>).orEmpty()) {
            val obj = entry as? Map<String, Any?> ?: continue
            val mod = obj["module"]?.toString() ?: continue
            val name = obj["name"]?.toString() ?: continue
            val qualified = "$mod.$name"
            imports.add(qualified)
            val kind = obj["kind"]?.toString().orEmpty()
            val sig = obj["signature"]?.toString().orEmpty()
            if (kind.isNotEmpty() || sig.isNotEmpty()) {
                importSignatures[qualified] = if (kind.isNotEmpty()) "$kind : $sig" else sig
            }
        }
        val exports = sortedSetOf<String>()
        val exportSignatures = LinkedHashMap<String, String>()
        for (entry in (root["exports"] as? List<Any?>).orEmpty()) {
            val obj = entry as? Map<String, Any?> ?: continue
            val name = obj["name"]?.toString() ?: continue
            exports.add(name)
            val kind = obj["kind"]?.toString().orEmpty()
            val sig = obj["signature"]?.toString().orEmpty()
            if (kind.isNotEmpty() || sig.isNotEmpty()) {
                exportSignatures[name] = if (kind.isNotEmpty()) "$kind : $sig" else sig
            }
        }
        return ReportSnapshot(
            moduleName = moduleName,
            profileName = root["profile"]?.toString().orEmpty(),
            runtimeTargetName = root["runtimeTarget"]?.toString().orEmpty(),
            rawBytes = rawBytes,
            deflateBytes = deflateBytes,
            gzipBytes = (root["gzipBytes"] as? Number)?.toInt() ?: 0,
            sha256 = root["sha256"]?.toString().orEmpty(),
            definedFunctions = (root["definedFunctions"] as? Number)?.toInt() ?: 0,
            importedFunctions = (root["importedFunctions"] as? Number)?.toInt() ?: 0,
            tags = (root["tags"] as? Number)?.toInt() ?: 0,
            features = (root["features"] as? List<Any?>).orEmpty().mapTo(sortedSetOf()) { it.toString() },
            sectionBytes = sections,
            imports = imports,
            exports = exports,
            importSignatures = importSignatures,
            exportSignatures = exportSignatures,
        )
    }

    public fun diff(baseline: ReportSnapshot, current: ReportSnapshot): ReportDiff {
        val allSections = (baseline.sectionBytes.keys + current.sectionBytes.keys).sorted()
        val deltas = allSections.map { name ->
            SectionDelta(
                name = name,
                beforeBytes = baseline.sectionBytes[name] ?: 0,
                afterBytes = current.sectionBytes[name] ?: 0,
            )
        }.filter { it.deltaBytes != 0 }.sortedByDescending { kotlin.math.abs(it.deltaBytes) }

        val commonImports = (baseline.imports intersect current.imports).sorted()
        val changedImports = commonImports.mapNotNull { name ->
            val before = baseline.importSignatures[name]
            val after = current.importSignatures[name]
            if (before != null && after != null && before != after) "$name ($before -> $after)" else null
        }
        val commonExports = (baseline.exports intersect current.exports).sorted()
        val changedExports = commonExports.mapNotNull { name ->
            val before = baseline.exportSignatures[name]
            val after = current.exportSignatures[name]
            if (before != null && after != null && before != after) "$name ($before -> $after)" else null
        }

        val warnings = buildList {
            if (baseline.profileName.isNotEmpty() && current.profileName.isNotEmpty() &&
                baseline.profileName != current.profileName
            ) {
                add("Comparing different profiles: baseline '${baseline.profileName}' vs current '${current.profileName}'.")
            }
            if (baseline.runtimeTargetName.isNotEmpty() && current.runtimeTargetName.isNotEmpty() &&
                baseline.runtimeTargetName != current.runtimeTargetName
            ) {
                add("Comparing different runtime targets: baseline '${baseline.runtimeTargetName}' vs current '${current.runtimeTargetName}'.")
            }
        }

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
            changedImports = changedImports,
            changedExports = changedExports,
            warnings = warnings,
        )
    }

    public fun formatDiffText(diff: ReportDiff): String = buildString {
        fun fmtSigned(delta: Int): String = if (delta >= 0) "+$delta B" else "$delta B"
        fun fmtPct(delta: Int, before: Int): String = if (before <= 0) "n/a" else String.format(Locale.US, "%+.2f%%", delta * 100.0 / before)

        appendLine("=== k2wasm diff: ${diff.current.moduleName} (${diff.baseline.profileName} -> ${diff.current.profileName}) ===")
        for (warning in diff.warnings) {
            appendLine("  WARNING:   $warning")
        }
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
        if (diff.changedImports.isNotEmpty()) appendLine("  ~ Imports:  ${diff.changedImports.joinToString()}")
        if (diff.addedExports.isNotEmpty()) appendLine("  + Exports:  ${diff.addedExports.joinToString()}")
        if (diff.removedExports.isNotEmpty()) appendLine("  - Exports:  ${diff.removedExports.joinToString()}")
        if (diff.changedExports.isNotEmpty()) appendLine("  ~ Exports:  ${diff.changedExports.joinToString()}")
        if (diff.addedFeatures.isNotEmpty()) appendLine("  + Features: ${diff.addedFeatures.joinToString()}")
        if (diff.removedFeatures.isNotEmpty()) appendLine("  - Features: ${diff.removedFeatures.joinToString()}")
    }

    public fun parseIrDeclarationSizes(file: File, limit: Int = 15): List<IrDeclarationSize> {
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

    public fun formatBytes(bytes: Int): String {
        val abs = kotlin.math.abs(bytes)
        return when {
            abs >= 1_048_576 -> String.format(Locale.US, "%.2f MiB (%d B)", bytes / 1_048_576.0, bytes)
            abs >= 1_024 -> String.format(Locale.US, "%.2f KiB (%d B)", bytes / 1_024.0, bytes)
            else -> "$bytes B"
        }
    }
}
