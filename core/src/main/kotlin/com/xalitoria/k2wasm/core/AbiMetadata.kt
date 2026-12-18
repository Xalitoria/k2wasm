package com.xalitoria.k2wasm.core

import java.io.File

/** Export declaration extracted from Kotlin source IR by `:k2wasm-compiler-plugin`. */
public data class SourceExportMeta(
    val name: String,
    val kotlinFqName: String,
    val signature: String,
    val noAlloc: Boolean,
    val fuelBudget: Long?,
)

/** Import declaration extracted from Kotlin source IR by `:k2wasm-compiler-plugin`. */
public data class SourceImportMeta(
    val moduleName: String,
    val name: String,
    val kotlinFqName: String,
    val signature: String,
    val capabilities: List<String>,
) {
    val qualifiedName: String get() = "$moduleName.$name"
}

/** Deterministic metadata produced by `:k2wasm-compiler-plugin` during compilation. */
public data class SourceAbiMetadata(
    val schemaVersion: Int,
    val capabilities: List<String>,
    val exports: List<SourceExportMeta>,
    val imports: List<SourceImportMeta>,
)

/** Cross-check between source-level `@WasmCapability`/`@WasmFuelBudget` annotations and the final `.wasm`. */
public data class CapabilityAudit(
    val declaredCapabilities: Set<String>,
    val usedCapabilities: Set<String>,
    val unusedCapabilities: Set<String>,
    val undocumentedImports: List<String>,
    val fuelBudgetsByExport: Map<String, Long>,
    val noAllocExports: Set<String>,
)

/**
 * Parses compiler-emitted ABI metadata and formats host-agnostic final `<module>-abi.json` descriptors.
 *
 * Note: Compiler-plugin source metadata reflects `@WasmImport`/`@WasmExport` declarations compiled
 * in the current module (not transitive imports declared inside precompiled dependency `.klib`s).
 */
public object AbiMetadata {
    public const val CURRENT_SCHEMA_VERSION: Int = 1

    public fun parseSourceFile(file: File): SourceAbiMetadata? =
        file.takeIf { it.isFile }?.let { parseSourceJson(it.readText()) }

    @Suppress("UNCHECKED_CAST")
    public fun parseSourceJson(text: String): SourceAbiMetadata {
        val root = MiniJson.parseObject(text)
        val rawVersion = root["schemaVersion"] as? Long
            ?: throw IllegalArgumentException("ABI metadata JSON is missing integer field 'schemaVersion'.")
        require(rawVersion == CURRENT_SCHEMA_VERSION.toLong()) {
            "Unsupported ABI metadata schemaVersion $rawVersion (expected $CURRENT_SCHEMA_VERSION)."
        }
        val capabilities = (root["capabilities"] as? List<Any?>).orEmpty().map { it.toString() }.distinct().sorted()
        val exports = (root["exports"] as? List<Any?>).orEmpty().mapNotNull { entry ->
            val obj = entry as? Map<String, Any?> ?: return@mapNotNull null
            SourceExportMeta(
                name = obj["name"]?.toString() ?: return@mapNotNull null,
                kotlinFqName = obj["kotlinFqName"]?.toString().orEmpty(),
                signature = obj["signature"]?.toString().orEmpty(),
                noAlloc = obj["noAlloc"] as? Boolean ?: false,
                fuelBudget = (obj["fuelBudget"] as? Number)?.toLong(),
            )
        }
        val imports = (root["imports"] as? List<Any?>).orEmpty().mapNotNull { entry ->
            val obj = entry as? Map<String, Any?> ?: return@mapNotNull null
            SourceImportMeta(
                moduleName = obj["module"]?.toString().orEmpty(),
                name = obj["name"]?.toString() ?: return@mapNotNull null,
                kotlinFqName = obj["kotlinFqName"]?.toString().orEmpty(),
                signature = obj["signature"]?.toString().orEmpty(),
                capabilities = (obj["capabilities"] as? List<Any?>).orEmpty().map { it.toString() }.distinct().sorted(),
            )
        }
        return SourceAbiMetadata(
            schemaVersion = rawVersion.toInt(),
            capabilities = capabilities,
            exports = exports,
            imports = imports,
        )
    }

    private fun mergedImportCapabilities(metadata: SourceAbiMetadata): Map<String, List<String>> =
        metadata.imports
            .groupBy { it.qualifiedName }
            .mapValues { [_, entries] -> entries.flatMap { it.capabilities }.distinct().sorted() }

