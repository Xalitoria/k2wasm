package com.xalitoria.k2wasm.core

/** Severity level of a [ContractViolation]. */
public enum class ContractViolationSeverity {
    ERROR,
    WARNING,
}

/** Structured diagnostic produced by [WasmContract.evaluateDetailed] and custom [WasmContractRule]s. */
public data class ContractViolation(
    val code: String,
    val message: String,
    val severity: ContractViolationSeverity = ContractViolationSeverity.ERROR,
)

/** Context supplied to each custom [WasmContractRule]. */
public data class WasmContractContext(
    val stats: WasmModuleStats,
    val capabilityAudit: CapabilityAudit?,
    val contract: WasmContract,
)

/** Extension seam allowing downstream callers to attach custom checks to a [WasmContract]. */
public fun interface WasmContractRule {
    public fun evaluate(context: WasmContractContext): List<ContractViolation>
}

/**
 * Declarative ABI, runtime-proposal, size, and fuel contract verified against a compiled `.wasm`
 * binary before shipping.
 *
 * Completely host-agnostic: works for standalone WASI reactors, game-server plugin hosts (such as
 * MineKMP), edge workers, or embedded scripting sandboxes.
 */
public data class WasmContract(
    /** When non-empty, every import's `moduleName` must appear in this set (or in [allowedImports] keys). */
    val allowedImportModules: Set<String> = emptySet(),
    /** Optional per-module allowlist of exact import names (`moduleName -> setOf(entityName)`). */
    val allowedImports: Map<String, Set<String>> = emptyMap(),
    /** Optional exact formatted signature checks for present imports (`"module.name" -> "(i32, i32) -> i32"`). */
    val expectedImportSignatures: Map<String, String> = emptyMap(),
    /** Explicitly forbidden import module names (for example, disallowing `env` or `wasi_snapshot_preview1`). */
    val forbiddenImportModules: Set<String> = emptySet(),
    /** Explicitly forbidden qualified imports (`"module.name"`). */
    val forbiddenImports: Set<String> = emptySet(),
    /** Exports that must exist (`exportName -> required kind`, or `null` to allow any kind). */
    val requiredExports: Map<String, WasmEntityKind?> = emptyMap(),
    /** Optional exact formatted signature checks on exports (`exportName -> "(i32) -> i32"`). */
    val requiredExportSignatures: Map<String, String> = emptyMap(),
    /** When true, requires an exported linear `"memory"`. */
    val requireMemoryExport: Boolean = false,
    /** When true, requires a WASI reactor `"_initialize"` function export. */
    val requireReactorInitialize: Boolean = false,
    /** When true, fails if the module contains a WebAssembly `start` section (disallowed by many reactor hosts). */
    val forbidStartSection: Boolean = false,
    /** When true, fails if the module contains any `custom:*` section not matching [allowedCustomSections] (supports trailing `*` prefixes). */
    val forbidCustomSections: Boolean = false,
    val allowedCustomSections: Set<String> = emptySet(),
    /** Forbidden WebAssembly proposal names (validated against [WasmFeatureNames]; aliases like `simd128` are normalized). */
    val forbiddenFeatures: Set<String> = emptySet(),
    /**
     * When true, fails if any non-WASI import lacks `@WasmCapability` (or if non-WASI imports exist
     * and source ABI metadata is missing, preventing silent bypasses when `ir.enabled = false`).
     */
    val requireDocumentedCapabilities: Boolean = false,
    /** Maximum allowed raw `.wasm` byte size (`null` = unlimited). */
    val maxRawBytes: Long? = null,
    /** Maximum allowed DEFLATE-compressed `.wasm` byte size (`null` = unlimited). */
    val maxCompressedBytes: Long? = null,
    /** Maximum allowed initial linear memory pages (64 KiB each; `null` = unlimited). */
    val maxInitialMemoryPages: Long? = null,
    /** Maximum allowed Chasm fuel spent during startup (`instantiate + _initialize()`; `null` = unlimited). */
    val maxInitFuel: Long? = null,
    /** Additional user-supplied verification rules evaluated after the built-in checks. */
    val customRules: List<WasmContractRule> = emptyList(),
    /** Expected name of the exported linear memory checked when [requireMemoryExport] is `true`. */
    val memoryExportName: String = "memory",
    /** Expected name of the reactor initialization function checked when [requireReactorInitialize] is `true`. */
    val initializeExportName: String = "_initialize",
    /**
     * When `false` (default), an incomplete opcode/expression feature scan (`hasUnknownOpcodes`)
     * fails the contract whenever [forbiddenFeatures] is non-empty so unknown proposals cannot mask
     * subsequent forbidden instructions. Set `true` to downgrade `INCOMPLETE_FEATURE_SCAN` to a warning.
     */
    val allowIncompleteFeatureScan: Boolean = false,
) {
    init {
        require(maxRawBytes == null || maxRawBytes >= 0L) {
            "maxRawBytes must be >= 0 (got $maxRawBytes)."
        }
        require(maxCompressedBytes == null || maxCompressedBytes >= 0L) {
            "maxCompressedBytes must be >= 0 (got $maxCompressedBytes)."
        }
        require(maxInitialMemoryPages == null || maxInitialMemoryPages >= 0L) {
            "maxInitialMemoryPages must be >= 0 (got $maxInitialMemoryPages)."
        }
        require(maxInitFuel == null || maxInitFuel >= 0L) {
            "maxInitFuel must be >= 0 (got $maxInitFuel)."
        }
        for (feature in forbiddenFeatures) {
            WasmFeatureNames.validate(feature)
        }
    }

    /**
     * Returns a copy of this contract relaxed for `DEBUG` profile builds (which skip DCE, keep the
     * `name`/`sourceMappingURL` custom sections, and retain un-DCE'd stdlib imports such as
     * `wasi_snapshot_preview1.random_get`), along with the human-readable list of relaxed checks.
     */
    public fun relaxedForDebug(): Pair<WasmContract, List<String>> {
        val relaxed = mutableListOf<String>()
        var updated = this
        if (forbidCustomSections) {
            updated = updated.copy(forbidCustomSections = false)
            relaxed.add("forbidCustomSections")
        }
        if (maxRawBytes != null) {
            updated = updated.copy(maxRawBytes = null)
            relaxed.add("maxRawBytes")
        }
        if (maxCompressedBytes != null) {
            updated = updated.copy(maxCompressedBytes = null)
            relaxed.add("maxCompressedBytes")
        }
        if (maxInitFuel != null) {
            updated = updated.copy(maxInitFuel = null)
            relaxed.add("maxInitFuel")
        }
        val hasImportAllowlist = allowedImportModules.isNotEmpty() || allowedImports.isNotEmpty()
        if (hasImportAllowlist && "wasi_snapshot_preview1" !in forbiddenImportModules) {
            val existing = updated.allowedImports["wasi_snapshot_preview1"].orEmpty()
            val merged = existing + SAFE_WASI_PREVIEW1_FUNCTIONS
            if (merged.size > existing.size && "wasi_snapshot_preview1" !in updated.allowedImportModules) {
                val safeWasiSignatures = SAFE_WASI_PREVIEW1_SIGNATURES.mapKeys { (name, _) ->
                    "wasi_snapshot_preview1.$name"
                }
                updated = updated.copy(
                    allowedImports = updated.allowedImports + ("wasi_snapshot_preview1" to merged),
                    expectedImportSignatures = safeWasiSignatures + updated.expectedImportSignatures,
                )
                relaxed.add("safe-wasi-imports (un-DCE'd dev stdlib)")
            }
        }
        return updated to relaxed
    }

    /** Evaluates this contract and returns all error-level violation messages. */
    public fun evaluate(stats: WasmModuleStats, capabilityAudit: CapabilityAudit? = null): List<String> =
        evaluateDetailed(stats, capabilityAudit)
            .filter { it.severity == ContractViolationSeverity.ERROR }
            .map { it.message }

    /** Evaluates this contract and returns structured violations (including rule codes and severities). */
    public fun evaluateDetailed(stats: WasmModuleStats, capabilityAudit: CapabilityAudit? = null): List<ContractViolation> {
        val violations = mutableListOf<ContractViolation>()
        fun error(code: String, message: String) {
            violations.add(ContractViolation(code, message, ContractViolationSeverity.ERROR))
        }

        if (stats.decodeError != null) {
            error(
                "DECODE_ERROR",
                "Module could not be fully decoded (${stats.decodeError}); imports, exports, and signatures cannot be verified safely.",
            )
        }

        val effectiveAllowedModules = allowedImportModules + allowedImports.keys
        for (imp in stats.imports) {
            if (imp.moduleName in forbiddenImportModules) {
                error("FORBIDDEN_IMPORT_MODULE", "Forbidden import module '${imp.moduleName}' (import '${imp.qualifiedName}').")
                continue
            }
            if (imp.qualifiedName in forbiddenImports) {
                error("FORBIDDEN_IMPORT", "Forbidden import '${imp.qualifiedName}'.")
                continue
            }
            if (effectiveAllowedModules.isNotEmpty() && imp.moduleName !in effectiveAllowedModules) {
                error(
                    "UNEXPECTED_IMPORT_MODULE",
                    "Unexpected import module '${imp.moduleName}' for '${imp.qualifiedName}' " +
                        "(allowed modules: ${effectiveAllowedModules.sorted().joinToString()}).",
                )
                continue
            }
            val moduleAllowlist = allowedImports[imp.moduleName]
            if (moduleAllowlist != null && imp.name !in moduleAllowlist) {
                error(
                    "IMPORT_NOT_ALLOWED",
                    "Import '${imp.qualifiedName}' is not in the allowlist for '${imp.moduleName}' " +
                        "(allowed: ${moduleAllowlist.sorted().joinToString()}).",
                )
                continue
            }
            val expectedSignature = expectedImportSignatures[imp.qualifiedName]
            if (expectedSignature != null && imp.signature != expectedSignature) {
                error(
                    "IMPORT_SIGNATURE_MISMATCH",
                    "Import '${imp.qualifiedName}' has signature '${imp.signature}', expected '$expectedSignature'.",
                )
            }
        }

        val exportsByName = stats.exports.associateBy { it.name }
        val reportedMissingExports = mutableSetOf<String>()
        for ((exportName, requiredKind) in requiredExports) {
            val found = exportsByName[exportName]
            if (found == null) {
                val expectedSig = requiredExportSignatures[exportName]
                val suffix = if (expectedSig != null) " (expected signature '$expectedSig')" else ""
                error("MISSING_EXPORT", "Missing required export '$exportName'$suffix.")
                reportedMissingExports.add(exportName)
            } else if (requiredKind != null && found.kind != requiredKind) {
                error(
                    "EXPORT_KIND_MISMATCH",
                    "Export '$exportName' has kind '${found.kind.label}', expected '${requiredKind.label}'.",
                )
            }
        }
        for ((exportName, expectedSignature) in requiredExportSignatures) {
            val found = exportsByName[exportName]
            if (found == null) {
                if (exportName !in reportedMissingExports) {
                    error("MISSING_EXPORT", "Missing required export '$exportName' (expected signature '$expectedSignature').")
                }
            } else if (found.signature != expectedSignature) {
                error(
                    "EXPORT_SIGNATURE_MISMATCH",
                    "Export '$exportName' has signature '${found.signature}', expected '$expectedSignature'.",
                )
            }
        }
        if (requireMemoryExport && exportsByName[memoryExportName]?.kind != WasmEntityKind.MEMORY) {
            error("MISSING_MEMORY_EXPORT", "Missing required exported linear '$memoryExportName'.")
        }
        if (requireReactorInitialize && exportsByName[initializeExportName]?.kind != WasmEntityKind.FUNCTION) {
            error("MISSING_REACTOR_INITIALIZE", "Missing required reactor '$initializeExportName' function export.")
        }
        if (forbidStartSection && stats.hasStartSection) {
            error("FORBIDDEN_START_SECTION", "Module contains a forbidden Wasm 'start' section (use a reactor '_initialize' export instead).")
        }
        if (forbidCustomSections) {
            for (custom in stats.customSections) {
                val bareName = custom.name.removePrefix("custom:")
                if (!WasmStripper.matchesCustomSectionPattern(bareName, allowedCustomSections)) {
                    error("FORBIDDEN_CUSTOM_SECTION", "Forbidden custom section '$bareName' (${custom.totalBytes} bytes).")
                }
            }
        }

        val detected = stats.detectedFeatures()
        val normalizedForbidden = forbiddenFeatures.mapTo(LinkedHashSet(), WasmFeatureNames::normalize)
        for (forbidden in normalizedForbidden) {
            if (forbidden in detected) {
                error("FORBIDDEN_FEATURE", "Module uses forbidden WebAssembly feature '$forbidden'.")
            }
        }
        if (stats.hasUnknownOpcodes && normalizedForbidden.isNotEmpty() && stats.decodeError == null) {
            val severity = if (allowIncompleteFeatureScan) {
                ContractViolationSeverity.WARNING
            } else {
                ContractViolationSeverity.ERROR
            }
            violations.add(
                ContractViolation(
                    code = "INCOMPLETE_FEATURE_SCAN",
                    message = "Module contains unrecognized opcode(s); opcode-level forbidden-feature checks may be incomplete" +
                        if (allowIncompleteFeatureScan) "." else " (set allowIncompleteFeatureScan = true to downgrade to a warning).",
                    severity = severity,
                ),
            )
        }

        if (requireDocumentedCapabilities) {
            if (capabilityAudit == null) {
                val nonWasi = stats.imports.filter { it.moduleName != "wasi_snapshot_preview1" }.map { it.qualifiedName }.distinct().sorted()
                if (nonWasi.isNotEmpty()) {
                    error(
                        "MISSING_ABI_METADATA",
                        "requireDocumentedCapabilities is enabled, but no source ABI metadata was provided to verify non-WASI import(s): " +
                            "${nonWasi.joinToString()}. Ensure the k2wasm compiler plugin is enabled (ir.enabled = true).",
                    )
                }
            } else {
                for (imp in capabilityAudit.undocumentedImports) {
                    error(
                        "UNDOCUMENTED_CAPABILITY",
                        "Import '$imp' is missing a @WasmCapability annotation (required by requireDocumentedCapabilities).",
                    )
                }
            }
        }

        maxRawBytes?.let { limit ->
            if (stats.rawBytes > limit) {
                error(
                    "MAX_RAW_BYTES_EXCEEDED",
                    "Raw .wasm size ${stats.rawBytes} bytes exceeds budget of $limit bytes (+${stats.rawBytes - limit}).",
                )
            }
        }
        maxCompressedBytes?.let { limit ->
            if (stats.deflateBytes > limit) {
                error(
                    "MAX_COMPRESSED_BYTES_EXCEEDED",
                    "Compressed (DEFLATE) .wasm size ${stats.deflateBytes} bytes exceeds budget of $limit bytes (+${stats.deflateBytes - limit}).",
                )
            }
        }
        maxInitialMemoryPages?.let { limit ->
            for (mem in stats.memories) {
                if (mem.minPages > limit) {
                    error(
                        "MAX_INITIAL_MEMORY_EXCEEDED",
                        "Memory #${mem.index} requests ${mem.minPages} initial pages (${mem.minPages * 64} KiB), " +
                            "exceeding budget of $limit pages.",
                    )
                }
            }
        }

        if (customRules.isNotEmpty()) {
            val context = WasmContractContext(stats, capabilityAudit, this)
            for (rule in customRules) {
                violations.addAll(rule.evaluate(context))
            }
        }

        return violations
    }

    public companion object {
        /**
         * Exact WASI Preview 1 function signatures for [SAFE_WASI_PREVIEW1_FUNCTIONS], keyed by
         * bare entity name (under module `wasi_snapshot_preview1`).
         */
        public val SAFE_WASI_PREVIEW1_SIGNATURES: Map<String, String> = mapOf(
            "args_get" to "(i32, i32) -> i32",
            "args_sizes_get" to "(i32, i32) -> i32",
            "clock_res_get" to "(i32, i32) -> i32",
            "clock_time_get" to "(i32, i64, i32) -> i32",
            "environ_get" to "(i32, i32) -> i32",
            "environ_sizes_get" to "(i32, i32) -> i32",
            "fd_close" to "(i32) -> i32",
            "fd_fdstat_get" to "(i32, i32) -> i32",
            "fd_prestat_dir_name" to "(i32, i32, i32) -> i32",
            "fd_prestat_get" to "(i32, i32) -> i32",
            "fd_read" to "(i32, i32, i32, i32) -> i32",
            "fd_seek" to "(i32, i64, i32, i32) -> i32",
            "fd_write" to "(i32, i32, i32, i32) -> i32",
            "path_open" to "(i32, i32, i32, i32, i32, i64, i64, i32, i32) -> i32",
            "poll_oneoff" to "(i32, i32, i32, i32) -> i32",
            "proc_exit" to "(i32) -> ()",
            "random_get" to "(i32, i32) -> i32",
            "sched_yield" to "() -> i32",
        )

        /**
         * Standard sandbox-safe subset of `wasi_snapshot_preview1` (clocks, random, stdout/stderr,
         * empty args/environ, proc_exit, yield, and explicit denial stubs — no raw host filesystem
         * or sockets). Matches Kotlin/Wasm `wasmWasi` and standard embedded WASI hosts.
         */
        public val SAFE_WASI_PREVIEW1_FUNCTIONS: Set<String> = SAFE_WASI_PREVIEW1_SIGNATURES.keys
    }
}
