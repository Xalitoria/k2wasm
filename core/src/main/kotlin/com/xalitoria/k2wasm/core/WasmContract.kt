package com.xalitoria.k2wasm.core

/**
 * Declarative ABI, runtime-proposal, size, and fuel contract verified against a compiled `.wasm`
 * binary before shipping.
 *
 * Completely host-agnostic: works for standalone WASI reactors, game-server plugin hosts (such as
 * MineKMP), edge workers, or embedded scripting sandboxes.
 */
data class WasmContract(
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
    /** Forbidden WebAssembly proposal names (for example, `stack-switching`, `simd`, `memory64`, `threads`). */
    val forbiddenFeatures: Set<String> = emptySet(),
    /** When true and source ABI metadata is available, fails if any non-WASI import lacks `@WasmCapability`. */
    val requireDocumentedCapabilities: Boolean = false,
    /** Maximum allowed raw `.wasm` byte size (`null` = unlimited). */
    val maxRawBytes: Long? = null,
    /** Maximum allowed DEFLATE-compressed `.wasm` byte size (`null` = unlimited). */
    val maxCompressedBytes: Long? = null,
    /** Maximum allowed initial linear memory pages (64 KiB each; `null` = unlimited). */
    val maxInitialMemoryPages: Long? = null,
    /** Maximum allowed Chasm fuel spent during `_initialize()` (`null` = unlimited). */
    val maxInitFuel: Long? = null,
) {
    /**
     * Returns a copy of this contract relaxed for `DEBUG` profile builds (which skip DCE, keep the
     * `name`/`sourceMappingURL` custom sections, and retain un-DCE'd stdlib imports such as
     * `wasi_snapshot_preview1.random_get`), along with the human-readable list of relaxed checks.
     */
    fun relaxedForDebug(): Pair<WasmContract, List<String>> {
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

    fun evaluate(stats: WasmModuleStats, capabilityAudit: CapabilityAudit? = null): List<String> {
        val violations = mutableListOf<String>()

        val effectiveAllowedModules = allowedImportModules + allowedImports.keys
        for (imp in stats.imports) {
            if (imp.moduleName in forbiddenImportModules) {
                violations.add("Forbidden import module '${imp.moduleName}' (import '${imp.qualifiedName}').")
                continue
            }
            if (imp.qualifiedName in forbiddenImports) {
                violations.add("Forbidden import '${imp.qualifiedName}'.")
                continue
            }
            if (effectiveAllowedModules.isNotEmpty() && imp.moduleName !in effectiveAllowedModules) {
                violations.add(
                    "Unexpected import module '${imp.moduleName}' for '${imp.qualifiedName}' " +
                        "(allowed modules: ${effectiveAllowedModules.sorted().joinToString()}).",
                )
                continue
            }
            val moduleAllowlist = allowedImports[imp.moduleName]
            if (moduleAllowlist != null && imp.name !in moduleAllowlist) {
                violations.add(
                    "Import '${imp.qualifiedName}' is not in the allowlist for '${imp.moduleName}' " +
                        "(allowed: ${moduleAllowlist.sorted().joinToString()}).",
                )
                continue
            }
            val expectedSignature = expectedImportSignatures[imp.qualifiedName]
            if (expectedSignature != null && imp.signature != expectedSignature) {
                violations.add(
                    "Import '${imp.qualifiedName}' has signature '${imp.signature}', expected '$expectedSignature'.",
                )
            }
        }

        val exportsByName = stats.exports.associateBy { it.name }
        for ((exportName, requiredKind) in requiredExports) {
            val found = exportsByName[exportName]
            if (found == null) {
                violations.add("Missing required export '$exportName'.")
            } else if (requiredKind != null && found.kind != requiredKind) {
                violations.add("Export '$exportName' has kind '${found.kind.label}', expected '${requiredKind.label}'.")
            }
        }
        for ((exportName, expectedSignature) in requiredExportSignatures) {
            val found = exportsByName[exportName]
            if (found == null) {
                violations.add("Missing required export '$exportName' (expected signature '$expectedSignature').")
            } else if (found.signature != expectedSignature) {
                violations.add(
                    "Export '$exportName' has signature '${found.signature}', expected '$expectedSignature'.",
                )
            }
        }
        if (requireMemoryExport && exportsByName["memory"]?.kind != WasmEntityKind.MEMORY) {
            violations.add("Missing required exported linear 'memory'.")
        }
        if (requireReactorInitialize && exportsByName["_initialize"]?.kind != WasmEntityKind.FUNCTION) {
            violations.add("Missing required reactor '_initialize' function export.")
        }
        if (forbidStartSection && stats.hasStartSection) {
            violations.add("Module contains a forbidden Wasm 'start' section (use a reactor '_initialize' export instead).")
        }
        if (forbidCustomSections) {
            for (custom in stats.customSections) {
                val bareName = custom.name.removePrefix("custom:")
                if (!WasmStripper.matchesCustomSectionPattern(bareName, allowedCustomSections)) {
                    violations.add("Forbidden custom section '$bareName' (${custom.totalBytes} bytes).")
                }
            }
        }

        val detected = stats.detectedFeatures()
        for (forbidden in forbiddenFeatures) {
            if (forbidden in detected) {
                violations.add("Module uses forbidden WebAssembly feature '$forbidden'.")
            }
        }

        if (requireDocumentedCapabilities && capabilityAudit != null) {
            for (imp in capabilityAudit.undocumentedImports) {
                violations.add(
                    "Import '$imp' is missing a @WasmCapability annotation (required by requireDocumentedCapabilities).",
                )
            }
        }

        maxRawBytes?.let { limit ->
            if (stats.rawBytes > limit) {
                violations.add("Raw .wasm size ${stats.rawBytes} bytes exceeds budget of $limit bytes (+${stats.rawBytes - limit}).")
            }
        }
        maxCompressedBytes?.let { limit ->
            if (stats.deflateBytes > limit) {
                violations.add(
                    "Compressed (DEFLATE) .wasm size ${stats.deflateBytes} bytes exceeds budget of $limit bytes (+${stats.deflateBytes - limit}).",
                )
            }
        }
        maxInitialMemoryPages?.let { limit ->
            for (mem in stats.memories) {
                if (mem.minPages > limit) {
                    violations.add(
                        "Memory #${mem.index} requests ${mem.minPages} initial pages (${mem.minPages * 64} KiB), " +
                            "exceeding budget of $limit pages.",
                    )
                }
            }
        }

        return violations
    }

    companion object {
        /**
         * Exact WASI Preview 1 function signatures for [SAFE_WASI_PREVIEW1_FUNCTIONS], keyed by
         * bare entity name (under module `wasi_snapshot_preview1`).
         */
        val SAFE_WASI_PREVIEW1_SIGNATURES: Map<String, String> = mapOf(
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
        val SAFE_WASI_PREVIEW1_FUNCTIONS: Set<String> = SAFE_WASI_PREVIEW1_SIGNATURES.keys
    }
}