    public fun audit(metadata: SourceAbiMetadata, stats: WasmModuleStats): CapabilityAudit {
        val capsByQualified = mergedImportCapabilities(metadata)
        val declared = metadata.capabilities.toSortedSet()
        val used = sortedSetOf<String>()
        val undocumented = mutableListOf<String>()

        for (imp in stats.imports) {
            val caps = capsByQualified[imp.qualifiedName].orEmpty()
            if (caps.isNotEmpty()) {
                used.addAll(caps)
            } else if (imp.moduleName != "wasi_snapshot_preview1") {
                undocumented.add(imp.qualifiedName)
            }
        }

        val unused = declared.filterNotTo(sortedSetOf()) { it in used }
        val budgets = LinkedHashMap<String, Long>()
        val noAlloc = sortedSetOf<String>()
        for (exp in metadata.exports.sortedBy { it.name }) {
            exp.fuelBudget?.let { budgets[exp.name] = it }
            if (exp.noAlloc) noAlloc.add(exp.name)
        }

        return CapabilityAudit(
            declaredCapabilities = declared,
            usedCapabilities = used,
            unusedCapabilities = unused,
            undocumentedImports = undocumented.distinct().sorted(),
            fuelBudgetsByExport = budgets,
            noAllocExports = noAlloc,
        )
    }

    /**
     * Formats a deterministic, host-agnostic ABI descriptor JSON combining source annotations and
     * final binary facts.
     *
     * When [packedAsComponent] is `true` and [componentStats] is supplied, the top-level `format`,
     * `sha256`, `rawBytes`, and `deflateBytes` describe the packed Component binary matching
     * [entryFile], while the wrapped core module's digest and sizes are recorded under `coreModule`.
     */
    public fun formatDescriptorJson(
        moduleName: String,
        version: String,
        entryFile: String,
        profileName: String,
        runtimeTargetName: String,
        stats: WasmModuleStats,
        metadata: SourceAbiMetadata?,
        componentStats: WasmComponentStats? = null,
        packedAsComponent: Boolean = false,
    ): String = buildString {
        val q = MiniJson::quote
        val audit = metadata?.let { audit(it, stats) }
        val exportMetaByName = metadata?.exports?.associateBy { it.name }.orEmpty()
        val importCapsByQualified = metadata?.let(::mergedImportCapabilities).orEmpty()
        val isComponentEntry = packedAsComponent && componentStats != null

        appendLine("{")
        appendLine("  \"schemaVersion\": $CURRENT_SCHEMA_VERSION,")
        appendLine("  \"format\": ${q(if (isComponentEntry) "component" else "core")},")
        appendLine("  \"module\": ${q(moduleName)},")
        appendLine("  \"version\": ${q(version)},")
        appendLine("  \"entry\": ${q(entryFile)},")
        appendLine("  \"profile\": ${q(profileName)},")
        appendLine("  \"runtimeTarget\": ${q(runtimeTargetName)},")
        if (isComponentEntry) {
            appendLine("  \"sha256\": ${q(componentStats.sha256Hex)},")
            appendLine("  \"rawBytes\": ${componentStats.rawBytes},")
            appendLine("  \"deflateBytes\": ${componentStats.deflateBytes},")
            appendLine(
                "  \"coreModule\": {\"sha256\": ${q(stats.sha256Hex)}, " +
                    "\"rawBytes\": ${stats.rawBytes}, \"deflateBytes\": ${stats.deflateBytes}},",
            )
        } else {
            appendLine("  \"sha256\": ${q(stats.sha256Hex)},")
            appendLine("  \"rawBytes\": ${stats.rawBytes},")
            appendLine("  \"deflateBytes\": ${stats.deflateBytes},")
        }
        if (stats.decodeError != null) {
            appendLine("  \"decodeError\": ${q(stats.decodeError)},")
        }
        appendLine("  \"features\": [${stats.detectedFeatures().sorted().joinToString { q(it) }}],")
        val usedCaps = audit?.usedCapabilities?.sorted().orEmpty()
        val declaredCaps = audit?.declaredCapabilities?.sorted().orEmpty()
        appendLine("  \"capabilities\": [${usedCaps.joinToString { q(it) }}],")
        appendLine("  \"declaredCapabilities\": [${declaredCaps.joinToString { q(it) }}],")
        val sortedImports = stats.imports.sortedWith(compareBy<WasmImportInfo> { it.moduleName }.thenBy { it.name })
        appendLine("  \"imports\": [")
        sortedImports.forEachIndexed { index, imp ->
            val comma = if (index == sortedImports.lastIndex) "" else ","
            val caps = importCapsByQualified[imp.qualifiedName].orEmpty().joinToString { q(it) }
            appendLine(
                "    {\"module\": ${q(imp.moduleName)}, \"name\": ${q(imp.name)}, \"kind\": ${q(imp.kind.label)}, " +
                    "\"signature\": ${q(imp.signature)}, \"capabilities\": [$caps]}$comma",
            )
        }
        appendLine("  ],")
        val sortedExports = stats.exports.sortedBy { it.name }
        appendLine("  \"exports\": [")
        sortedExports.forEachIndexed { index, exp ->
            val comma = if (index == sortedExports.lastIndex) "" else ","
            val meta = exportMetaByName[exp.name]
            val budget = meta?.fuelBudget?.toString() ?: "null"
            val noAlloc = meta?.noAlloc ?: false
            appendLine(
                "    {\"name\": ${q(exp.name)}, \"kind\": ${q(exp.kind.label)}, \"signature\": ${q(exp.signature)}, " +
                    "\"noAlloc\": $noAlloc, \"fuelBudget\": $budget}$comma",
            )
        }
        appendLine("  ]")
        appendLine("}")
    }
}
